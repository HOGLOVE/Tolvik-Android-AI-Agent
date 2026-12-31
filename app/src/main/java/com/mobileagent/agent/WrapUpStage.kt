package com.mobileagent.agent

import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonPrimitive

/**
 * 本次 run 的收尾与止损阶段（1.23.50 从 [AgentRunner.run] 抽出）。
 *
 * `run()` 里原本散在循环三处的「该收尾了 / 该停了」判定合成这一个对象：
 *
 * 1. 请求前的三处软收尾注入（token 预算 / 时间预算 / 输出预算），见 [softWrapUps]；
 * 2. 工具调用前的轮次、工具调用、输出预算到顶判定，见 [budgetStop]；
 * 3. 工具执行后的防空转强停与提醒判定，见 [loopGuard]。
 *
 * 三段的共同点是「只决定要不要往历史里插一条系统话术、要不要退出循环」，
 * 插哪条、怎么落库、写什么日志仍由调用方决定——与 [RoundBudgetGate] 的
 * `Decision` 分工一致：本类不碰 DAO、不发消息、不产生 `AgentEvent`。
 *
 * 状态全部在实例内（三个已注入标记 + 宽限轮标记 + 提醒标记），
 * 因此 `run()` 不再需要五个 `var`；跨 run 不复用，每次 run 新建一个。
 *
 * @param wrapUpAfterMs 墙钟软预算，见 [AgentRunner.run] 同名参数。
 * @param wrapUpSignal token 软预算信号，见 [AgentRunner.run] 同名参数。
 * @param runLimits 子任务执行预算；null = 不限（主会话与独立 spawn 的旧行为）。
 * @param clock 时钟注入，保持纯 JVM 可测。
 * @param runStartedAt 本次 run 的起始时刻，时间预算按它与当前时刻的差值判定。
 * @param stallNudgeRounds 连续多少轮无新进展后注入一次提醒（[AgentRunner] 的
 *   `STALL_NUDGE_ROUNDS`；因那个常量在 private companion 内，由调用方传入）。
 */
internal class WrapUpStage(
    private val wrapUpAfterMs: Long?,
    private val wrapUpSignal: (() -> Boolean)?,
    private val runLimits: RunLimits?,
    private val clock: () -> Long,
    private val runStartedAt: Long,
    private val stallNudgeRounds: Int
) {

    /**
     * 输出预算软收尾是否已注入。声明为可读属性是因为 [RoundBudgetGate.enter] 的
     * `wrapUpInjected` 参数要用它决定「耗尽后还给不给一次收尾额度」。
     */
    var outputWrapUpInjected = false
        private set

    /** 时间预算软收尾是否已注入。 */
    private var timeWrapUpInjected = false

    /** token 预算软收尾是否已注入。 */
    private var tokenWrapUpInjected = false

    /**
     * 是否已经给过「收尾机会」——轮次/工具预算到顶与防空转强停共用同一枚标记：
     * 置位后下一轮若仍在调工具，就走硬停分支。两条路径共用在抽出前就是如此。
     *
     * 对外只读：[AgentRunner] 的 checkpoint 到期判定要读它（强停前先存一次进度）。
     */
    val forceStopArmed: Boolean get() = armedByBudget || armedLoopKey != null

    /** 轮次/工具预算到顶触发的强停锁：下一轮调用任意工具都硬停。 */
    private var armedByBudget = false

    /** 防空转循环触发的强停锁（记录循环参数指纹）：宽限轮若已换工具/换参数则解除。 */
    private var armedLoopKey: String? = null

    /** 已使用过一次宽限轮的循环指纹集合：防止模型 A→B→A→B 振荡无限绕过 HardStop。 */
    private val graceUsedLoopKeys = mutableSetOf<String>()

    /** 防空转提醒是否已下发；同一 run 只提醒一次，避免反复打断模型。 */
    private var nudgedOnce = false

    /** 本轮已注入的内存引导消息：供轮中热压缩重建 wireHistory 后重新附回，避免去重标记已置位但提示丢失。 */
    private val emittedNotices = mutableListOf<HistoryItem>()

    fun emittedNotices(): List<HistoryItem> = emittedNotices.toList()

    /**
     * 每轮请求前的三处软收尾注入。
     *
     * 顺序与抽出前一致：token 预算 → 时间预算 → 输出预算。三种标记各自只置位一次，
     * 否则时间/token 预算会反复判真，每轮都往历史里塞一条，模型被同一句话术反复打断。
     *
     * @param runOutputTokens 本次 run 已累计的输出 token（决定输出预算是否到顶）。
     * @return 要追加进历史的条目，可能为空；调用方负责按序 add。
     */
    fun softWrapUps(round: Int, runOutputTokens: Int): List<HistoryItem> {
        val notices = ArrayList<HistoryItem>(3)
        if (!tokenWrapUpInjected && round > 1 && wrapUpSignal?.invoke() == true) {
            tokenWrapUpInjected = true
            notices += userNotice(WrapUpTexts.BUDGET_SIGNAL)
        }
        if (!timeWrapUpInjected && shouldWrapUp(wrapUpAfterMs, round, clock() - runStartedAt)) {
            timeWrapUpInjected = true
            notices += userNotice(WrapUpTexts.ASK_FOR_CONCLUSION)
        }
        // 子任务输出预算软收尾（1.23.34）：completion 消耗到顶后注入一次收尾指令，
        // 让模型用已有内容出结论；仍要继续调工具时由 [budgetStop] 硬停分支兜底。
        if (runLimits != null && runLimits.outputTokenBudget > 0 &&
            !outputWrapUpInjected && runOutputTokens >= runLimits.outputTokenBudget
        ) {
            outputWrapUpInjected = true
            notices += userNotice(WrapUpTexts.BUDGET_SIGNAL)
        }
        return notices
    }

    /**
     * 工具调用前的预算到顶判定。
     *
     * 三条上限走同一条「先给收尾机会、再落提示退出」的路径：
     * 轮次到顶（1.21.x）、子任务工具调用预算（1.23.34）、输出预算硬停（1.23.34）。
     *
     * @param toolCallCounter 本次 run 已执行的工具调用次数。
     * @param pendingToolCalls 本轮将要执行的调用数（本轮突破上限时提前拦截）。
     * @param runOutputTokens 本次 run 已累计的输出 token。
     * @param hasTaskState 是否启用了任务状态层——没有它时轮次到顶不给宽限轮（无处可恢复）。
     */
    fun budgetStop(
        round: Int,
        maxToolRounds: Int,
        toolCallCounter: Int,
        pendingToolCalls: Int,
        runOutputTokens: Int,
        hasTaskState: Boolean
    ): BudgetStop {
        // 子任务工具调用预算（1.23.34）：本轮将执行的调用数会突破上限时提前拦截。
        val toolCallBudgetReached = runLimits != null && runLimits.maxToolCalls > 0 &&
            toolCallCounter + pendingToolCalls > runLimits.maxToolCalls
        // 输出预算已软收尾过仍要继续调工具 → 硬停，保住已生成内容。
        val outputBudgetStop = runLimits != null && runLimits.outputTokenBudget > 0 &&
            outputWrapUpInjected && runOutputTokens >= runLimits.outputTokenBudget
        if (!isRoundLimitReached(round, maxToolRounds) && !toolCallBudgetReached && !outputBudgetStop) {
            return BudgetStop.None
        }
        // 轮次到顶不再只是硬文本：先给模型一次收尾机会（注入收尾指令后 continue），
        // 下一轮若无工具调用则正常出结论；若仍要调工具才写「已保存进度」并退出。
        // 工具调用预算同样给一次收尾机会（子代理无任务状态层也适用）；
        // 输出预算已经注入过收尾指令，不再重复。
        if (!forceStopArmed && !outputBudgetStop && (hasTaskState || toolCallBudgetReached)) {
            armedByBudget = true
            return BudgetStop.AwaitConclusion(userNotice(WrapUpTexts.ASK_FOR_CONCLUSION))
        }
        return BudgetStop.Exhausted(
            when {
                outputBudgetStop -> BudgetStop.Reason.OUTPUT
                toolCallBudgetReached -> BudgetStop.Reason.TOOL_CALL
                else -> BudgetStop.Reason.ROUND
            }
        )
    }

    /**
     * 工具执行后的防空转判定。
     *
     * 两种信号：同一工具同参连发（[LoopDetector.Signal.FORCE_STOP]）给一次宽限轮后硬停；
     * 连续多轮无进展（[LoopDetector.Signal.NUDGE] 或停滞轮次达阈值）只提醒一次。
     *
     * @param pendingToolCalls 本轮已执行的工具调用数；宽限轮后仍在调工具才硬停。
     * @param stall 连续无进展轮数。
     * @param signal 本轮 [LoopDetector] 结论；null = 无信号（检测器历史为空时如此）。
     */
    fun loopGuard(
        pendingToolCalls: Int,
        stall: Int,
        signal: LoopDetector.Signal?,
        roundCallKeys: Set<String> = emptySet(),
        triggerKey: String? = null
    ): LoopGuard {
        val stalled = stall >= stallNudgeRounds
        if (armedByBudget && pendingToolCalls > 0) {
            return LoopGuard.HardStop
        }
        val currentArmedLoop = armedLoopKey
        if (currentArmedLoop != null && pendingToolCalls > 0) {
            val brokeLoop = roundCallKeys.isNotEmpty() &&
                currentArmedLoop != ARMED_ANY_LOOP_KEY &&
                currentArmedLoop !in roundCallKeys
            if (brokeLoop) {
                // 模型在宽限轮里已换工具或改参数跳出原循环：解除强停锁放行。
                armedLoopKey = null
            } else {
                // 宽限轮已过，模型仍在重复原循环（或调用方未提供本轮调用指纹）：强制收束（RC5）。
                return LoopGuard.HardStop
            }
        }
        if (signal == LoopDetector.Signal.FORCE_STOP) {
            val key = triggerKey?.takeIf { it.isNotBlank() } ?: ARMED_ANY_LOOP_KEY
            // 同一循环指纹在单次 run 内最多只给一次宽限轮；若跳出后又回到同一死循环，直接硬停。
            if (!graceUsedLoopKeys.add(key)) {
                return LoopGuard.HardStop
            }
            // 宽限轮：注入强停指令，给模型一次自己收束或切换策略的机会
            armedLoopKey = key
            return LoopGuard.GraceRound(userNotice(WrapUpTexts.FORCE_STOP))
        }
        if (!nudgedOnce && (signal == LoopDetector.Signal.NUDGE || stalled)) {
            nudgedOnce = true
            return LoopGuard.Nudge(userNotice(WrapUpTexts.NO_PROGRESS_NUDGE))
        }
        return LoopGuard.None
    }

    private fun userNotice(text: String): HistoryItem =
        HistoryItem(WireMessage(role = ROLE_USER, content = JsonPrimitive(text))).also {
            emittedNotices += it
        }

    /** [budgetStop] 的三种结论；调用方只读。 */
    sealed interface BudgetStop {
        /** 三条上限都没到，本轮照常发起工具调用。 */
        data object None : BudgetStop

        /** 已注入收尾指令，调用方应 `continue` 让模型用已有信息出结论。 */
        data class AwaitConclusion(val notice: HistoryItem) : BudgetStop

        /** 该落提示并退出循环；[reason] 决定用哪条用户可见文案。 */
        data class Exhausted(val reason: Reason) : BudgetStop

        /** 到顶来源，与 [AgentTexts] 里三条文案一一对应。 */
        enum class Reason { ROUND, TOOL_CALL, OUTPUT }
    }

    /** [loopGuard] 的四种结论；调用方只读。 */
    sealed interface LoopGuard {
        /** 无信号，继续下一轮。 */
        data object None : LoopGuard

        /** 宽限轮：追加强停指令，让模型自己收束。 */
        data class GraceRound(val notice: HistoryItem) : LoopGuard

        /** 防空转提醒：追加一次提醒，本 run 不再重复。 */
        data class Nudge(val notice: HistoryItem) : LoopGuard

        /** 宽限轮已过仍在调工具：调用方落 checkpoint、插提示并退出循环。 */
        data object HardStop : LoopGuard
    }

    private companion object {
        const val ARMED_ANY_LOOP_KEY = "*"
    }
}
