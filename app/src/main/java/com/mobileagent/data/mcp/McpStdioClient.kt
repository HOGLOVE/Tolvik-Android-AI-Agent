package com.mobileagent.data.mcp

import kotlinx.serialization.json.JsonPrimitive
import com.mobileagent.model.McpToolDef
import com.mobileagent.util.AppLog
import com.mobileagent.util.WireJson
import com.mobileagent.util.asTextOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedReader
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import com.mobileagent.model.ToolResult

/**
 * MCP over stdio：以常驻子进程运行命令，按行收发 JSON-RPC。
 * 注意：命令必须在设备上真实存在（如 node/python），否则启动会失败。
 */
class McpStdioClient(
    private val command: String,
    private val workingDir: File
) : McpConnection {

    private val json = WireJson.wire
    private val idGen = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val writeLock = Any()
    private val lifecycleLock = Any()

    /** 启动与握手的互斥锁：并发调用时不能各拉一个进程、各发一次 initialize。 */
    private val startupLock = Mutex()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var reader: BufferedReader? = null

    @Volatile
    private var initialized = false

    override suspend fun listTools(): List<McpToolDef> = withContext(Dispatchers.IO) {
        ensureReady()
        val result = rpc("tools/list", JsonObject(emptyMap()))
        (result["tools"] as? JsonArray).orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val name = (obj["name"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
            if (name.isBlank()) {
                null
            } else {
                McpToolDef(
                    name = name,
                    description = (obj["description"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty(),
                    inputSchemaJson = obj["inputSchema"]?.toString() ?: "{}"
                )
            }
        }
    }

    override suspend fun callTool(name: String, args: JsonObject): ToolResult =
        withContext(Dispatchers.IO) {
            runCatching {
                ensureReady()
                val result = rpc(
                    "tools/call",
                    buildJsonObject {
                        put("name", name)
                        put("arguments", args)
                    }
                )
                formatMcpResult(result)
            }.getOrElse { e ->
                // 取消要原样抛出，不能当作「工具调用失败」吞掉
                if (e is CancellationException) throw e
                ToolResult.error("MCP(stdio) 调用失败: ${e.message ?: e::class.simpleName}")
            }
        }

    fun close() {
        val old = synchronized(lifecycleLock) {
            val proc = process
            process = null
            reader = null
            initialized = false
            processGeneration++
            proc
        }
        if (old != null) {
            runCatching { old.outputStream.close() }
            runCatching { old.inputStream.close() }
            runCatching { old.errorStream.close() }
            runCatching { old.destroyForcibly() }
        }
        failPending("MCP(stdio) 连接已关闭")
    }

    @Volatile
    private var processGeneration: Long = 0L

    /** 进程结束/关闭时让所有等待中的请求立即失败，而不是干等到超时。 */
    private fun failPending(reason: String) {
        val snapshot = pending.keys.toList()
        snapshot.forEach { id ->
            pending.remove(id)?.completeExceptionally(IllegalStateException(reason))
        }
    }

    private fun ensureStarted() {
        val startGen = synchronized(lifecycleLock) {
            if (process?.isAlive == true) return
            processGeneration
        }
        val proc = ProcessBuilder("/system/bin/sh", "-c", command)
            .directory(workingDir.apply { mkdirs() })
            // stdout 只放 JSON-RPC；stderr 强制分流到独立线程消费（见下方 stderr reader）。
            // 早期版本 redirectErrorStream(true) 会把 server 的诊断输出混进 JSON 行，
            // 轻则解析失败静默丢响应，重则日志被当成协议数据。两侧都必须持续排空，
            // 否则 server 写满任一管道就阻塞。
            .redirectErrorStream(false)
            .start()
        val bufferedReader = proc.inputStream.bufferedReader()
        val gen = synchronized(lifecycleLock) {
            // 若启动期间并发触发了 close() 或另一个线程已抢先启动，立即销毁多余进程防僵尸泄漏。
            if (processGeneration != startGen || process?.isAlive == true) {
                runCatching { proc.outputStream.close() }
                runCatching { proc.inputStream.close() }
                runCatching { proc.errorStream.close() }
                runCatching { proc.destroyForcibly() }
                return
            }
            val nextGen = ++processGeneration
            process = proc
            // 新进程要重新走 initialize 握手；旧进程的 initialized 不能沿用
            initialized = false
            reader = bufferedReader
            nextGen
        }
        Thread {
            try {
                bufferedReader.use { br ->
                    runCatching {
                        while (true) {
                            val line = readLineBounded(br, MAX_STDOUT_LINE_CHARS) ?: break
                            if (line.isBlank()) continue
                            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                            val id = obj["id"].asTextOrNull()?.toLongOrNull() ?: continue
                            pending.remove(id)?.complete(line)
                        }
                    }
                }
            } finally {
                // 仅当本线程仍属于当前活跃进程代次时才清空 pending 并收割管道，避免旧 reader 误杀新进程请求。
                val isCurrent = synchronized(lifecycleLock) {
                    if (gen == processGeneration) {
                        initialized = false
                        if (process === proc) process = null
                        reader = null
                        true
                    } else false
                }
                if (isCurrent) {
                    runCatching { proc.outputStream.close() }
                    runCatching { proc.errorStream.close() }
                    if (proc.isAlive) {
                        runCatching { proc.destroyForcibly() }
                    } else {
                        runCatching { proc.waitFor() }
                    }
                    failPending("MCP(stdio) 进程已退出")
                }
            }
        }.apply { isDaemon = true; start() }

        // stderr 独立 daemon 线程：必须边读边丢，不能积在管道里（会卡死 server）。
        // 逐行记为 error 日志，但受累计上限保护——失控 server 疯狂刷 stderr 时，
        // 既不能 OOM（readLineBounded 单行封顶），也不能刷爆日志文件（累计封顶）。
        Thread {
            var loggedChars = 0
            runCatching {
                proc.errorStream.bufferedReader().use { errReader ->
                    while (true) {
                        val line = readLineBounded(errReader, MAX_STDERR_LINE_CHARS) ?: break
                    if (line.isBlank()) continue
                    if (loggedChars < MAX_STDERR_LOG_CHARS) {
                        val budget = MAX_STDERR_LOG_CHARS - loggedChars
                        val excerpt = if (line.length <= budget) line else line.take(budget) + "…(已截断)"
                        AppLog.error("mcp", "MCP(stdio) stderr: $excerpt")
                        loggedChars += excerpt.length
                    }
                        // 超限后继续读（排空管道）但不再记日志
                    }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * 保证进程已启动且握手完成。两步必须在同一把锁内完成：
     * 否则两个并发调用可能各自看到 `process == null` 而拉起两个 MCP server
     * （后者覆盖前者，前者变孤儿进程继续占用端口/文件）。
     */
    private suspend fun ensureReady() = startupLock.withLock {
        ensureStarted()
        ensureInitialized()
    }

    private suspend fun ensureInitialized() {
        if (initialized) return
        rpc(
            "initialize",
            buildJsonObject {
                put("protocolVersion", "2024-11-05")
                putJsonObject("capabilities") { }
                putJsonObject("clientInfo") {
                    put("name", "Tolvik")
                    put("version", "1.0")
                }
            }
        )
        writeLine(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "notifications/initialized")
        }.toString())
        initialized = true
    }

    private suspend fun rpc(method: String, params: JsonObject): JsonObject {
        val id = idGen.getAndIncrement()
        val deferred = CompletableDeferred<String>()
        pending[id] = deferred
        try {
            writeLine(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    put("params", params)
                }.toString()
            )
            val line = withTimeoutOrNull(TIMEOUT_MS) { deferred.await() }
                ?: error("响应超时（$method）")
            return when (val parsed = parseRpcResponse(line, json)) {
                is RpcResponse.Ok -> parsed.result
                is RpcResponse.Failure -> error(parsed.text)
            }
        } finally {
            // 超时/异常路径也要摘掉，否则 pending 会随时间累积
            pending.remove(id)
        }
    }

    private fun writeLine(payload: String) {
        val proc = process ?: error("进程未启动")
        synchronized(writeLock) {
            proc.outputStream.write((payload + "\n").toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 60_000L
        /** stdout 单行上限 4MB：正常 JSON-RPC 响应远小于此，超长按行丢弃。 */
        const val MAX_STDOUT_LINE_CHARS = 4 * 1024 * 1024
        /** stderr 单行上限 16KB：单条诊断足够，超长行按行丢弃。 */
        const val MAX_STDERR_LINE_CHARS = 16 * 1024
        /** stderr 累计日志上限 8KB：防止失控 server 刷爆日志文件。 */
        const val MAX_STDERR_LOG_CHARS = 8 * 1024
    }
}

/** 一行 JSON-RPC 响应的解析结果（纯函数 [parseRpcResponse]，便于单测）。 */
internal sealed interface RpcResponse {
    /** 正常结果；服务端没给 `result` 时视为空对象。 */
    data class Ok(val result: JsonObject) : RpcResponse

    /** 服务端回了 `error` 字段。[text] 是原始 error 内容，直接透给调用方/模型。 */
    data class Failure(val text: String) : RpcResponse
}

/**
 * 解析一行 JSON-RPC 响应（纯函数，便于单测）。
 *
 * 两个易错点都在这里：`result` 可能是对象也可能因服务端实现不同而缺失；
 * `error` 既可能是 `{"code":…,"message":…}` 也可能是字符串。原实现用 `?: JsonObject(emptyMap())`
 * 兜底，看起来无懈可击，但 `error` 分支被写成「先取 result 再 let」，顺序错了会把
 * 「服务端报错」当成「空结果成功」——这类静默失败只能靠单测钉住。
 */
internal fun parseRpcResponse(line: String, json: Json): RpcResponse {
    val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
        ?: return RpcResponse.Failure("响应不是合法 JSON: ${line.take(200)}")
    obj["error"]?.let { return RpcResponse.Failure(it.toString()) }
    return RpcResponse.Ok(obj["result"] as? JsonObject ?: JsonObject(emptyMap()))
}

/**
 * 有上限的按行读取，替换无界的 [BufferedReader.readLine]（防 OOM）。
 *
 * 语义与 readLine 一致：正常返回一行（不含行尾符），EOF 返回 null；额外增加一层保护——
 * 若一行超过 [maxChars] 个字符仍没有换行，则**把这行剩余内容安全丢弃到行尾**（继续读但不
 * 累积），并返回空串 "" 让调用方跳过。这样失控/恶意子进程输出一行 GB 级无换行文本也不会
 * 撑爆内存；丢行是可接受的代价（stdout 里超长行本就不是合法 JSON-RPC，stderr 只是日志）。
 *
 * 返回值的语义必须严格区分，否则会误杀消费线程：
 * - null = 真实 EOF（流结束），调用方应 break 并结束读取线程；
 * - ""（空串）= 本行超长已丢弃，流仍然健康，调用方必须继续读下一行。
 * 两个调用线程都用 `?: break` 只在 null 时退出；超长行返回空串后，线程里的
 * `if (line.isBlank()) continue` 会安全跳过它。若超长行误返回 null，stdout 线程会把
 * 活着的 MCP 服务误判为「进程已退出」，stderr 线程会提前停止排空管道、写满 64KB 后
 * 死锁 server——所以「超长行丢弃完毕」绝不能与 EOF 共用同一个返回值。
 */
internal fun readLineBounded(reader: BufferedReader, maxChars: Int): String? {
    val sb = StringBuilder()
    var overflow = false
    while (true) {
        val c = reader.read()
        if (c == -1) {
            // 真实 EOF：没有可返回的内容才返回 null。超长行一旦 overflow 就会清空 sb，
            // 若它无换行直接到 EOF（流确实结束），sb 为空 → 返回 null，调用方 break 正确；
            // 若超长行有换行则在行尾分支返回 ""，不会走到这里。
            return if (sb.isEmpty()) null else sb.toString()
        }
        if (c == '\n'.code) {
            // 行尾：超长行返回空串（内容已丢弃，但流还活着），正常行去掉可能的 \r 后返回
            if (overflow) return ""
            if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
            return sb.toString()
        }
        if (overflow) continue // 已超长：继续吞到行尾，但不累积
        if (sb.length >= maxChars) {
            overflow = true
            sb.setLength(0) // 立即释放已累积内容，避免接近上限时内存翻倍
            continue
        }
        sb.append(c.toChar())
    }
}

