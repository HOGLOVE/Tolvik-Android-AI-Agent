package com.mobileagent.agent.plugin

import com.mobileagent.agent.ToolOutputMetadata
import com.mobileagent.agent.parseToolOutputCapabilities
import com.mobileagent.model.ToolResult

/**
 * 插件输出能力的**可选**协商接口（1.23.33 融合修订版，任务书 Batch 7）。
 *
 * 刻意不往 [PluginTool] 里加抽象方法：旧插件编译产物里没有这个方法，
 * 加进去会在运行期直接抛 AbstractMethodError。旧插件只要不实现本接口，
 * 宿主就走安全默认（不支持分页 → 自动降级为截断/摘要 + 引用）。
 *
 * 新插件按需实现，返回一段通用能力 JSON，例如：
 * ```
 * {"resultType":"records","supportsPaging":true,"supportsOffset":true,"maxPageChars":8000}
 * ```
 * 字段全部可选，未知字段忽略；宿主不认识任何插件专有字段。
 */
interface PluginToolOutputCapabilities {
    fun outputCapabilitiesJson(): String
}

/**
 * 读取插件声明的输出能力；未实现可选接口、抛异常或返回非法 JSON 时一律安全回落。
 * 宿主不假设插件支持摘要或分页（任务书 Batch 7.4/7.5）。
 */
internal fun pluginOutputMetadata(tool: PluginTool): ToolOutputMetadata {
    val raw = if (tool is PluginToolOutputCapabilities) {
        runCatching { tool.outputCapabilitiesJson() }.getOrNull()
    } else {
        null
    }
    return parseToolOutputCapabilities(raw)
}

/**
 * 插件结果的通用安全上限（字符）。
 *
 * 这不是「给模型的内联额度」——内联额度由 ToolOutputPolicy + 剩余预算统一决定。
 * 这里只防止插件返回无界文本把内存打爆；完整结果在此上限内原样落库，
 * 之后由信封按预算截断/分页，模型可用 recall_history 续读。
 *
 * 1.23.33 初版的 DynamicPluginTool 在包装层直接 take(8000)，全文在落库前就被
 * 销毁，引用续读永远只能拿到 8000 字——已修为该通用上限（与 JS 运行时同值）。
 */
const val PLUGIN_RESULT_SAFETY_CHARS = 256 * 1024

/**
 * 截断显式标记（二次完善 Batch 4）：达到安全上限时追加在正文末尾并随正文落库，
 * 模型与历史回灌都能看到「结果不完整」；信封层另在结构化摘要里给出 warning。
 * 绝不把被截断结果伪装成完整结果。
 */
const val PLUGIN_TRUNCATION_NOTICE =
    "\n…[插件输出超过宿主安全上限（$PLUGIN_RESULT_SAFETY_CHARS 字符），结果不完整，剩余内容已丢失且不可恢复]"

/**
 * 可选的有界输出接口（二次完善 Batch 4）：插件实现后，宿主把安全上限传进去，
 * 插件可在**自身执行阶段**就限制产出规模（分段生成、提前停读等），
 * 而不是先构造完整大字符串再被宿主截断。
 *
 * 限制说明（如实记录）：只实现旧 [PluginTool.invoke] 的插件仍会在其进程内
 * 先构造完整 String——宿主无法阻止插件自身的内存分配，只能保证截断状态显式、
 * 落库与交付有界。这是同步字符串契约的固有限制，不声称已解决。
 */
interface PluginToolBoundedOutput {
    fun invokeBounded(argsJson: String, maxChars: Int): String
}

/**
 * 统一的安全上限交付（Java/Kotlin 动态插件与 JS 插件共用同一规则，不按插件名特判）：
 * 未超限原样返回；超限截断到上限以内并追加显式标记、置 truncated。
 */
internal fun pluginResultWithSafetyCap(raw: String): ToolResult {
    if (raw.length <= PLUGIN_RESULT_SAFETY_CHARS) return ToolResult.ok(raw)
    val keep = PLUGIN_RESULT_SAFETY_CHARS - PLUGIN_TRUNCATION_NOTICE.length
    return ToolResult(raw.take(keep) + PLUGIN_TRUNCATION_NOTICE, truncated = true)
}