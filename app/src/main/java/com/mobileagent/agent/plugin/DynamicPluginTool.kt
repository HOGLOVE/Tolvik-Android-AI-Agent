package com.mobileagent.agent.plugin

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolOutputMetadata
import com.mobileagent.agent.pluginToolName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import com.mobileagent.model.ToolResult

/** 把动态插件的 [PluginTool] 包装成本应用可用的 [AgentTool]。 */
class DynamicPluginTool(
    pluginId: String,
    private val tool: PluginTool,
    /** 插件清单声明的工具名前缀段；空 = 按插件 ID 前 4 位（历史规则）。 */
    toolPrefix: String = ""
) : AgentTool {

    override val name = pluginToolName(pluginId, tool.name, toolPrefix)
    override val description = tool.description
    override val sourceId = "plugin:$pluginId"
    override val isReadOnly = false

    /**
     * 输出能力协商（1.23.33 融合修订版）：插件实现了可选接口才读，否则安全默认。
     * 旧插件（按旧 PluginTool 编译的产物）不受影响。
     */
    override val outputMetadata: ToolOutputMetadata = pluginOutputMetadata(tool)

    private val schema: JsonObject =
        runCatching { Json.parseToJsonElement(tool.parametersJson()).let { it as JsonObject } }
            .getOrElse { JsonObject(emptyMap()) }

    override fun parametersSchema(): JsonObject = schema

    override fun properties(): JsonObject = JsonObject(emptyMap())

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        // 不在包装层按内联额度截断：全文必须原样落库，否则引用续读只能拿到半截结果。
        // 这里只挡「无界返回」：超限时显式标记截断状态（truncated + 正文末尾标记），
        // 交给信封按剩余预算决定截断/分页/摘要。实现了可选有界接口的插件优先走它，
        // 让插件在执行阶段就限制产出规模。
        try {
            val raw = if (tool is PluginToolBoundedOutput) {
                tool.invokeBounded(args.toString(), PLUGIN_RESULT_SAFETY_CHARS)
            } else {
                tool.invoke(args.toString())
            }
            pluginResultWithSafetyCap(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error("插件工具失败: ${e.message ?: e::class.simpleName}")
        }
    }
}
