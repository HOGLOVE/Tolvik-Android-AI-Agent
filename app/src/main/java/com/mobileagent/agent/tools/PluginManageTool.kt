package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.extension.ExtensionRepository
import com.mobileagent.agent.extension.PluginFileEntry
import com.mobileagent.agent.plugin.PluginProviderRegistry
import com.mobileagent.agent.pluginToolName
import com.mobileagent.agent.stringArg
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginToolSpec
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** 插件管理后端接口：解耦 ExtensionRepository 与纯 JVM 单元测试。 */
interface PluginManagementBackend {
    fun installedPlugins(): List<InstalledPlugin>
    suspend fun listFiles(id: String): List<PluginFileEntry>
    suspend fun setEnabled(plugin: InstalledPlugin, enabled: Boolean)
    suspend fun uninstall(id: String)
    suspend fun updateDeclarative(pluginId: String, manifest: PluginManifest): Result<InstalledPlugin> =
        Result.failure(UnsupportedOperationException("当前后端不支持更新声明式插件"))
}

/** 适配 [ExtensionRepository] + [PluginProviderRegistry] 的默认后端。 */
class RepositoryPluginManagementBackend(
    private val repository: ExtensionRepository,
    private val providerRegistry: PluginProviderRegistry
) : PluginManagementBackend {
    override fun installedPlugins(): List<InstalledPlugin> = repository.installedPlugins()
    override suspend fun listFiles(id: String): List<PluginFileEntry> = repository.listPluginFiles(id)
    override suspend fun setEnabled(plugin: InstalledPlugin, enabled: Boolean) {
        val next = plugin.copy(enabled = enabled)
        if (!enabled) providerRegistry.stop(plugin.manifest.id)
        repository.setPlugin(next)
        if (enabled) providerRegistry.ensureStarted(next)
    }
    override suspend fun uninstall(id: String) {
        providerRegistry.stop(id)
        repository.deletePlugin(id)
    }
    override suspend fun updateDeclarative(pluginId: String, manifest: PluginManifest): Result<InstalledPlugin> =
        repository.updateDeclarativePlugin(pluginId, manifest)
}

/**
 * 插件管理工具：查看已安装插件清单与能力摘要、启用/停用、更新声明式插件元数据、卸载。
 *
 * 权限与安全红线：
 * - `list` / `info`：只读查询；
 * - `set_enabled`：遵循用户全局工具权限；若目标为未信任的代码类插件，拒绝直接启用（PROPOSE）；
 * - `update_declarative`：会修改注入系统提示词或 HTTP 工具定义，逐次确认（`confirmPerCall = true`）；
 *   且禁止在 `tools_json` 中写入任何敏感鉴权请求头（复用 [SettingsMasking.hasSensitiveHeader]）；
 * - `uninstall`：不可逆且会清理加密凭证与目录，逐次确认（`confirmPerCall = true`）；
 * - `trust` / `edit_code`：一律拒绝（PROPOSE），必须由用户在「设置 → 扩展 → 插件」亲自操作。
 */
class PluginManageTool(
    private val backend: PluginManagementBackend,
    private val strings: PreviewStrings = DefaultPreviewStrings
) : AgentTool {

    override val name = "plugin"
    override val description =
        "管理已安装的插件：list 列出插件摘要、info 查看指定插件的清单/工具/供应商/联网能力与文件、" +
            "set_enabled 启用或停用插件、update_declarative 更新声明式插件的非代码元数据（name/description/prompt/tool_prefix/tools_json）、uninstall 卸载插件。" +
            "安全限制：授予代码类插件信任或修改插件代码不能由 AI 代办，需用户在「设置 → 扩展 → 插件」手动操作。"

    override val requiredArgs = listOf("action")
    override val confirmPerCall: Boolean get() = true

    override suspend fun needsConfirmation(args: JsonObject): Boolean {
        val id = args.stringArg("id").trim()
        if (id.isEmpty()) return false
        return when (args.stringArg("action").trim().lowercase()) {
            "uninstall" -> backend.installedPlugins().any { it.manifest.id == id }
            "update_declarative" -> {
                val plugin = backend.installedPlugins().firstOrNull { it.manifest.id == id }
                plugin != null && plugin.manifest.kind == PLUGIN_DECLARATIVE
            }
            else -> false
        }
    }

    override suspend fun preview(args: JsonObject): String? {
        val id = args.stringArg("id").trim()
        return when (args.stringArg("action").trim().lowercase()) {
            "uninstall" -> {
                val plugin = backend.installedPlugins().firstOrNull { it.manifest.id == id }
                    ?: return strings.pluginUninstallNotFound(id)
                strings.pluginUninstallConfirm(plugin.manifest.name, plugin.manifest.id)
            }
            "update_declarative" -> {
                val plugin = backend.installedPlugins().firstOrNull { it.manifest.id == id }
                    ?: return null
                if (plugin.manifest.kind != PLUGIN_DECLARATIVE) return null
                val fields = listOf("name", "description", "prompt", "tool_prefix", "tools_json")
                    .filter { args.containsKey(it) }
                val summary = if (fields.isEmpty()) "(无变更字段)" else fields.joinToString(", ")
                strings.pluginUpdateDeclarativeConfirm(plugin.manifest.name, plugin.manifest.id, summary)
            }
            else -> null
        }
    }

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "list / info / set_enabled / update_declarative / uninstall")
        }
        putJsonObject("id") {
            put("type", "string")
            put("description", "插件 ID（info / set_enabled / update_declarative / uninstall 时必填）")
        }
        putJsonObject("enabled") {
            put("type", "boolean")
            put("description", "set_enabled 时必填：true 启用 / false 停用")
        }
        putJsonObject("name") {
            put("type", "string")
            put("description", "update_declarative 可选：插件新名称")
        }
        putJsonObject("description") {
            put("type", "string")
            put("description", "update_declarative 可选：插件新描述")
        }
        putJsonObject("prompt") {
            put("type", "string")
            put("description", "update_declarative 可选：注入的系统提示词片段")
        }
        putJsonObject("tool_prefix") {
            put("type", "string")
            put("description", "update_declarative 可选：工具名前缀段")
        }
        putJsonObject("tools_json") {
            put("type", "string")
            put("description", "update_declarative 可选：声明式 HTTP 工具列表 JSON 数组（PluginToolSpec[]）；禁止传入鉴权请求头")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        when (val action = args.stringArg("action", "list").trim().lowercase().ifEmpty { "list" }) {
            "list" -> listPlugins()
            "info" -> pluginInfo(args.stringArg("id").trim())
            "set_enabled" -> togglePlugin(args)
            "update_declarative" -> updateDeclarative(args)
            "uninstall" -> uninstallPlugin(args.stringArg("id").trim())
            "edit" -> ToolResult.error(
                "声明式插件请改用 action=update_declarative 编辑元数据或 tools_json；代码类插件请前往「设置 → 扩展 → 插件」手动修改。"
            )
            "trust", "edit_code" -> ToolResult.error(
                "安全限制：插件信任确认与代码修改只能由用户在「设置 → 扩展 → 插件」手动完成，AI 无权代办。"
            )
            else -> ToolResult.error(
                "未知 action：$action（支持 list / info / set_enabled / update_declarative / uninstall）"
            )
        }
    }

    private fun listPlugins(): ToolResult {
        val plugins = backend.installedPlugins()
        if (plugins.isEmpty()) return ToolResult.ok("（没有已安装插件）")
        val lines = plugins.joinToString("\n") { p ->
            val caps = buildList {
                if (p.manifest.tools.isNotEmpty()) add("${p.manifest.tools.size}个声明工具")
                if (p.manifest.provider != null) add("模型供应商")
                if (p.manifest.web?.available == true) add("联网能力")
            }.joinToString("/").ifEmpty { "常规" }
            "- ${p.manifest.id} | ${p.manifest.name} v${p.manifest.version} [${p.manifest.kind}]" +
                " enabled=${p.enabled} trusted=${p.trusted} ($caps)"
        }
        return ToolResult.ok(lines)
    }

    private suspend fun pluginInfo(id: String): ToolResult {
        if (id.isEmpty()) return ToolResult.error("info 需要插件 id")
        val plugin = backend.installedPlugins().firstOrNull { it.manifest.id == id }
            ?: return ToolResult.error("未找到插件：$id")
        val files = backend.listFiles(id)
        val m = plugin.manifest
        return ToolResult.ok(
            buildString {
                append("插件：").append(m.name).append(" (id=").append(m.id).append(")\n")
                append("版本：").append(m.version).append(" | 类型：").append(m.kind).append('\n')
                append("状态：").append(if (plugin.enabled) "已启用" else "已停用")
                append(" | 信任：").append(if (m.kind == PLUGIN_DECLARATIVE || plugin.trusted) "已信任" else "未信任")
                append('\n')
                if (plugin.sourceUrl.isNotBlank()) append("来源：").append(plugin.sourceUrl).append('\n')
                if (m.description.isNotBlank()) append("描述：").append(m.description).append('\n')
                if (m.toolPrefix.isNotBlank()) append("工具前缀段：").append(m.toolPrefix).append('\n')
                if (m.tools.isNotEmpty()) {
                    append("声明工具（").append(m.tools.size).append("）：\n")
                    m.tools.forEach { t ->
                        val hostName = pluginToolName(m.id, t.name, m.toolPrefix)
                        append("  - ").append(hostName).append(" (").append(t.method).append(' ').append(t.url.ifBlank { "未配置URL" }).append(")")
                        if (t.description.isNotBlank()) append("：").append(t.description)
                        append('\n')
                    }
                }
                m.provider?.let { prov ->
                    append("模型供应商：").append(prov.displayName.ifBlank { m.name })
                    if (prov.defaultModel.isNotBlank()) append("（默认模型 ").append(prov.defaultModel).append("）")
                    append('\n')
                }
                m.web?.takeIf { it.available }?.let { web ->
                    append("联网能力：search=").append(web.supportsSearch)
                    append(", readUrl=").append(web.supportsReadUrl)
                    if (web.readUrlHosts.isNotEmpty()) append(", hosts=").append(web.readUrlHosts.joinToString(", "))
                    append('\n')
                }
                if (m.prompt.isNotBlank()) {
                    append("系统提示词片段：").append(m.prompt.take(300))
                    if (m.prompt.length > 300) append("…（共 ${m.prompt.length} 字符）")
                    append('\n')
                }
                if (files.isNotEmpty()) {
                    append("包内文件（").append(files.size).append("）：")
                    append(files.joinToString(", ") { it.path }).append('\n')
                }
            }.trimEnd()
        )
    }

    private suspend fun togglePlugin(args: JsonObject): ToolResult {
        val id = args.stringArg("id").trim()
        if (id.isEmpty()) return ToolResult.error("set_enabled 需要插件 id")
        val enabled = (args["enabled"] as? JsonPrimitive)?.booleanOrNull
            ?: return ToolResult.error("set_enabled 需要布尔参数 enabled")
        val plugin = backend.installedPlugins().firstOrNull { it.manifest.id == id }
            ?: return ToolResult.error("未找到插件：$id")
        if (enabled && plugin.manifest.kind != PLUGIN_DECLARATIVE && !plugin.trusted) {
            return ToolResult.error(
                "插件「${plugin.manifest.name}」为代码类插件且尚未信任，AI 无权自动信任并启用。" +
                    "请前往「设置 → 扩展 → 插件」手动确认信任。"
            )
        }
        backend.setEnabled(plugin, enabled)
        return ToolResult.ok("已${if (enabled) "启用" else "停用"}插件「${plugin.manifest.name}」。")
    }

    private suspend fun updateDeclarative(args: JsonObject): ToolResult {
        val id = args.stringArg("id").trim()
        if (id.isEmpty()) return ToolResult.error("update_declarative 需要插件 id")
        val plugin = backend.installedPlugins().firstOrNull { it.manifest.id == id }
            ?: return ToolResult.error("未找到插件：$id")
        if (plugin.manifest.kind != PLUGIN_DECLARATIVE) {
            return ToolResult.error("安全限制：仅声明式插件（$PLUGIN_DECLARATIVE）支持通过对话编辑元数据；代码类插件请在「设置 → 扩展 → 插件」手动操作。")
        }
        val m = plugin.manifest
        val nextName = if (args.containsKey("name")) args.stringArg("name").trim() else m.name
        if (nextName.isBlank()) return ToolResult.error("插件名称不能为空")
        val nextDesc = if (args.containsKey("description")) args.stringArg("description") else m.description
        val nextPrompt = if (args.containsKey("prompt")) args.stringArg("prompt") else m.prompt
        val nextPrefix = if (args.containsKey("tool_prefix")) args.stringArg("tool_prefix").trim() else m.toolPrefix
        val nextTools = if (args.containsKey("tools_json")) {
            val rawTools = args.stringArg("tools_json").trim()
            val parsed = runCatching {
                TOOLS_JSON.decodeFromString(ListSerializer(PluginToolSpec.serializer()), rawTools)
            }.getOrElse {
                return ToolResult.error("tools_json 解析失败：${it.message ?: "需要 PluginToolSpec 数组"}")
            }
            for (t in parsed) {
                if (SettingsMasking.hasSensitiveHeader(t.headers)) {
                    return ToolResult.error("安全限制：工具「${t.name}」包含敏感鉴权请求头，禁止通过对话写入，请前往「设置 → 扩展 → 插件」手动配置。")
                }
            }
            parsed
        } else {
            m.tools
        }
        val updated = m.copy(
            name = nextName,
            description = nextDesc,
            prompt = nextPrompt,
            toolPrefix = nextPrefix,
            tools = nextTools
        )
        return backend.updateDeclarative(id, updated).fold(
            onSuccess = { ToolResult.ok("已更新声明式插件「${it.manifest.name}」($id)") },
            onFailure = { e -> ToolResult.error("更新声明式插件失败：${e.message ?: "未知错误"}") }
        )
    }

    private suspend fun uninstallPlugin(id: String): ToolResult {
        if (id.isEmpty()) return ToolResult.error("uninstall 需要插件 id")
        val plugin = backend.installedPlugins().firstOrNull { it.manifest.id == id }
            ?: return ToolResult.error("未找到插件：$id")
        backend.uninstall(id)
        return ToolResult.ok("已卸载插件「${plugin.manifest.name}」($id)，并清理其本地文件与工具注册。")
    }

    private companion object {
        val TOOLS_JSON = Json { ignoreUnknownKeys = true }
    }
}
