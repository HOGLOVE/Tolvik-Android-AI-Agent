package com.mobileagent.agent.plugin.js

import com.mobileagent.agent.AgentTool
import com.mobileagent.model.InstalledPlugin

/** 加载 JS 插件的工具（经 [JsPluginRegistry] 缓存）。 */
object JsPluginLoader {

    fun load(plugin: InstalledPlugin, bridge: HostBridge): List<AgentTool> =
        JsPluginRegistry.tools(plugin) { bridge }
}
