package com.mobileagent.agent

/** 工具来源类型：内置 / MCP / Skill / 设备操作。 */
enum class SourceKind { BUILTIN, MCP, SKILL, PLUGIN, DEVICE }

/** 一组工具的来源。内置、MCP、Skill 等都实现它，注册表按来源聚合。 */
interface ToolSource {
    val id: String
    val displayName: String
    val kind: SourceKind
    fun tools(): List<AgentTool>

    /**
     * 缓存判等用的「内容指纹」。
     *
     * [com.mobileagent.agent.ToolRegistry.all] 用 `来源列表 ==` 判断能否复用上次的工具实例，
     * 而扩展发布时每次都会新建一批 Source 实例——不按内容判等的话，装了任一插件/MCP/技能后
     * 缓存永久失效，每轮对话都要重建全部工具对象。
     *
     * 用指纹而不是 `tools()` 的结果：后者会真的加载插件 dex / 起 MCP 连接，代价高。
     */
    fun cacheKey(): Any = id
}

/** 内置工具来源。 */
class BuiltinToolSource(private val provided: List<AgentTool>) : ToolSource {
    override val id: String = "builtin"
    override val displayName: String = "内置工具"
    override val kind: SourceKind = SourceKind.BUILTIN
    override fun tools(): List<AgentTool> = provided

    // 注册表按“来源列表相等”判断缓存能否复用，而调用方每次都会新建一个包装同一份工具列表的实例，
    // 不按内容判等的话缓存永远命中不了。
    override fun cacheKey(): Any = provided

    override fun equals(other: Any?): Boolean =
        other is BuiltinToolSource && other.provided == provided

    override fun hashCode(): Int = provided.hashCode()
}
