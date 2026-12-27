package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.pluginToolName
import com.mobileagent.agent.web.SafeDns
import com.mobileagent.model.PluginToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import com.mobileagent.model.ToolResult
import com.mobileagent.net.HttpClients
import com.mobileagent.util.parseHeaders

/** 声明式插件声明的 HTTP 工具：把 {参数名} 替换后发起请求。 */
class DeclarativeHttpTool(
    pluginId: String,
    private val spec: PluginToolSpec,
    http: OkHttpClient = defaultClient(),
    /**
     * 允许走明文 `http://` 的主机。默认取「当前供应商在设置里配的那份」，
     * 用函数回调保证用户改完设置下一跳就生效。
     */
    cleartextHosts: () -> Collection<String> = { currentCleartextHosts() },
    /** 插件清单声明的工具名前缀段；空 = 按插件 ID 前 4 位（历史规则）。 */
    toolPrefix: String = ""
) : AgentTool {

    /**
     * 在传入的客户端上**再挂一层**明文守卫（而不是只写进 [defaultClient]）：
     * 单测会自己塞一个裸 `OkHttpClient()`，那条路径同样得受约束。
     * `newBuilder()` 是拷贝，不会改动调用方持有的那个客户端。
     */
    internal val guarded: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor(cleartextGuardInterceptor(cleartextHosts))
        .addNetworkInterceptor(ssrfGuardInterceptor)
        // R-06：补上解析阶段校验。与 http_fetch 同策略（放行 CGNAT、拒绝元数据地址）。
        .dns(SafeDns(allowCgnat = true))
        .build()

    override val name = pluginToolName(pluginId, spec.name, toolPrefix)
    override val description = spec.description
    override val sourceId = "plugin:$pluginId"
    override val isReadOnly = spec.method.equals("GET", ignoreCase = true)

    private val schema: JsonObject =
        runCatching { Json.parseToJsonElement(spec.parametersJson).let { it as JsonObject } }
            .getOrElse { JsonObject(emptyMap()) }

    override fun parametersSchema(): JsonObject = schema

    override fun properties(): JsonObject = JsonObject(emptyMap())

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val method = spec.method.uppercase()
        val url = substituteUrlTemplate(spec.url, args)
        // 与 http_fetch / JS 插件的 host.http 同一套出站守卫：URL 由插件声明、参数可来自模型，
        // 不拦就等于给了一条打本机与内网的通道（SSRF）。判定必须在建连之前。
        (checkOutboundHost(url) as? UrlCheck.Blocked)?.let { blocked ->
            return@withContext ToolResult.error(blocked.reason)
        }
        val builder = Request.Builder().url(url)
        parseHeaders(spec.headers).forEach { (key, value) -> builder.header(key, value) }

        if (method == "GET" || method == "HEAD") {
            builder.method(method, null)
        } else {
            val body = substitute(spec.bodyTemplate, args).toRequestBody(JSON_MEDIA)
            builder.method(method, body)
        }

        try {
            // 用统一的封顶读取：裸 string() 会把整个响应体读进内存才 take(MAX_CHARS)，
            // 大文件/失控端点直接 OOM；且裸 take 会切半个代理对（HttpSupport 注释里修过的坑）。
            // 与 http_fetch 同款上限：32KB 内存保护 + 8000 字符展示截断。
            val (code, text) = guarded.executeText(builder.build(), MAX_BYTES, MAX_CHARS)
            ToolResult.ok("HTTP $code\n$text")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error("插件工具失败: ${e.message ?: e::class.simpleName}")
        }
    }

    /** 请求体模板：单遍占位符替换，对字符串值做 JSON 转义避免破坏结构或参数注入。 */
    internal fun substitute(template: String, args: JsonObject): String {
        if (template.isEmpty() || args.isEmpty()) return template
        return PLACEHOLDER_REGEX.replace(template) { match ->
            val key = match.groupValues[1]
            val value = args[key] as? kotlinx.serialization.json.JsonPrimitive ?: return@replace match.value
            val text = value.contentOrNull ?: return@replace match.value
            if (value.isString) escapeJsonStringContent(text) else text
        }
    }

    private fun escapeJsonStringContent(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u%04x".format(ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }

    private companion object {
        /** 与 http_fetch（UtilityTools）同款：32KB 内存保护上限。 */
        const val MAX_BYTES = 32_000L

        val JSON_MEDIA = "application/json".toMediaType()
        const val MAX_CHARS = 8000
        val PLACEHOLDER_REGEX = Regex("\\{([A-Za-z0-9_.-]+)\\}")

        fun defaultClient(): OkHttpClient = HttpClients.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()

    }
}

/**
 * 把插件声明的 URL 模板里的 `{参数}` 换成参数值，并做百分号编码。
 *
 * 为什么要编码：原始实现是裸 `replace("{key}", text)`，参数值里的空格、`&`、`#`、中文
 * 会直接进 URL 字符串，`java.net.URI` 与 OkHttp 的 HttpUrl 都会判为非法，
 * 插件工具于是统一报「URL 格式不合法」——`plg_demo_search_repos`（query 含空格）与
 * `plg_demo_weather_now`（城市名）就是这么坏掉的。
 *
 * 编码口径统一用 RFC 3986 的 pct-encoding（空格 → `%20`，不用 `+`）：
 * query 与 path 段都合法，不必区分表单语义，也就不依赖服务端对 `+` 的解释。
 * `/` 也会被编码，路径参数因此无法跳出所在段（顺带挡住路径注入）。
 *
 * 同一参数的多次出现都会被替换；替换结果里的 `%` 是编码产物，不会再次被替换命中，
 * 因为搜索是从替换点之后继续的。
 */
internal fun substituteUrlTemplate(template: String, args: JsonObject): String {
    var result = template
    args.forEach { (key, value) ->
        val text = (value as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: return@forEach
        val marker = "{$key}"
        var from = 0
        while (true) {
            val at = result.indexOf(marker, from)
            if (at < 0) break
            val encoded = percentEncode(text)
            result = result.substring(0, at) + encoded + result.substring(at + marker.length)
            from = at + encoded.length
        }
    }
    return result
}

private const val HEX = "0123456789ABCDEF"

/** UTF-8 逐字节 pct-encoding；保留 RFC 3986 unreserved：字母数字与 `-._~`。 */
private fun percentEncode(text: String): String {
    val out = StringBuilder(text.length * 3)
    for (byte in text.toByteArray(Charsets.UTF_8)) {
        val code = byte.toInt() and 0xFF
        val ch = code.toChar()
        val unreserved = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
            ch == '-' || ch == '.' || ch == '_' || ch == '~'
        if (unreserved) {
            out.append(ch)
        } else {
            out.append('%').append(HEX[code shr 4]).append(HEX[code and 0x0F])
        }
    }
    return out.toString()
}
