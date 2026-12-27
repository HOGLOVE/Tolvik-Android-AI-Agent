package com.mobileagent.agent.plugin

/**
 * 动态插件的稳定宿主接口。
 *
 * 插件编译时依赖本文件的接口（保持包名/类名/签名一致），但**不要把本文件随插件一起打包**，
 * 运行时由宿主 App 的类加载器提供，否则会出现两份类导致类型不匹配。
 * invoke 为同步阻塞调用（宿主会放到 IO 线程），以避免插件依赖协程库。
 */
interface PluginEntry {
    fun tools(): List<PluginTool>
}

interface PluginTool {
    val name: String
    val description: String

    /** 返回完整 JSON Schema 字符串。 */
    fun parametersJson(): String

    /** 执行并返回文本结果。 */
    fun invoke(argsJson: String): String
}
