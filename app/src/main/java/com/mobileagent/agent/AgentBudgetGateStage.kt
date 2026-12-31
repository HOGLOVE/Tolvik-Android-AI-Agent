package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.STATUS_OK
import com.mobileagent.util.AppLog

/**
 * 本轮预算闸门的产出：
 * [decision] 是闸门的全部结论；[stopNoticeId] 非 null 表示本轮不发起请求，
 * 值为停止提示落库后的消息 id（调用方据此更新 lastAssistantMessageId 并 break）。
 */
internal data class BudgetGateOutcome(
    val decision: RoundBudgetGate.Decision,
    val stopNoticeId: Long?
)

/**
 * 本轮预算闸门协作者（从 [AgentRunner] 抽出）。
 */
internal class AgentBudgetGateStage(
    private val messageDao: MessageDao,
    private val clock: () -> Long
) {
    suspend fun enter(
        roundBudgetGate: RoundBudgetGate,
        settings: AppSettings,
        sessionId: Long,
        wireHistory: List<HistoryItem>,
        systemPromptChars: Int,
        toolSchemaCharsForBudget: Int,
        budgetPlan: ContextBudgetManager.ContextBudgetPlan,
        runOutputTokens: Int,
        wrapUpStage: WrapUpStage,
        runUsedTokens: Int,
        runLimits: RunLimits?
    ): BudgetGateOutcome {
        val budgetDecision = roundBudgetGate.enter(
            settings = settings,
            sessionId = sessionId,
            inputEstimate = estimateRoundInputTokens(
                wireHistory,
                systemPromptChars,
                toolSchemaCharsForBudget
            ),
            modelOutputCeiling = budgetPlan.candidates
                .mapNotNull { it.resolved.capabilities.maxOutputTokens?.takeIf { v -> v > 0 } }
                .minOrNull(),
            consumedOutputTokens = runOutputTokens,
            wrapUpInjected = wrapUpStage.outputWrapUpInjected
        )
        // 80% 提示先落库：它与子任务停止不是互斥关系，与抽出前的落库顺序一致。
        budgetDecision.warningNotice?.let { notice ->
            messageDao.insert(
                MessageEntity(
                    sessionId = sessionId,
                    role = ROLE_ASSISTANT,
                    content = notice,
                    toolCallsJson = null,
                    toolCallId = null,
                    name = null,
                    model = settings.model,
                    status = STATUS_OK,
                    createdAt = clock()
                )
            )
        }
        val budgetStopNotice = budgetDecision.stopNotice
        if (budgetStopNotice != null) {
            val noticeId = messageDao.insert(
                MessageEntity(
                    sessionId = sessionId,
                    role = ROLE_ASSISTANT,
                    content = budgetStopNotice,
                    toolCallsJson = null,
                    toolCallId = null,
                    name = null,
                    model = settings.model,
                    status = STATUS_OK,
                    createdAt = clock()
                )
            )
            AppLog.info("agent", "子任务预算耗尽，本次不发起请求（run 累计 $runUsedTokens tokens）")
            if (budgetDecision.stopIsSubTaskBudget) {
                runLimits?.onBudgetStop?.invoke(budgetStopNotice)
            }
            return BudgetGateOutcome(budgetDecision, noticeId)
        }
        return BudgetGateOutcome(budgetDecision, null)
    }
}
