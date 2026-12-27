package com.mobileagent.agent

import com.mobileagent.model.PerfMode

/**
 * 执行节奏的策略表（纯函数，便于单测）。
 *
 * 背景：手机发热的根因是 CPU 瞬时占用过高——单轮多个 tool_calls 并行拉起同等数量的
 * IO 线程，多核被顶满。把同样的活儿摊到更长时间，峰值降下来，温度随之下降。
 * 注意：网络请求本身的等待时间 app 无法压缩，也压不下基带/射频功耗。
 */
object PerfPolicy {

    /** 历史行为：单轮工具并行上限。 */
    const val MAX_PARALLEL_TOOLS = 4

    /** 该档位下单轮工具并行上限；[PerfMode.FAST] 返回 [MAX_PARALLEL_TOOLS]。 */
    fun toolConcurrencyFor(mode: PerfMode): Int = when (mode) {
        PerfMode.FAST -> MAX_PARALLEL_TOOLS
        PerfMode.GENTLE -> 2
        PerfMode.SLOW -> 1
    }

    /**
     * 该档位是否允许并行执行工具。
     *
     * 只有 [PerfMode.FAST] 走并行分支；GENTLE/SLOW 一律落到串行分支，
     * 复用 AgentRunner 现成的串行逻辑，不新写并发语义（parallelGate 是固定
     * `Semaphore(4)`，按档位动态收缩会让在途 permit 计数脱钩）。
     *
     * 注意这与 [toolConcurrencyFor] 的名义上限是两回事：GENTLE 的名义上限是 2，
     * 但实现上并不真起 2 个并发，而是退化为串行 + 工具间停顿。
     */
    fun canParallelTools(mode: PerfMode): Boolean = mode == PerfMode.FAST

    /**
     * 子代理并发上限的收窄值：与用户自设的 `subAgentConcurrency` 取 min。
     * [PerfMode.FAST] 返回 null，表示「不收窄、按用户设置」。
     */
    fun subAgentLimitFor(mode: PerfMode): Int? = when (mode) {
        PerfMode.FAST -> null
        PerfMode.GENTLE -> 2
        PerfMode.SLOW -> 1
    }

    /** 把用户自设上限与档位上限合起来：FAST 档原样返回 [userLimit]。 */
    fun effectiveSubAgentLimit(mode: PerfMode, userLimit: Int): Int {
        val cap = subAgentLimitFor(mode) ?: return userLimit
        // 用户上限 0 = 不限：档位上限仍然生效（否则慢速档形同虚设）
        return if (userLimit <= 0) cap else minOf(userLimit, cap)
    }

    /** 串行分支里，第 [index] 个工具开始前的停顿毫秒数；首个工具不停。 */
    fun toolGapMsFor(mode: PerfMode, index: Int): Long {
        if (index <= 0) return 0L
        return when (mode) {
            PerfMode.FAST -> 0L
            PerfMode.GENTLE -> GENTLE_GAP_MS
            PerfMode.SLOW -> SLOW_GAP_MS
        }
    }

    private const val GENTLE_GAP_MS = 400L
    private const val SLOW_GAP_MS = 1500L

    /**
     * 流式 Delta 的推送间隔（毫秒）：GENTLE/SLOW 档下做时间节流，减少主线程持续重组。
     * [PerfMode.FAST] 返回 0，表示不节流（与历史行为一致）。
     */
    fun deltaThrottleMsFor(mode: PerfMode): Long = when (mode) {
        PerfMode.FAST -> 0L
        PerfMode.GENTLE -> 100L
        PerfMode.SLOW -> 250L
    }
}
