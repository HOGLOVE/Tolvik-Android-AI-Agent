package com.mobileagent.ui.chat

/** 平滑输出的节奏状态：已显现的字符数 + 不足一个字的小数进位。 */
internal data class PacerState(val revealed: Int, val carry: Float = 0f)

/**
 * 「平滑输出」的节奏器（纯函数，可 JVM 单测）。
 *
 * 网络按块到达、一次来一大段；直接显示会一跳一跳。节奏器把「已收到的全文」和「屏幕上显现的部分」
 * 解耦：显现长度按帧推进，速度平稳，积压多了自动提速，保证落后不超过约 [CATCH_UP_SECONDS] 秒；
 * 流结束后余量按很短的时间常数 [FINISH_DRAIN_SECONDS] 指数放完（整体约半秒内），
 * 绝不把已收到的内容压住不给看。
 */
internal object StreamPacer {
    /** 平稳速度（字/秒）：没有积压时的显现速度。 */
    const val BASE_CPS = 48f

    /** 流式期间的最高速度（字/秒）。 */
    const val MAX_STREAMING_CPS = 600f

    /** 积压按这个时长追平：积压越多速度越快。 */
    const val CATCH_UP_SECONDS = 1.2f

    /**
     * 流结束后放完余量的时间常数（秒）：速度 = 积压 / 该常数，积压按指数衰减，
     * 余量再大也约半秒内放完；积压很小时退回平稳速度，保证最后几个字也走完。
     */
    const val FINISH_DRAIN_SECONDS = 0.08f

    /** 单帧时间上限（毫秒）：切后台或卡顿回来后不会一帧跳很多字。 */
    const val MAX_FRAME_MS = 100L

    /** 重新进入组合时，已经超过这个长度的内容直接全显（不回放，避免滚回来时又从头打一遍）。 */
    const val FRESH_START_MAX_CHARS = 80

    /** 末尾渐显覆盖的字符数。 */
    const val FADE_CHARS = 14

    fun initial(fullLength: Int, streaming: Boolean): PacerState =
        PacerState(if (streaming && fullLength < FRESH_START_MAX_CHARS) 0 else fullLength)

    /** 推进一帧：[dtMs] 为距上一帧的毫秒数，[target] 为已收到的全文长度。 */
    fun step(state: PacerState, target: Int, dtMs: Long, streaming: Boolean): PacerState {
        if (target <= 0) return PacerState(0)
        // 目标缩短（内容被替换）或已追平：直接贴齐目标
        if (state.revealed >= target) return PacerState(target)
        val backlog = target - state.revealed
        val cps = if (streaming) {
            minOf(maxOf(BASE_CPS, backlog / CATCH_UP_SECONDS), MAX_STREAMING_CPS)
        } else {
            maxOf(BASE_CPS, backlog / FINISH_DRAIN_SECONDS)
        }
        val advance = state.carry + cps * dtMs.coerceIn(0L, MAX_FRAME_MS) / 1000f
        val whole = advance.toInt()
        val revealed = minOf(target, state.revealed + whole)
        return if (revealed >= target) PacerState(target) else PacerState(revealed, advance - whole)
    }

    /** 取前 [count] 个字符；不会把一个代理对（emoji 等）从中间切开。 */
    fun cut(text: String, count: Int): String {
        val n = count.coerceIn(0, text.length)
        return if (n in 1 until text.length && text[n - 1].isHighSurrogate()) {
            text.substring(0, n - 1)
        } else {
            text.substring(0, n)
        }
    }
}
