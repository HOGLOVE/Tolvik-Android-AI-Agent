package com.mobileagent.agent

import com.mobileagent.data.stats.BudgetLimits
import com.mobileagent.data.stats.BudgetPolicy
import com.mobileagent.data.stats.BudgetVerdict
import com.mobileagent.data.stats.StatsSummary
import com.mobileagent.data.stats.TokenStats
import com.mobileagent.model.AppSettings
import com.mobileagent.net.RequestTracer
import com.mobileagent.util.AppLog

/**
 * 一轮请求前的预算闸门（1.23.50 从 [AgentRunner.run] 抽出）。
 *
 * `run()` 里原本连成一片的三段判定在这里合成一次调用：
 * 每日/会话/费用上限（1.21.52）→ 子任务硬停信号（1.23.34）→ 团队原子预留（1.23.34）。
 * 三段的共同点是「都可能让本轮不发请求」，抽出前各自 `break`、各自落库；
 * 抽出后统一由 [Decision.stopNotice] 表达结论——插哪条消息、怎么收尾仍由调用方决定。
 *
 * 职责边界：只做判定与预留，不碰 DAO、不发消息、不产生 `AgentEvent`。
 * 用量读取以函数注入（读失败按 0 处理的兜底口径留在调用方），
 * 用户可见文案由同包的纯函数给出。这条分工与 [BudgetLedger] 一致。
 */
internal class RoundBudgetGate(
    /** 已经提示过 80% 的会话：进程内去重，跨 run 生效（定义见 [AgentRunner]）。 */
    private val warnedSessions: MutableSet<Long>,
    /** 本轮预留/结算的账本；与 [AgentRunner.run] 内的循环同生命周期。 */
    private val ledger: BudgetLedger,
    /** 子任务预算硬停信号：每轮问一次，返回 null 表示继续。null 回调 = 不做预算停止。 */
    private val stopSignal: (() -> String?)?,
    /** 今日用量明细；费用闸门需要输入/输出分项，只取 totalTokens 不够。 */
    private val todayUsage: suspend () -> StatsSummary,
    /** 本会话已用 token。 */
    private val sessionUsage: suspend (Long) -> Long
) {

    /**
     * 一次闸门的全部结论，调用方只读。
     *
     * [stopNotice] 非 null = 本轮不发起请求，内容是要落进会话的用户可见提示；
     * [stopIsSubTaskBudget] 区分停止来源——只有子任务预算停止才回传 `onBudgetStop`，
     * 每日/会话/费用上限属于用户侧限制，不该把成员标成「预算停止」；
     * [warningNotice] 非 null = 本轮还要额外插一条 80% 提示（同会话去重已在本类完成）；
     * [outputCap] 是本轮输出的硬上限（null = 省略 `max_tokens`，走服务端默认）；
     * [traceRequestId] 是本轮全部尝试（重试/换模型/降级重发）共享的快照链 ID。
     */
    data class Decision(
        val stopNotice: String?,
        val stopIsSubTaskBudget: Boolean,
        val outputCap: Int?,
        val traceRequestId: String,
        val warningNotice: String?
    )

    /**
     * 本轮开始前问一次。三段顺序与原 `run()` 内完全一致，任何一段判停都立即返回。
     *
     * @param inputEstimate 本轮输入估算（回灌历史 + 系统段 + 工具 Schema），与预检同一口径。
     * @param modelOutputCeiling 候选模型里最小的 maxOutputTokens；null = 模型未声明上限。
     * @param consumedOutputTokens 本次 run 已累计的输出 token（决定成员剩余额度）。
     * @param wrapUpInjected 本轮之前是否已经注入过输出预算软收尾（决定耗尽后还给不给一次收尾额度）。
     */
    suspend fun enter(
        settings: AppSettings,
        sessionId: Long,
        inputEstimate: Int,
        modelOutputCeiling: Int?,
        consumedOutputTokens: Int,
        wrapUpInjected: Boolean
    ): Decision {
        // ---- Token 预算闸门（1.21.52）----
        // 判定本身是纯函数（BudgetPolicy），这里只负责取数与落文案。
        var warningNotice: String? = null
        val budgetLimits = BudgetLimits(
            settings.dailyTokenLimit,
            settings.sessionTokenLimit,
            settings.dailyCostLimitUsd
        )
        if (!budgetLimits.isUnlimited) {
            val today = todayUsage()
            val usedToday = today.totalTokens
            val usedSession = sessionUsage(sessionId)
            // 单价未配置时 estimateCost 返回 null → 费用按 0 计，费用上限自动不生效。
            // 宁可「配了单价才拦」，也不要用猜测的单价把一个正常任务掐掉。
            val usedCost = TokenStats.estimateCost(
                today.promptTokens,
                today.completionTokens,
                settings.inputPricePerM,
                settings.outputPricePerM
            ) ?: 0.0
            val verdict = BudgetPolicy.evaluate(usedToday, usedSession, budgetLimits, usedCost)
            if (verdict != BudgetVerdict.OK) {
                AppLog.info(
                    "agent",
                    "预算已用尽，本次不发起请求（$verdict；今日 $usedToday / 本会话 $usedSession / " +
                        "今日费用 $${String.format(java.util.Locale.US, "%.4f", usedCost)}）"
                )
                return Decision(
                    stopNotice = budgetExceededNotice(verdict, usedToday, usedSession, budgetLimits, usedCost),
                    stopIsSubTaskBudget = false,
                    outputCap = null,
                    traceRequestId = "",
                    warningNotice = null
                )
            }
            // 80% 提示：同一会话只插一次。顺序不能反——先判 shouldWarn 再 add，
            // 否则未达阈值的那一轮就把会话标记成「已提示」，之后再也不会提示。
            if ((BudgetPolicy.shouldWarn(usedToday, budgetLimits) ||
                    BudgetPolicy.shouldWarnCost(usedCost, budgetLimits)) &&
                warnedSessions.add(sessionId)
            ) {
                warningNotice = budgetWarningNotice(
                    usedToday,
                    budgetLimits.dailyTokens,
                    usedCost,
                    budgetLimits.dailyCostUsd
                )
                AppLog.info("agent", "今日 token 用量已达提示阈值，已插入一次性提示（今日 $usedToday）")
            }
        }

        // ---- 子任务预算硬闸门（1.23.34，3.5）----
        // 与每日/会话预算同一条中止路径：本轮不发起请求；已生成的结果都在历史里，不会因耗尽而丢失。
        var stopNotice = stopSignal?.invoke()
        // 通用请求快照链 ID（1.23.32）：本轮 agent 循环内的全部尝试（重试/换模型/降级重发）共享。
        // 提前到预留之前生成：预算拒绝也要落一条可关联的诊断记录（任务书 5）。
        val traceRequestId = RequestTracer.newRequestId()
        // 子任务层面判停（硬停信号或预留拒绝）才回传 onBudgetStop；上层限制不算成员失败。
        var stopIsSubTaskBudget = stopNotice != null

        // ---- 原子预算预留 + 输出额度收敛（1.23.34 最终预算闭环修复，任务书 3/4）----
        // 规则本体在 BudgetLedger（1.23.43 抽取）：检查与占用在同一把锁内完成，并发成员
        // 不能同时通过「剩余额度检查」而超支；批准额度可能小于申请，输出上限按实际批准
        // 收敛（任务书 3.2/4.1）。这里只负责喂估算与把停止分支前转给调用方。
        if (stopNotice == null) {
            ledger.reserve(
                inputEstimate = inputEstimate,
                modelOutputCeiling = modelOutputCeiling,
                consumedOutputTokens = consumedOutputTokens,
                wrapUpInjected = wrapUpInjected,
                traceRequestId = traceRequestId
            )
            stopNotice = ledger.stopNotice
            if (stopNotice != null) {
                stopIsSubTaskBudget = true
            }
        }
        return Decision(
            stopNotice = stopNotice,
            stopIsSubTaskBudget = stopIsSubTaskBudget,
            outputCap = ledger.outputCap,
            traceRequestId = traceRequestId,
            warningNotice = warningNotice
        )
    }
}
