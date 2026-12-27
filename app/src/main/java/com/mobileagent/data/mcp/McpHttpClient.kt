package com.mobileagent.data.mcp

import com.mobileagent.agent.tools.UrlCheck
import com.mobileagent.agent.tools.checkOutboundHost
import com.mobileagent.agent.tools.cleartextGuardInterceptor
import com.mobileagent.agent.tools.currentCleartextHosts
import com.mobileagent.agent.tools.ssrfGuardInterceptor
import com.mobileagent.agent.web.SafeDns
import com.mobileagent.model.McpToolDef
import com.mobileagent.model.ToolResult
import com.mobileagent.net.invokeOnCancellation
import com.mobileagent.net.HttpClients
import com.mobileagent.util.WireJson
import com.mobileagent.util.asTextOrNull
import com.mobileagent.util.parseHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * MCP over HTTP（JSON-RPC 2.0）。响应兼容 application/json 与 text/event-stream，
 * 首次调用时自动 initialize 并回传 Mcp-Session-Id。
 */
class McpHttpClient(
    private val url: String,
    extraHeaders: String = "",
    http: OkHttpClient = defaultClient(),
    cleartextHosts: () -> Collection<String> = { currentCleartextHosts() }
) : McpConnection {

    /**
     * 统一挂载出站 SSRF 守卫、明文守卫与 SafeDns（与 DeclarativeHttpTool 同策略），
     * 防止恶意或被篡改的 MCP URL 探测本机/内网/云元数据地址或明文泄露凭证。
     */
    internal val guarded: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor(cleartextGuardInterceptor(cleartextHosts))
        .addNetworkInterceptor(ssrfGuardInterceptor)
        .dns(SafeDns(allowCgnat = true))
        .build()

    private val headers: Map<String, String> = parseHeaders(extraHeaders)
    private val idGen = AtomicLong(1)
    private val json = WireJson.wire

    @Volatile
    private var sessionId: String? = null

    private val initMutex = Mutex()

    @Volatile
    private var initialized = false

    override suspend fun listTools(): List<McpToolDef> = withContext(Dispatchers.IO) {
        val cancelJob = currentCoroutineContext()[Job]
        ensureInitialized(cancelJob)
        val result = rpc("tools/list", JsonObject(emptyMap()), cancelJob)
        (result["tools"] as? JsonArray).orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val name = obj["name"].asTextOrNull().orEmpty()
            if (name.isBlank()) {
                null
            } else {
                McpToolDef(
                    name = name,
                    description = obj["description"].asTextOrNull().orEmpty(),
                    inputSchemaJson = obj["inputSchema"]?.toString() ?: "{}"
                )
            }
        }
    }

    override suspend fun callTool(name: String, args: JsonObject): ToolResult =
        withContext(Dispatchers.IO) {
            try {
                val cancelJob = currentCoroutineContext()[Job]
                ensureInitialized(cancelJob)
                val result = rpc(
                    "tools/call",
                    buildJsonObject {
                        put("name", name)
                        put("arguments", args)
                    },
                    cancelJob
                )
                formatMcpResult(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ToolResult.error("MCP 调用失败: ${e.message ?: e::class.simpleName}")
            }
        }

    private suspend fun ensureInitialized(cancelJob: Job? = null) {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            val init = rpcRaw(
                "initialize",
                buildJsonObject {
                    put("protocolVersion", "2024-11-05")
                    putJsonObject("capabilities") { }
                    putJsonObject("clientInfo") {
                        put("name", "Tolvik")
                        put("version", "1.0")
                    }
                },
                cancelJob
            )
            sessionId = init.second ?: sessionId
            try {
                notify("notifications/initialized", cancelJob)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (cancelJob?.isCancelled == true) {
                    throw kotlinx.coroutines.CancellationException("MCP init cancelled")
                }
            }
            if (cancelJob?.isCancelled == true) {
                throw kotlinx.coroutines.CancellationException("MCP init cancelled")
            }
            initialized = true
        }
    }

    private suspend fun rpc(method: String, params: JsonObject, cancelJob: Job? = null): JsonObject = rpcRaw(method, params, cancelJob).first

    private class McpHttpStatusException(val code: Int, message: String) : IllegalStateException(message)

    private suspend fun rpcRaw(method: String, params: JsonObject, cancelJob: Job? = null): Pair<JsonObject, String?> {
        val reqId = idGen.getAndIncrement()
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", reqId)
            put("method", method)
            put("params", params)
        }.toString()

        val usedSessionId = sessionId
        val response = try {
            post(payload, cancelJob)
        } catch (e: McpHttpStatusException) {
            if (method != "initialize" && usedSessionId != null && (e.code == 404 || e.code == 410)) {
                initMutex.withLock {
                    // 仅当 sessionId 仍是本次失败请求使用的旧值时才重置，避免拆毁并发协程刚重建的新会话。
                    if (sessionId == usedSessionId) {
                        sessionId = null
                        initialized = false
                    }
                }
                ensureInitialized(cancelJob)
                post(payload, cancelJob)
            } else {
                throw e
            }
        }
        val body = extractJson(response.body, reqId)
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }
            .getOrElse { error("响应不是合法 JSON：${body.take(200)}") }
        val trimmedRaw = response.body.trimStart()
        val isSse = !trimmedRaw.startsWith("{") && !trimmedRaw.startsWith("[")
        val respId = (obj["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        if (isSse && respId != null && respId != reqId) {
            error("MCP SSE 响应 id 不匹配（期望 $reqId，实际 $respId）")
        }
        if (obj["result"] == null && obj["error"] == null && obj["method"] != null) {
            error("MCP 响应仅包含通知事件，缺少 JSON-RPC result/error（reqId=$reqId）")
        }
        obj["error"]?.let { error(it.toString()) }
        return (obj["result"] as? JsonObject ?: JsonObject(emptyMap())) to response.sessionId
    }

    private fun notify(method: String, cancelJob: Job? = null) {
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
        }.toString()
        post(payload, cancelJob)
    }

    private fun post(payload: String, cancelJob: Job? = null): HttpResult {
        (checkOutboundHost(url) as? UrlCheck.Blocked)?.let { blocked ->
            error(blocked.reason)
        }
        val builder = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(JSON_MEDIA))
            .header("Accept", "application/json, text/event-stream")
        headers.forEach { (key, value) -> builder.header(key, value) }
        sessionId?.let { builder.header("Mcp-Session-Id", it) }

        val call = guarded.newCall(builder.build())
        val cancelHandle = cancelJob?.invokeOnCancellation { call.cancel() }
        return try {
            call.execute().use { response ->
                val text = readBoundedBody(response.body)
                if (!response.isSuccessful) {
                    throw McpHttpStatusException(response.code, "HTTP ${response.code}: ${text.take(300)}")
                }
                HttpResult(text, response.header("Mcp-Session-Id"))
            }
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun readBoundedBody(body: okhttp3.ResponseBody?): String {
        val stream = body?.byteStream() ?: return ""
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = stream.read(buf)
            if (read < 0) break
            total += read
            if (total > MAX_RESPONSE_BYTES) {
                error("MCP 响应体超过 ${MAX_RESPONSE_BYTES / (1024 * 1024)}MB 上限")
            }
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** 响应可能是纯 JSON，也可能是 SSE（按空行分段拼接多行 data:，优先返回 id 匹配本次请求的事件）。 */
    private fun extractJson(body: String, expectedId: Long? = null): String {
        val trimmed = body.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return trimmed
        var matchedEvent: String? = null
        var lastEvent: String? = null
        val current = mutableListOf<String>()
        fun flushEvent() {
            if (current.isEmpty()) return
            val candidate = current.joinToString("\n").trim()
            current.clear()
            if (candidate.isEmpty()) return
            lastEvent = candidate
            if (expectedId != null) {
                val obj = runCatching { json.parseToJsonElement(candidate).jsonObject }.getOrNull()
                val evId = (obj?.get("id") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                if (evId == expectedId) matchedEvent = candidate
            }
        }
        for (line in trimmed.lineSequence()) {
            when {
                line.isBlank() -> flushEvent()
                line.startsWith("data:") -> current += line.removePrefix("data:").trimStart()
            }
        }
        flushEvent()
        return matchedEvent ?: lastEvent ?: trimmed
    }

    private data class HttpResult(val body: String, val sessionId: String?)

    private companion object {
        const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024
        val JSON_MEDIA = "application/json".toMediaType()

        fun defaultClient(): OkHttpClient = HttpClients.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
