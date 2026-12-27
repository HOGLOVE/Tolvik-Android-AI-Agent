package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.agent.web.SafeDns
import com.mobileagent.data.db.TodoDao
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.TodoEntity
import com.mobileagent.net.HttpClients
import com.mobileagent.util.asTextOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import com.mobileagent.model.ToolResult

private val ALLOWED_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")

/** 把方法/请求头/请求体拼成 OkHttp 请求（纯函数，便于单测）。 */
internal fun buildHttpRequest(
    method: String,
    url: String,
    headers: String,
    body: String,
    contentType: String
): Request {
    val builder = Request.Builder().url(url)
    headers.lineSequence().forEach { line ->
        val index = line.indexOf(':')
        if (index > 0) {
            val key = line.substring(0, index).trim()
            val value = line.substring(index + 1).trim()
            if (key.isNotEmpty()) builder.header(key, value)
        }
    }
    val verb = method.uppercase().ifBlank { "GET" }
    val media = contentType.trim().ifBlank { "application/json" }.toMediaType()
    builder.method(verb, if (verb == "GET" || verb == "HEAD") null else body.toRequestBody(media))
    return builder.build()
}

class HttpFetchTool(
    http: OkHttpClient = HttpClients.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        // 每一跳（含重定向）都重新过 SSRF 守卫，见 ssrfGuardInterceptor
        .addNetworkInterceptor(ssrfGuardInterceptor)
        .build(),
    /**
     * 允许走明文 `http://` 的主机。默认取「当前供应商在设置里配的那份」，
     * 用函数回调保证用户改完设置下一跳就生效，不必重建工具。
     */
    cleartextHosts: () -> Collection<String> = { currentCleartextHosts() }
) : AgentTool {

    /** 与 SSRF 守卫同层挂载：application interceptor 只看得到首跳，302 就能绕过。 */
    internal val client: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor(cleartextGuardInterceptor(cleartextHosts))
        // R-06：入口 checkOutboundHost 只做字面校验，域名解析到内网仍能通过；
        // 建连时用 SafeDns 再判一次，解析结果与真正连接的 IP 是同一份，重绑定窗口随之关闭。
        // 放行 CGNAT（100.64/10）以免 Tailscale MagicDNS 与企业内网 DNS 全部失效。
        .dns(SafeDns(allowCgnat = true))
        .build()

    override val name = "http_fetch"
    override val description =
        "发起 HTTP 请求（GET/POST/PUT/PATCH/DELETE/HEAD），可带自定义请求头与请求体；" +
            "仅 http/https，返回状态码与正文（截断）"

    // http_fetch 能发 POST/PUT/PATCH/DELETE，不是只读工具：否则会被当作可并行执行、并与“只读”展示不符
    override val isReadOnly = false
    override val requiredArgs = listOf("url")

    /** 响应正文来自任意远端，按不可信处理（1.23.44）。 */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("url") {
            put("type", "string")
            put("description", "完整的 http(s) 地址")
        }
        putJsonObject("method") {
            put("type", "string")
            put("description", "HTTP 方法，默认 GET；可选 POST/PUT/PATCH/DELETE/HEAD")
        }
        putJsonObject("headers") {
            put("type", "string")
            put("description", "自定义请求头，每行一条 `Key: Value`")
        }
        putJsonObject("body") {
            put("type", "string")
            put("description", "请求体（POST/PUT/PATCH 时使用）")
        }
        putJsonObject("content_type") {
            put("type", "string")
            put("description", "请求体类型，默认 application/json")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val url = args.stringArg("url")
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return@withContext ToolResult.error("仅支持 http/https 地址")
        }

        // SSRF 守卫：不让模型借 http_fetch 访问本机/内网（127.0.0.1、192.168.x.x、169.254.x.x 等）
        when (val check = checkOutboundHost(url)) {
            is UrlCheck.Blocked -> return@withContext ToolResult.error(check.reason)
            UrlCheck.Allowed -> Unit
        }

        val method = args.stringArg("method", "GET").uppercase().ifBlank { "GET" }
        if (method !in ALLOWED_METHODS) {
            return@withContext ToolResult.error("不支持的方法: $method")
        }

        val request = runCatching {
            buildHttpRequest(
                method = method,
                url = url,
                headers = args.stringArg("headers"),
                body = args.stringArg("body"),
                contentType = args.stringArg("content_type", "application/json")
            )
        }.getOrElse { return@withContext ToolResult.error("请求构造失败: ${it.message}") }

        val (code, text) = try {
            client.executeText(request, MAX_BYTES, MAX_CHARS)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext ToolResult.error("请求失败: ${e.message}")
        }
        ToolResult.ok("HTTP $code\n$text")
    }

    private companion object {
        const val MAX_CHARS = 8000
        const val MAX_BYTES = 32_000L
    }
}

/** 待办清单：持久保存到数据库，重启后仍在。 */
class TodoTool(private val dao: TodoDao) : AgentTool {

    override val name = "todo"
    override val description = "管理待办清单（持久保存，重启后仍在）：add(添加)、list(查看)、done(完成)、remove(删除)、clear(清空)"

    override val requiredArgs = listOf("action")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "add / list / done / remove / clear")
        }
        putJsonObject("text") {
            put("type", "string")
            put("description", "add 时的待办内容")
        }
        putJsonObject("index") {
            put("type", "integer")
            put("description", "done / remove 时的序号（从 1 开始，对应 list 的顺序）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        when (val action = args.stringArg("action", "list")) {
            "add" -> {
                val text = args.stringArg("text")
                if (text.isBlank()) return@withContext ToolResult.error("text 不能为空")
                val count = dao.all().size
                if (count >= MAX_ITEMS) {
                    return@withContext ToolResult.error("待办已达上限 $MAX_ITEMS 项，请先清理")
                }
                dao.insert(TodoEntity(text = text, done = false, createdAt = System.currentTimeMillis()))
                ToolResult.ok("已添加 #${count + 1}: $text")
            }

            "done", "remove" -> {
                val index = args["index"].asTextOrNull()?.toIntOrNull()
                    ?: return@withContext ToolResult.error("index 无效")
                val items = dao.all()
                if (index !in 1..items.size) return@withContext ToolResult.error("序号超出范围（共 ${items.size} 项）")
                val target = items[index - 1]
                if (action == "done") {
                    dao.setDone(target.id, true)
                    ToolResult.ok("已完成 #$index: ${target.text}")
                } else {
                    dao.delete(target.id)
                    ToolResult.ok("已删除 #$index: ${target.text}")
                }
            }

            "clear" -> {
                val count = dao.all().size
                dao.clear()
                ToolResult.ok("已清空 $count 项")
            }

            "list" -> ToolResult.ok(render(dao.all()))
            else -> ToolResult.error("未知 action: $action")
        }
    }

    internal companion object {
        const val MAX_ITEMS = 100

        fun render(items: List<TodoEntity>): String {
            if (items.isEmpty()) return "(待办为空)"
            return items.mapIndexed { i, item ->
                "${i + 1}. [${if (item.done) "x" else " "}] ${item.text}"
            }.joinToString("\n")
        }
    }
}

fun defaultUtilityTools(provider: WorkspaceProvider, todoDao: TodoDao): List<AgentTool> =
    listOf(HttpFetchTool(), TodoTool(todoDao), SearchTool(provider))
