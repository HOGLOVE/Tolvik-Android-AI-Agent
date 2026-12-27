package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.extension.ExtensionRepository
import com.mobileagent.agent.stringArg
import com.mobileagent.model.McpServerConfig
import com.mobileagent.model.TRANSPORT_HTTP
import com.mobileagent.model.TRANSPORT_STDIO
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.util.UUID

/** MCP 服务管理后端接口：解耦 ExtensionRepository 与纯 JVM 单元测试。 */
interface McpManagementBackend {
    suspend fun servers(): List<McpServerConfig>
    suspend fun saveServer(server: McpServerConfig)
    suspend fun deleteServer(id: String)
    suspend fun refreshServer(id: String): Result<Int>
}

/** 适配 [ExtensionRepository] 的默认实现。 */
class RepositoryMcpManagementBackend(
    private val repository: ExtensionRepository
) : McpManagementBackend {
    override suspend fun servers(): List<McpServerConfig> = repository.mcpServers.first()
    override suspend fun saveServer(server: McpServerConfig) = repository.saveServer(server)
    override suspend fun deleteServer(id: String) = repository.deleteServer(id)
    override suspend fun refreshServer(id: String): Result<Int> = repository.refreshServer(id)
}

/**
 * MCP 服务器管理工具：查看、新建（非密钥）、更新（非密钥）、启停、刷新工具列表、删除。
 *
 * 安全边界：
 * - `list` / `info` 对请求头一律脱敏（复用 [SettingsMasking.headers]），绝不回显明文令牌；
 * - `create` / `update` 拒绝写入请求头（可能含 API Key / Bearer Token），引导用户在「设置 → 扩展 → MCP」填写；
 * - `stdio` 会在本地启动子进程，因此 `create`/`update` 涉及 `stdio`（或修改 `command`）时强制逐次确认；
 * - `update` 修改 HTTP `url` 时强制逐次确认，若新旧 origin 变更则自动清空旧鉴权头防止凭证外泄；
 * - `delete` 为不可逆操作，逐次确认（`confirmPerCall = true`）。
 */
class McpManageTool(
    private val backend: McpManagementBackend,
    private val strings: PreviewStrings = DefaultPreviewStrings
) : AgentTool {

    override val name = "mcp_manage"
    override val description =
        "管理 MCP 服务器：list 列出已配置服务（请求头脱敏）、info 查看详情、" +
            "create 新建（无密钥）、update 更新名称/地址/命令、set_enabled 启用或停用、" +
            "refresh 连接并刷新远程工具列表、delete 删除服务。" +
            "安全限制：鉴权请求头（headers）不能在对话中写入，请由用户在「设置 → 扩展 → MCP」手动配置。"

    override val requiredArgs = listOf("action")
    override val confirmPerCall: Boolean get() = true

    override suspend fun needsConfirmation(args: JsonObject): Boolean {
        return when (args.stringArg("action").trim().lowercase()) {
            "delete" -> {
                val target = resolveServer(args.stringArg("id").trim(), args.stringArg("name").trim())
                target != null
            }
            "create" -> {
                if (args.containsKey("headers") && args.stringArg("headers").isNotBlank()) return false
                val name = args.stringArg("name").trim()
                val transport = normalizeTransport(args.stringArg("transport", TRANSPORT_HTTP)) ?: return false
                val command = args.stringArg("command").trim()
                transport == TRANSPORT_STDIO && name.isNotEmpty() && command.isNotEmpty()
            }
            "update" -> {
                if (args.containsKey("headers")) return false
                val id = args.stringArg("id").trim()
                val nameArg = args.stringArg("name").trim()
                val target = resolveServer(id, if (id.isEmpty()) nameArg else "") ?: return false
                val nextTransport = if (args.containsKey("transport")) {
                    normalizeTransport(args.stringArg("transport")) ?: return false
                } else {
                    target.transport
                }
                val nextUrl = if (args.containsKey("url")) args.stringArg("url").trim() else target.url
                val nextCommand = if (args.containsKey("command")) args.stringArg("command").trim() else target.command
                val stdioRisk = nextTransport == TRANSPORT_STDIO &&
                    (target.transport != TRANSPORT_STDIO || nextCommand != target.command) &&
                    nextCommand.isNotEmpty()
                val urlChanged = nextTransport == TRANSPORT_HTTP &&
                    args.containsKey("url") &&
                    nextUrl.isNotEmpty() &&
                    nextUrl != target.url
                stdioRisk || urlChanged
            }
            else -> false
        }
    }

    override suspend fun preview(args: JsonObject): String? {
        return when (args.stringArg("action").trim().lowercase()) {
            "delete" -> {
                val id = args.stringArg("id").trim()
                val name = args.stringArg("name").trim()
                val target = resolveServer(id, name) ?: return strings.mcpDeleteNotFound(id.ifEmpty { name })
                strings.mcpDeleteConfirm(target.name, target.id)
            }
            "create" -> {
                val transport = normalizeTransport(args.stringArg("transport", TRANSPORT_HTTP))
                if (transport != TRANSPORT_STDIO) return null
                val name = args.stringArg("name").trim()
                val command = args.stringArg("command").trim()
                if (name.isEmpty() || command.isEmpty()) return null
                strings.mcpStdioCreateConfirm(name, command)
            }
            "update" -> {
                val id = args.stringArg("id").trim()
                val nameArg = args.stringArg("name").trim()
                val target = resolveServer(id, if (id.isEmpty()) nameArg else "") ?: return null
                val nextTransport = if (args.containsKey("transport")) {
                    normalizeTransport(args.stringArg("transport")) ?: return null
                } else {
                    target.transport
                }
                val nextUrl = if (args.containsKey("url")) args.stringArg("url").trim() else target.url
                val nextCommand = if (args.containsKey("command")) args.stringArg("command").trim() else target.command
                val summary = buildList {
                    if (nextTransport == TRANSPORT_STDIO &&
                        (target.transport != TRANSPORT_STDIO || nextCommand != target.command)
                    ) {
                        add("transport=$TRANSPORT_STDIO, command=$nextCommand")
                    }
                    if (nextTransport == TRANSPORT_HTTP && args.containsKey("url") && nextUrl != target.url) {
                        val originChanged = target.headers.isNotBlank() && originOf(target.url) != originOf(nextUrl)
                        val suffix = if (originChanged) "（原鉴权头将自动清空）" else ""
                        add("url: ${target.url.ifBlank { "(空)" }} → $nextUrl$suffix")
                    }
                }.joinToString("\n")
                if (summary.isEmpty()) null else strings.mcpUpdateConfirm(target.name, target.id, summary)
            }
            else -> null
        }
    }

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "list / info / create / update / set_enabled / refresh / delete")
        }
        putJsonObject("id") {
            put("type", "string")
            put("description", "MCP 服务 ID（info / update / set_enabled / refresh / delete 时用于定位）")
        }
        putJsonObject("name") {
            put("type", "string")
            put("description", "MCP 服务显示名（create 必填；也可在定位时替代 id）")
        }
        putJsonObject("transport") {
            put("type", "string")
            put("description", "传输方式：http（默认）或 stdio")
        }
        putJsonObject("url") {
            put("type", "string")
            put("description", "HTTP 服务 URL（transport=http 时必填）")
        }
        putJsonObject("command") {
            put("type", "string")
            put("description", "stdio 启动命令（transport=stdio 时必填）")
        }
        putJsonObject("enabled") {
            put("type", "boolean")
            put("description", "是否启用（set_enabled 必填；create 默认 true）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        when (val action = args.stringArg("action", "list").trim().lowercase()) {
            "list" -> listServers()
            "info" -> serverInfo(args)
            "create" -> createServer(args)
            "update" -> updateServer(args)
            "set_enabled" -> toggleServer(args)
            "refresh" -> refreshServer(args)
            "delete" -> deleteServer(args)
            else -> ToolResult.error(
                "未知 action：$action（支持 list / info / create / update / set_enabled / refresh / delete）"
            )
        }
    }

    private suspend fun listServers(): ToolResult {
        val list = backend.servers()
        if (list.isEmpty()) return ToolResult.ok("（当前没有已配置的 MCP 服务）")
        val lines = list.joinToString("\n") { s ->
            val state = if (s.enabled) "启用" else "停用"
            val endpoint = if (s.transport == TRANSPORT_STDIO) {
                "cmd=${s.command.ifBlank { "(空)" }}"
            } else {
                "url=${s.url.ifBlank { "(空)" }}"
            }
            "[${s.id}] ${s.name} [$state, ${s.transport}] | $endpoint | tools=${s.tools.size}"
        }
        return ToolResult.ok(lines)
    }

    private suspend fun serverInfo(args: JsonObject): ToolResult {
        val key = args.stringArg("id").trim().ifEmpty { args.stringArg("name").trim() }
        if (key.isEmpty()) return ToolResult.error("info 需要提供 id 或 name")
        val s = resolveServer(args.stringArg("id").trim(), args.stringArg("name").trim())
            ?: return ToolResult.error("未找到 MCP 服务「$key」")
        val headersShown = if (s.headers.isBlank()) "(未配置)" else SettingsMasking.headers(s.headers)
        val toolsText = if (s.tools.isEmpty()) "(尚未拉取)" else s.tools.joinToString(", ") { it.name }
        return ToolResult.ok(
            buildString {
                append("id: ${s.id}\n")
                append("name: ${s.name}\n")
                append("enabled: ${s.enabled}\n")
                append("transport: ${s.transport}\n")
                if (s.transport == TRANSPORT_STDIO) {
                    append("command: ${s.command.ifBlank { "(空)" }}\n")
                } else {
                    append("url: ${s.url.ifBlank { "(空)" }}\n")
                    append("headers: $headersShown\n")
                }
                append("tools (${s.tools.size}): $toolsText")
            }
        )
    }

    private suspend fun createServer(args: JsonObject): ToolResult {
        if (args.containsKey("headers") && args.stringArg("headers").isNotBlank()) {
            return ToolResult.error("安全限制：鉴权请求头（headers）不能在对话中传入，请先创建服务后到「设置 → 扩展 → MCP」手动填写。")
        }
        val name = args.stringArg("name").trim()
        if (name.isEmpty()) return ToolResult.error("create 需要提供 name")
        val transport = normalizeTransport(args.stringArg("transport", TRANSPORT_HTTP))
            ?: return ToolResult.error("transport 仅支持 http 或 stdio")
        val url = args.stringArg("url").trim()
        val command = args.stringArg("command").trim()
        if (transport == TRANSPORT_HTTP && url.isEmpty()) {
            return ToolResult.error("HTTP 类型的 MCP 服务需要提供 url")
        }
        if (transport == TRANSPORT_STDIO && command.isEmpty()) {
            return ToolResult.error("stdio 类型的 MCP 服务需要提供 command")
        }
        val enabled = (args["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true
        val existing = backend.servers()
        val requestedId = args.stringArg("id").trim()
        if (requestedId.isNotEmpty() && !Regex("^[a-zA-Z0-9._-]{2,48}$").matches(requestedId)) {
            return ToolResult.error("MCP 服务 id 仅支持 2-48 位字母、数字、点、下划线或连字符")
        }
        val id = requestedId.ifEmpty { "mcp_${UUID.randomUUID().toString().take(8)}" }
        if (existing.any { it.id.equals(id, ignoreCase = true) }) {
            return ToolResult.error("已存在 ID 为「$id」的 MCP 服务，如需修改请用 action=update")
        }
        val server = McpServerConfig(
            id = id,
            name = name,
            transport = transport,
            url = if (transport == TRANSPORT_HTTP) url else "",
            command = if (transport == TRANSPORT_STDIO) command else "",
            headers = "",
            enabled = enabled
        )
        backend.saveServer(server)
        return ToolResult.ok("已创建 MCP 服务 [${server.id}] ${server.name}（$transport，enabled=$enabled）。如服务需要鉴权头，请到「设置 → 扩展 → MCP」填写。")
    }

    private suspend fun updateServer(args: JsonObject): ToolResult {
        if (args.containsKey("headers")) {
            return ToolResult.error("安全限制：鉴权请求头（headers）不能在对话中修改，请前往「设置 → 扩展 → MCP」手动配置。")
        }
        val id = args.stringArg("id").trim()
        val nameArg = args.stringArg("name").trim()
        val target = resolveServer(id, if (id.isEmpty()) nameArg else "")
            ?: return ToolResult.error("未找到目标 MCP 服务（请传正确的 id 或 name）")
        val nextTransport = if (args.containsKey("transport")) {
            normalizeTransport(args.stringArg("transport"))
                ?: return ToolResult.error("transport 仅支持 http 或 stdio")
        } else {
            target.transport
        }
        val nextName = if (id.isNotEmpty() && nameArg.isNotEmpty()) nameArg else target.name
        val nextUrl = if (args.containsKey("url")) args.stringArg("url").trim() else target.url
        val nextCommand = if (args.containsKey("command")) args.stringArg("command").trim() else target.command
        val nextEnabled = (args["enabled"] as? JsonPrimitive)?.booleanOrNull ?: target.enabled
        if (nextTransport == TRANSPORT_HTTP && nextUrl.isEmpty()) {
            return ToolResult.error("HTTP 类型的 MCP 服务 url 不能为空")
        }
        if (nextTransport == TRANSPORT_STDIO && nextCommand.isEmpty()) {
            return ToolResult.error("stdio 类型的 MCP 服务 command 不能为空")
        }
        // 安全防线：当 HTTP 服务切换 origin（协议/主机/端口）或改为 stdio 时，自动清空原有鉴权头，
        // 防止借助 update + refresh 将原服务凭证发送到不受信任的新端点。
        val oldOrigin = originOf(target.url)
        val newOrigin = originOf(nextUrl)
        val originChanged = oldOrigin == null || newOrigin == null || oldOrigin != newOrigin
        val clearedHeaders = target.headers.isNotBlank() && (
            nextTransport != TRANSPORT_HTTP || (nextUrl != target.url && originChanged)
            )
        val updated = target.copy(
            name = nextName,
            transport = nextTransport,
            url = if (nextTransport == TRANSPORT_HTTP) nextUrl else "",
            command = if (nextTransport == TRANSPORT_STDIO) nextCommand else "",
            headers = if (clearedHeaders) "" else target.headers,
            enabled = nextEnabled
        )
        backend.saveServer(updated)
        val extraNote = if (clearedHeaders) {
            "；因服务地址变更，已自动清空原有鉴权请求头以防凭证泄露，请前往「设置 → 扩展 → MCP」重新填写。"
        } else {
            ""
        }
        return ToolResult.ok("已更新 MCP 服务 [${updated.id}] ${updated.name}（$nextTransport，enabled=$nextEnabled）$extraNote")
    }

    private suspend fun toggleServer(args: JsonObject): ToolResult {
        val enabled = (args["enabled"] as? JsonPrimitive)?.booleanOrNull
            ?: return ToolResult.error("set_enabled 需要布尔参数 enabled")
        val target = resolveServer(args.stringArg("id").trim(), args.stringArg("name").trim())
            ?: return ToolResult.error("未找到目标 MCP 服务（请传正确的 id 或 name）")
        if (target.enabled == enabled) {
            return ToolResult.ok("MCP 服务「${target.name}」当前已处于${if (enabled) "启用" else "停用"}状态")
        }
        backend.saveServer(target.copy(enabled = enabled))
        return ToolResult.ok("已${if (enabled) "启用" else "停用"} MCP 服务「${target.name}」(${target.id})")
    }

    private suspend fun refreshServer(args: JsonObject): ToolResult {
        val target = resolveServer(args.stringArg("id").trim(), args.stringArg("name").trim())
            ?: return ToolResult.error("未找到目标 MCP 服务（请传正确的 id 或 name）")
        return backend.refreshServer(target.id).fold(
            onSuccess = { count -> ToolResult.ok("已刷新 MCP 服务「${target.name}」(${target.id})，共获取 $count 个工具") },
            onFailure = { e -> ToolResult.error("刷新 MCP 服务「${target.name}」失败：${e.message ?: "连接异常"}") }
        )
    }

    private suspend fun deleteServer(args: JsonObject): ToolResult {
        val target = resolveServer(args.stringArg("id").trim(), args.stringArg("name").trim())
            ?: return ToolResult.error("未找到目标 MCP 服务（请传正确的 id 或 name）")
        backend.deleteServer(target.id)
        return ToolResult.ok("已删除 MCP 服务「${target.name}」(${target.id})")
    }

    private suspend fun resolveServer(id: String, name: String): McpServerConfig? {
        val list = backend.servers()
        if (id.isNotEmpty()) {
            return list.firstOrNull { it.id.equals(id, ignoreCase = true) }
        }
        if (name.isNotEmpty()) {
            return list.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }
        return null
    }

    private fun normalizeTransport(raw: String): String? = when (raw.trim().lowercase()) {
        "", TRANSPORT_HTTP -> TRANSPORT_HTTP
        TRANSPORT_STDIO -> TRANSPORT_STDIO
        else -> null
    }

    private fun originOf(rawUrl: String): String? {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val port = when {
            uri.port > 0 -> uri.port
            scheme == "https" -> 443
            scheme == "http" -> 80
            else -> -1
        }
        return "$scheme://$host:$port"
    }
}
