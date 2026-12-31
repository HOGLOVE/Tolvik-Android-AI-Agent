package com.mobileagent.agent

/**
 * 防空转三件套（RC5）：重复工具调用检测 + 无进展判定。
 *
 * 与轮次上限（isRoundLimitReached）的分工：轮次上限是「跑多久」的硬护栏，
 * 本类管「跑没跑出活」——同一调用连发、结果与历史完全相同这类空转模式。
 *
 * 评估结果由 AgentRunner 消费：NUDGE 注入一次提醒；FORCE_STOP 注入收尾指令，
 * 下一轮若模型仍要调工具则强停。检测是本地的、确定性的，不花模型调用。
 */
class LoopDetector {

    /** 单次评估信号强度：FORCE_STOP > NUDGE。 */
    enum class Signal { NUDGE, FORCE_STOP }

    private data class CallFp(
        val name: String,
        val argsHash: Int,
        val resultHash: Int,
        val ok: Boolean
    ) {
        val argsKey: String get() = "$name#$argsHash"
    }

    private val window = ArrayDeque<CallFp>()
    private val nudged = mutableSetOf<String>()

    /** 每次工具执行后喂一条。 */
    fun onCall(name: String, argsJson: String, resultText: String, ok: Boolean) {
        window.addLast(
            CallFp(
                name = name,
                argsHash = stableHash(argsJson),
                resultHash = stableHash(resultText),
                ok = ok
            )
        )
        while (window.size > WINDOW) window.removeFirst()
    }

    /**
     * 每轮工具执行完评估一次。
     *
     * 规则：
     * - 非只读工具同参连发 [FORCE_STOP_SAME_ARGS] 次 → FORCE_STOP（有副作用的空转必须停）；
     * - 同参连发 [NUDGE_SAME_ARGS] 次且未提示过 → NUDGE；
     * - 同参且同结果连发 [NUDGE_SAME_RESULT] 次且未提示过 → NUDGE（结果不再变化=白跑）。
     */
    fun evaluate(readOnlyNames: Set<String>): Signal? {
        val last = window.lastOrNull() ?: return null
        val sameArgs = window.filter { it.argsKey == last.argsKey }
        val sameArgsSameResult = sameArgs.filter { it.resultHash == last.resultHash }
        return when {
            // 真正卡死空转：非只读工具同参且返回结果相同达 5 次 → FORCE_STOP。
            last.name !in readOnlyNames && sameArgsSameResult.size >= FORCE_STOP_SAME_ARGS -> Signal.FORCE_STOP
            // 结果持续变化的同参轮询（如异步任务状态查询/429 恢复）：放宽硬停上限，避免误杀正常轮询。
            last.name !in readOnlyNames && sameArgs.size >= FORCE_STOP_EVOLVING_SAME_ARGS -> Signal.FORCE_STOP
            sameArgs.size >= NUDGE_SAME_ARGS && last.argsKey !in nudged -> {
                nudged += last.argsKey
                Signal.NUDGE
            }
            sameArgsSameResult.size >= NUDGE_SAME_RESULT && last.argsKey !in nudged -> {
                nudged += last.argsKey
                Signal.NUDGE
            }
            else -> null
        }
    }

    /** 最近一次工具调用的参数指纹（与 [argsKeyFor] 同口径），供宽限轮精准核对是否已跳出循环。 */
    fun lastArgsKey(): String? = window.lastOrNull()?.argsKey

    /** 给日志用的空转描述（强停日志会引用）。 */
    fun describeStall(): String {
        val last = window.lastOrNull() ?: return "最近无工具调用"
        val count = window.count { it.argsKey == last.argsKey }
        return "${last.name} 连续执行 $count 次且参数相同"
    }

    companion object {
        /** 滑动窗口大小（需不小于 [FORCE_STOP_EVOLVING_SAME_ARGS]）。 */
        const val WINDOW = 16
        /** 同参 NUDGE 阈值（结果仍在变化时放宽 1 次，避免抢占同结果分支）。 */
        const val NUDGE_SAME_ARGS = 4
        /** 同参同结果 NUDGE 阈值。 */
        const val NUDGE_SAME_RESULT = 3
        /** 非只读工具同参同结果 FORCE_STOP 阈值（真正卡死空转）。 */
        const val FORCE_STOP_SAME_ARGS = 5
        /** 非只读工具同参但结果仍在变化时的兜底 FORCE_STOP 阈值（兼容异步轮询）。 */
        const val FORCE_STOP_EVOLVING_SAME_ARGS = 10

        internal fun stableHash(text: String): Int {
            // String.hashCode 对长文本也稳定；再混一个长度，降低「内容不同哈希撞车」概率
            return text.hashCode() * 31 + text.length
        }

        /** 与内部 [CallFp.argsKey] 保持同一口径的外部参数指纹。 */
        fun argsKeyFor(name: String, argsJson: String): String = "$name#${stableHash(argsJson)}"
    }
}

/**
 * 无进展判定：进展 = 本轮产生了成功的工具调用，且本轮成功调用指纹集合与上一次不同。
 * 连续 [stallRounds] 轮无进展时由 AgentRunner 注入提醒（与 LoopDetector.NUDGE 同文案通道）。
 */
class ProgressTracker {

    private val recentTokens = LinkedHashSet<Int>()
    private var lastProgressRound: Int = 0

    /** 每轮工具执行完喂一次；toolCalls 为空轮也要喂（空轮同样计入停滞）。 */
    fun onRoundEnd(round: Int, successfulFingerprints: List<String>) {
        if (successfulFingerprints.isEmpty()) return
        val token = successfulFingerprints.sorted().hashCode()
        if (token !in recentTokens) {
            recentTokens.add(token)
            if (recentTokens.size > RECENT_WINDOW) {
                recentTokens.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
            }
            lastProgressRound = round
        }
    }

    /** 截至 [round] 已连续多少轮无新进展（0 = 本轮就有进展或刚开始）。 */
    fun stallRounds(round: Int): Int = round - lastProgressRound

    companion object {
        private const val RECENT_WINDOW = 8
    }
}
