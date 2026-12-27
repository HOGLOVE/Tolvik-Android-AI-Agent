package com.mobileagent.agent.plugin.js

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolOutputMetadata
import com.mobileagent.agent.parseToolOutputCapabilities
import com.mobileagent.agent.pluginToolName
import com.mobileagent.model.normalizeToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import com.mobileagent.model.ToolResult

/** 把 JS 插件的一个工具包装成本应用可用的 [AgentTool]。 */
class JsPluginTool(
    pluginId: String,
    private val tool: JsTool,
    /** 插件清单声明的工具名前缀段；空 = 按插件 ID 前 4 位（历史规则）。 */
    toolPrefix: String = ""
) : AgentTool {

    override val name = pluginToolName(pluginId, tool.name, toolPrefix)
    override val description = tool.description
    override val sourceId = "plugin:$pluginId"
    override val isReadOnly = false

    /** 脚本可选声明的输出能力；未声明 → 安全默认（与旧 JS 插件行为一致）。 */
    override val outputMetadata: ToolOutputMetadata = parseToolOutputCapabilities(tool.outputCapabilitiesJson)

    private val schema: JsonObject = normalizeToolSchema(
        runCatching { Json.parseToJsonElement(tool.parametersJson).let { it as JsonObject } }.getOrNull()
    )

    override fun parametersSchema(): JsonObject = schema

    override fun properties(): JsonObject = JsonObject(emptyMap())

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            // 安全上限与截断状态与 Java/Kotlin 插件同一规则（pluginResultWithSafetyCap）：
            // 超限显式标记 truncated + 正文末尾标记，不静默截断。
            com.mobileagent.agent.plugin.pluginResultWithSafetyCap(JsRuntime.invoke(tool, args.toString()))
        } catch (t: JsEvalTimeout) {
            // 超时要跟「插件自己抛错」分开：前者通常是死循环/长循环，模型重试同样参数只会再烧一次
            ToolResult.error("JS 插件执行超时（${t.limitMs}ms），已中止；若是死循环请改写脚本")
        } catch (t: JsStackOverflow) {
            // 与超时分列：无限递归要改的是「递归终止条件」，不是「缩短耗时」，提示必须可操作
            ToolResult.error("JS 插件递归过深（超过 ${t.maxDepth} 层），已中止；请给递归加上终止条件或改成循环")
        } catch (t: JsRuntimeBusy) {
            // 「没轮到」≠「跑超时」：脚本一行都没执行，重试是安全的；不要让模型以为是死循环去改脚本
            ToolResult.error("JS 插件运行时正忙（等待 ${t.waitedMs}ms 仍未获得执行权，脚本未执行）；稍后重试即可")
        } catch (t: CancellationException) {
            // 用户取消不能被降级成「插件失败」：否则上层当成工具执行失败继续走后续流程。
            // 必须排在 Throwable 之前，否则永远不生效（与 DeviceScriptRunner 同口径；runCatching 同样会吞取消）
            throw t
        } catch (t: Throwable) {
            ToolResult.error("JS 插件失败: ${t.message ?: t::class.simpleName}")
        }
    }
}
