package com.mobileagent.agent

import com.mobileagent.net.RequestTracer

/**
 * 一轮请求的预算账本：原子预留、输出额度收敛、结算/释放。
 *
 * 从 [AgentRunner.run] 抽出（1.23.43）。抽出的动机是**可测性**：这段规则最密——
 * 「申请多少、批多少、批不够怎么办、失败算不算消耗」四条口径都影响扣费，
 * 原本只能通过 `run()` 的集成测试间接覆盖。
 *
 * 职责边界：只做额度算术与预算门调用，不碰 DAO、不发消息、不产生 AgentEvent。
 * 需要落进会话的停止说明以 [stopNotice] 返回，由调用方决定插入哪条消息；
 * 观测字段（[requestedTokens] 等）由调用方转抄进 `RequestProgress`。
 *
 * 生命周期与一次 `run()` 相同：每轮调用 [reserve]，请求结束（成功/失败/取消）
 * 调用 [settle] 或 [settleAfterFailure]。同一预留只会结算一次。
 */
internal class BudgetLedger(
    private val texts: AgentTexts,
    /** 团队预留门；null = 主会话/独立 spawn，不做跨成员预留。 */
    private val gate: BudgetGate?,
    /** 子任务输出预算；0 = 不限。 */
    private val memberOutputBudget: Int
) {

    /** 当前在途预留 id；0 = 没有预留可结算。 */
    var reservationId: Long = 0L
        private set

    /**
     * 本轮输出硬上限（作为 `max_tokens` 发给服务端）。
     * null = 省略该参数，走服务端默认（不限预算的旧行为）。
     */
    var outputCap: Int? = null
        private set

    /** 观测字段：申请 / 批准 / 团队在途额度，转抄进请求快照。 */
    var requestedTokens: Int? = null
        private set
    var grantedTokens: Int? = null
        private set
    var inFlightTokens: Int? = null
        private set

    /**
     * 非 null = 本轮不发起请求，内容为要插入会话的停止说明。
     * 由调用方负责落库与回传 `onBudgetStop`。
     */
    var stopNotice: String? = null
        private set

    /**
     * 本轮预留。必须在构造请求之前调用；返回后读 [outputCap] / [stopNotice]。
     *
     * @param inputEstimate 本轮输入估算（历史 + 系统段 + Schema + 图片 + 计划输出余量），
     *   与预检同一口径。
     * @param modelOutputCeiling 候选模型里最小的 maxOutputTokens；null = 模型未声明上限。
     * @param consumedOutputTokens 本子任务已累计的输出 token，用于算成员剩余。
     * @param wrapUpInjected 本轮之前是否已经注入过输出预算软收尾（决定耗尽后还给不给一次收尾额度）。
     */
    fun reserve(
        inputEstimate: Int,
        modelOutputCeiling: Int?,
        consumedOutputTokens: Int,
        wrapUpInjected: Boolean,
        traceRequestId: String
    ) {
        // 每轮重置：上一轮的预留必然已结算或释放，观测值不应跨轮残留。
        reservationId = 0L
        outputCap = null
        requestedTokens = null
        grantedTokens = null
        inFlightTokens = null
        stopNotice = null

        // 成员剩余输出预算；软收尾后保留一次收尾请求的显式额度（既有收尾机制不降级）。
        val remaining = memberOutputBudget.takeIf { it > 0 }?.let { it - consumedOutputTokens }
        val outputLimit: Int? = when {
            remaining == null -> null
            remaining > 0 -> remaining
            !wrapUpInjected -> WRAP_UP_OUTPUT_ALLOWANCE_TOKENS
            else -> 0
        }
        if (outputLimit != null && outputLimit <= 0) {
            stopNotice = texts.outputBudgetExhausted(memberOutputBudget)
            return
        }
        if (gate == null && outputLimit == null) return

        // 未知限制不当无限：无成员输出预算/无模型上限时按显式默认 8192 计划（任务书 4.1）。
        val plannedOutput = minOf(
            outputLimit ?: RequestBudget.DEFAULT_OUTPUT_RESERVE,
            modelOutputCeiling ?: RequestBudget.DEFAULT_OUTPUT_RESERVE
        )
        if (gate == null) {
            // 团队不限预算但成员有输出预算：仍按成员剩余额度设请求侧硬上限。
            outputCap = outputLimit
            return
        }

        val requested = (inputEstimate.toLong() + plannedOutput.toLong() + RESERVATION_SAFETY_MARGIN_TOKENS.toLong())
            .coerceIn(0L, Int.MAX_VALUE.toLong())
            .toInt()
        val reservation = gate.tryAcquire(requested)
        requestedTokens = reservation.requestedTokens
        if (!reservation.granted) {
            RequestTracer.recordBudgetBlocked(
                traceRequestId,
                reservation.denialReason ?: "budget_denied",
                reservation.requestedTokens
            )
            stopNotice = texts.teamBudgetDenied(reservation.denialReason ?: "budget_denied")
            return
        }

        reservationId = reservation.id
        grantedTokens = reservation.grantedTokens
        inFlightTokens = gate.reservedInFlight()
        // 批准额度可能小于申请：输出上限按实际批准收敛（任务书 3.2）。
        val reservedOutputRoom = (reservation.grantedTokens - inputEstimate).coerceAtLeast(0)
        val cap = minOf(plannedOutput, reservedOutputRoom)
        if (cap < MIN_ROUND_OUTPUT_TOKENS) {
            // 批准额度不足以支撑最小合理请求：释放预留、记录原因、硬停（任务书 4.3）。
            gate.release(reservationId)
            reservationId = 0L
            RequestTracer.recordBudgetBlocked(traceRequestId, "grant_below_min_request", requested)
            stopNotice = texts.teamBudgetGrantTooSmall(reservation.grantedTokens)
            return
        }
        outputCap = cap
    }

    /**
     * 正常结算：按真实/估算消耗记账并释放预留。同一预留只结算一次。
     *
     * @param estimated Provider 未返回 usage 或含失败尝试的保守估算。
     */
    fun settle(promptTokens: Int, completionTokens: Int, estimated: Boolean, traceRequestId: String) {
        val id = reservationId
        if (id == 0L) return
        gate?.settle(id, promptTokens, completionTokens, estimated = estimated)
        RequestTracer.recordSettled(
            traceRequestId, promptTokens, completionTokens, estimated = estimated
        )
        reservationId = 0L
    }

    /**
     * 失败/取消后的结算（任务书 5.1）：区分「未发送」与「已发送但无可靠 usage」。
     * 已发送的尝试按保守估算入账，绝不当零消耗；未发送的释放全部预留。
     *
     * @param promptTokens 已确认消耗的输入（含在途估算），0 表示判定为未发送。
     */
    fun settleAfterFailure(
        promptTokens: Int,
        completionTokens: Int,
        traceRequestId: String,
        releaseReason: String
    ) {
        val id = reservationId
        if (id == 0L) return
        val hasSpend = promptTokens > 0 || completionTokens > 0
        if (hasSpend) {
            gate?.settle(id, promptTokens, completionTokens, estimated = true)
        } else {
            gate?.release(id)
        }
        RequestTracer.recordSettled(
            traceRequestId, promptTokens, completionTokens,
            estimated = hasSpend, releaseReason = releaseReason
        )
        reservationId = 0L
    }
}
