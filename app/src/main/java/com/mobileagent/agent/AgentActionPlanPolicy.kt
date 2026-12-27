package com.mobileagent.agent

/**
 * 文本是否以「行动描述」收尾（1.24.9）：模型只说了一段计划却没调用工具。
 *
 * 判据保守——只在明确的预告形态命中（句末冒号 / 末句开头的自发行动预告词），
 * 排除面向用户的礼貌收尾或建议（如「有其他问题我会继续协助」「下一步你可以…」），
 * 避免把正常结论误判为未完成。命中后由 AgentRunner 先续推一次，用尽次数才收尾并标
 * [com.mobileagent.model.STATUS_INTERRUPTED]。
 */
internal fun endsWithActionPlan(content: String): Boolean {
    val trimmed = content.trimEnd()
    if (trimmed.isEmpty()) return false
    // 以冒号收尾：「计划如下：」「接下来我会做三件事：」
    if (trimmed.endsWith("：") || trimmed.endsWith(":")) return true
    val tail = trimmed.split('。', '！', '？', '\n').lastOrNull { it.isNotBlank() }?.trim().orEmpty()
    if (tail.isEmpty()) return false
    // 排除面向用户的客套收尾或行动建议，避免误判正常结束的回答。
    val politeOrUserDirected = listOf(
        "下一步你", "下一步可以", "下一步请", "下一步建议",
        "我会继续协助", "我会继续帮助", "我会随时", "随时告诉我", "有其他问题", "如有需要"
    )
    if (politeOrUserDirected.any { tail.contains(it) }) return false
    // 剥离常见过渡前缀后再检查是否以「模型自身即将行动」的预告词开头。
    val clause = tail.split('，', ',', '；', ';').lastOrNull { it.isNotBlank() }?.trim().orEmpty()
    val leadPrefixes = listOf("接下来", "下面", "现在", "然后", "首先", "好的", "好", "那", "那么")
    var normalized = clause
    for (p in leadPrefixes) {
        if (normalized.startsWith(p)) {
            normalized = normalized.removePrefix(p).trimStart()
            break
        }
    }
    val actionStarts = listOf(
        "我将", "我会", "我准备", "我打算", "我这就去", "我现在开始", "我开始执行",
        "这就去", "现在开始", "开始执行", "让我先", "先让我", "下一步我", "下一步将", "下一步会"
    )
    return actionStarts.any { normalized.startsWith(it) }
}
