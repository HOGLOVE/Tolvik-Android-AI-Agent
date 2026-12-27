package com.mobileagent.agent

import com.mobileagent.agent.tools.ReadUrlTool
import com.mobileagent.agent.tools.WebSearchTool
import com.mobileagent.agent.web.WebAccessAdapter
import com.mobileagent.agent.web.WebAccessRegistry
import com.mobileagent.model.Defaults

/**
 * 通用联网工具来源（1.23.35，任务书 3.3）。
 *
 * 只有用户开启联网（[enabled]）且至少有一个适配器声明了对应能力时，才把
 * `web_search` / `read_url` 交给模型。旧供应商、旧插件与本功能完全隔离：
 * 没有适配器时这两个工具根本不会出现，更不会影响其他工具。
 */
class WebToolSource(
    private val adaptersProvider: () -> List<WebAccessAdapter>,
    private val enabled: () -> Boolean,
    /** 轻量能力指纹（不得加载插件）；默认只取内置适配器标识。 */
    private val fingerprintProvider: () -> Any = { adaptersProvider().map { it.id } },
    /** 用户配置的首选 Read URL 适配器；空 = 按能力优先级自动选择。 */
    private val preferredReadAdapterId: () -> String = { "" }
) : ToolSource {

    override val id: String = "web"
    override val displayName: String = "联网能力"
    override val kind: SourceKind = SourceKind.BUILTIN

    override fun tools(): List<AgentTool> {
        if (!enabled()) return emptyList()
        val registry = WebAccessRegistry(adaptersProvider())
        return buildList {
            if (registry.searchAdapter() != null) add(WebSearchTool(registry, enabled))
            if (registry.readUrlAdapter() != null) {
                add(ReadUrlTool(registry, enabled, preferredReadAdapterId))
            }
        }
    }

    /** 缓存键包含开关、首选适配器与能力指纹：设置变化后立即生效。 */
    override fun cacheKey(): Any = listOf(enabled(), preferredReadAdapterId(), fingerprintProvider())
}

/**
 * 旧版本工具迁移策略（1.23.35 整合修复 T07 / 测试 50）。
 *
 * 联网关闭时不得把 web_search / read_url 预授权进 enabled_tools；
 * 只有用户本来就开着联网才补授权，其余情况等用户主动开启时原子加入。
 */
object WebToolMigrationPolicy {
    fun toolsToGrant(searchEnabled: Boolean): Set<String> =
        if (searchEnabled) setOf(Defaults.WEB_SEARCH_TOOL, Defaults.READ_URL_TOOL) else emptySet()
}
