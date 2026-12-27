package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL

/**
 * 从 DB 重建回灌历史（1.23.33 融合修订版，任务书 Batch 6）。
 *
 * 与 1.23.33 初版的区别：初版对每条 tool 消息独立按「窗口份额」渲染，
 * 既不看剩余预算，也不在多条之间扣减——恢复会话时几十条大结果会各自按满额
 * 展开，合起来远超窗口（「本轮截短、恢复后膨胀」）。
 *
 * 这里按 DB 顺序重放**与本轮完全相同的交付过程**：
 * - 遇到带 tool_calls 的 assistant 消息 = 一个工具轮的开始，用「到此刻为止的
 *   历史占用 + 系统段 + 工具 schema」重新播种分配器（与 [ToolExecutionEngine]
 *   在 executeToolCalls 入口的口径一致）；
 * - 该轮的 tool 结果按落库顺序逐条交付、逐条原子扣减；
 * - 每条渲染完的实际字符都计入历史占用，供下一轮播种。
 *
 * 因此「同一段有序历史 + 同一预算种子 ⇒ 生成与恢复渲染出逐字相同的文本」，
 * 前缀缓存与引用（msg#id）都不丢。完整全文始终留在 messages 表里，
 * 回灌只发信封，绝不整段重新注入。
 */
internal fun replayHistoryItems(
    entities: List<MessageEntity>,
    replayReasoning: Boolean,
    outputPolicyFor: (String?) -> ToolOutputPolicy,
    envelope: ToolEnvelopeContext,
    historyBudgetChars: Int,
    inputChars: Int = 0,
    systemChars: Int = 0,
    toolSchemaChars: Int = 0
): List<HistoryItem> {
    var usedChars = 0
    // 窗口开头可能是孤儿 tool 消息（裁头/摘要边界之后 repairToolPairing 才清理）：
    // 先给一个初始分配器，保证这类结果同样受剩余预算约束。
    var ledger = newToolOutputLedger(
        usedChars, historyBudgetChars, inputChars, systemChars, toolSchemaChars,
        protocolMessages = entities.count { it.role == ROLE_TOOL }
    )
    return entities.mapIndexed { index, entity ->
        val policy = outputPolicyFor(entity.name)
        val context = if (entity.role == ROLE_TOOL) envelope.copy(ledger = ledger) else null
        val item = HistoryItem(
            wire = entity.toWireMessage(replayReasoning, policy, context),
            images = entity.toolImages()
        )
        usedChars += historyItemChars(item, replayReasoning)
        if (entity.role == ROLE_ASSISTANT && !entity.toolCallsJson.isNullOrBlank()) {
            // 本轮 tool 条数 = 紧随其后的连续 tool 消息数（与本轮交付条数同口径）
            var roundCalls = 0
            var anyRecovery = false
            while (index + 1 + roundCalls < entities.size && entities[index + 1 + roundCalls].role == ROLE_TOOL) {
                val tool = entities[index + 1 + roundCalls]
                if (outputPolicyFor(tool.name).recoveryChars > 0) anyRecovery = true
                roundCalls++
            }
            ledger = newToolOutputLedger(
                usedChars, historyBudgetChars, inputChars, systemChars, toolSchemaChars,
                protocolMessages = roundCalls,
                // 恢复通道口径必须与生成侧（ToolExecutionEngine.executeToolCalls）一致（1.24.6）。
                // 原先这里不传、默认 0 ⇒ 回灌时 recoveryLeft=0，allowRecovery 形同失效：
                // 上轮生成侧按恢复通道给了全文，下轮回灌却按主预算分配，主预算已被历史吃满时
                // 只剩「（上下文预算已用尽，未内联正文；可用 recall_history 分页读取）」，
                // 模型照着再调一次 recall_history，多轮重复取回同一段内容。
                recoveryCallsPerRound = if (anyRecovery) RECOVERY_CALLS_PER_ROUND else 0
            )
        }
        item
    }
}