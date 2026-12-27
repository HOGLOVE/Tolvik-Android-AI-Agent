package com.mobileagent.agent

import java.util.concurrent.ConcurrentHashMap

/**
 * 高危工具名单：能执行任意命令、操控整机界面，或**代码由第三方提供**的工具。
 *
 * 全局权限为「允许」时，这些工具仍需用户确认（设置项 `confirmHighRisk`，默认开）。
 * 静态名单只列「能力范围宽」的内置工具；插件工具（js / 动态 dex）由 [registerPluginTools]
 * 在工具注册时动态登记——插件代码不在宿主审核范围内，一律按高危处理。
 */
internal object HighRiskTools {
    val NAMES: Set<String> = setOf("run_shell", "device")

    // 插件工具名由「插件 id 前 4 位 + 工具名」拼成，随安装/卸载变化，故用可变集合；
    // 读写可能发生在不同线程（工具注册 vs 执行前判断），用并发 Set 避免加锁与 ConcurrentModification。
    private val pluginTools: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()

    /** 登记插件工具名。幂等：重复登记同一名字不会产生额外状态。保留供旧调用方/测试使用。 */
    fun registerPluginTools(names: Collection<String>) {
        if (names.isEmpty()) return
        pluginTools.addAll(names.filter { it.isNotBlank() })
    }

    /**
     * 原子替换插件工具名为 [names]（一次性覆盖当前全部登记）。
     *
     * 为什么需要它：`registerPluginTools` 只会累加、不会移除。插件卸载/禁用/取消信任后，
     * 旧工具名仍留在名单里被当成高危，虽然「多确认一次」不算越权，但会让名单无限膨胀、
     * 且与真实已加载插件状态脱节。PluginToolSource.tools() 每次拿到的是全量已加载工具，
     * 用它整表替换即可覆盖安装/卸载/启用/禁用/取消信任五种变化。
     *
     * 原子性：clear + addAll 之间若有执行线程来查 isHighRisk，存在「刚清空还没加回」的窗口——
     * 那会让本应高危的工具短暂被当成普通工具放行。用 synchronized 把替换与 isHighRisk 的读
     * 串到同一把锁上，消除这个窗口（NAMES 是静态常量，读它不受影响）。
     */
    fun replacePluginTools(names: Collection<String>) {
        val fresh = names.filter { it.isNotBlank() }.toSet()
        synchronized(pluginTools) {
            pluginTools.clear()
            pluginTools.addAll(fresh)
        }
    }

    /** 注销指定插件工具名（部分移除）；不存在的名字无副作用。 */
    fun unregisterPluginTools(names: Collection<String>) {
        if (names.isEmpty()) return
        synchronized(pluginTools) { pluginTools.removeAll(names) }
    }

    /** 已登记的插件工具名快照（测试与排查用）。 */
    fun pluginToolNames(): Set<String> = synchronized(pluginTools) { pluginTools.toSet() }

    /** 清空插件工具登记（插件全量重载/测试隔离用）。 */
    fun clearPluginTools() {
        pluginTools.clear()
    }

    fun isHighRisk(toolName: String): Boolean =
        toolName in NAMES || synchronized(pluginTools) { toolName in pluginTools }
}
