package com.mobileagent.agent

import com.mobileagent.agent.web.PluginWebAdapter
import com.mobileagent.agent.web.WebAccessAdapter
import com.mobileagent.agent.web.WebAccessAdapterSource
import com.mobileagent.agent.web.WebAdapterOption
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DECLARATIVE

/** 已启用的插件提供的工具来源；代码类插件（js/dynamic）还需已信任。 */
class PluginToolSource(
    private val pluginsProvider: () -> List<InstalledPlugin>,
    private val loader: (InstalledPlugin) -> List<AgentTool>
) : ToolSource, WebAccessAdapterSource {

    override val id: String = "plugin"
    override val displayName: String = "插件"
    override val kind: SourceKind = SourceKind.PLUGIN

    override fun tools(): List<AgentTool> {
        val loaded = pluginsProvider()
            .filter { it.enabled && (it.manifest.kind == PLUGIN_DECLARATIVE || it.trusted) }
            .flatMap { loader(it) }
        // 插件工具（含声明式插件调外部 HTTP、js 脚本、动态 dex）都不在宿主审核范围内：
        // 统一登记进高危名单，这样全局权限为「允许」时插件工具仍会弹确认。
        // 用整表替换而非累加：loaded 是「当前全部已加载插件工具」，一次覆盖安装/卸载/启用/
        // 禁用/取消信任五种状态变化——卸载后旧工具名不再命中，名单也不再随热更新无限膨胀。
        HighRiskTools.replacePluginTools(loaded.map { it.name })
        return loaded
    }

    /**
     * 内容指纹：已启用的插件清单（含 manifest 与 trusted）。
     *
     * 不能把加载出来的工具列表当指纹——那会真的去解压/加载插件，等于让判等偷偷做重活。
     */
    override fun cacheKey(): Any = pluginsProvider().filter { it.enabled }

    /**
     * 把声明了 `web` 能力的插件工具适配成通用联网能力（1.23.35）。
     *
     * 只对已启用且已信任（代码类）的插件生效；未声明 web 的插件完全不参与，
     * 因此旧插件的行为与之前逐字一致。
     */
    override fun webAdapters(): List<WebAccessAdapter> =
        pluginsProvider()
            .filter {
                it.enabled && it.manifest.web != null &&
                    (it.manifest.kind == PLUGIN_DECLARATIVE || it.trusted)
            }
            .flatMap { plugin ->
                val loaded = runCatching { loader(plugin) }.getOrDefault(emptyList())
                PluginWebAdapter.from(plugin, loaded)
            }

    /**
     * 判等指纹：只看 manifest，不加载插件代码。
     *
     * 过滤条件必须与 [webAdapters] 完全一致：未信任的代码类插件不会产出适配器，
     * 若指纹仍包含它，用户点「信任」后指纹不变，工具注册表会继续复用旧的空能力快照。
     */
    override fun webAdapterFingerprint(): Any =
        pluginsProvider()
            .filter {
                it.enabled && it.manifest.web != null &&
                    (it.manifest.kind == PLUGIN_DECLARATIVE || it.trusted)
            }
            .map { Triple(it.manifest.id, it.manifest.web, it.trusted) }

    /**
     * 设置页选项：只读 manifest，不调用 [loader]。
     *
     * 过滤条件与 [webAdapters] 逐条一致（enabled + 声明 web + 声明式或已信任），
     * 区别只是不加载工具：设置页每次进入都会枚举，加载全部插件会让页面明显卡顿。
     */
    override fun webAdapterOptions(): List<WebAdapterOption> =
        pluginsProvider()
            .filter {
                it.enabled && it.manifest.web != null &&
                    (it.manifest.kind == PLUGIN_DECLARATIVE || it.trusted)
            }
            .mapNotNull { plugin ->
                val spec = plugin.manifest.web?.takeIf { it.available } ?: return@mapNotNull null
                // 口径必须与 PluginWebAdapter.capabilities 完全一致：声明 supportsReadUrl
                // 但没填 readUrlTool 时运行时不算可读，设置页也不能把它列成候选项，
                // 否则用户会选中一个永远派不上用场的「幽灵读取器」。
                if (!spec.supportsReadUrl || spec.readUrlTool.isBlank()) return@mapNotNull null
                WebAdapterOption(
                    id = "plugin:${plugin.manifest.id}",
                    displayName = plugin.manifest.name.ifBlank { plugin.manifest.id },
                    priority = spec.priority.coerceIn(0, 1_000)
                )
            }
}

/**
 * 工具名的插件命名空间前缀（`plg_<段>_`）。
 *
 * 段优先取插件清单声明的 [toolPrefix]（通用能力：插件可自定义命名空间，
 * 避免与其它插件按 ID 前 4 位截出的前缀撞车）；未声明时回落插件 ID 前 4 位（历史规则）。
 * 两处都按 function.name 字符集做替换，防止点号等字符让整次请求 400。
 */
private val UNSAFE_PLUGIN_TOOL_CHARS = Regex("[^A-Za-z0-9_-]")

fun pluginToolPrefix(pluginId: String, toolPrefix: String = ""): String {
    val declared = toolPrefix.trim().replace(UNSAFE_PLUGIN_TOOL_CHARS, "_").take(40)
    val safePlugin = declared.ifEmpty {
        pluginId.take(4).replace(UNSAFE_PLUGIN_TOOL_CHARS, "_").ifBlank { "plug" }
    }
    return "plg_${safePlugin}_"
}

/**
 * 生成符合 OpenAI 兼容工具名约束的宿主工具名。
 * 插件 ID 与工具名都来自外部清单/脚本，不能直接拼接进 function.name：
 * 点号、空格、斜线等字符会导致部分 API（包括 DeepSeek）整次请求 400。
 * 保留原有前缀结构以尽量兼容既有插件工具权限设置。
 */
fun pluginToolName(pluginId: String, tool: String, toolPrefix: String = ""): String {
    val safeTool = tool.replace(UNSAFE_PLUGIN_TOOL_CHARS, "_").ifBlank { "tool" }
    // Function name 上限按 64 字符处理；截断工具名，保留插件命名空间。
    val prefix = pluginToolPrefix(pluginId, toolPrefix)
    return prefix + safeTool.take((64 - prefix.length).coerceAtLeast(1))
}
