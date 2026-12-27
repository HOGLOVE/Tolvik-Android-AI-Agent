package com.mobileagent.agent

/**
 * 前缀缓存观测（1.21.30 L0）：只诊断、不干预。
 *
 * 供应商的 prompt 缓存按「前缀完整匹配」命中：只要历史从头部被裁掉一条，
 * 整段前缀即作废，本轮 `cachedTokens` 归零。所以「连续多轮大 prompt 却 0 命中」
 * 是前缀被破坏的强信号。
 *
 * 本类只做统计与上报，不参与压缩 / 裁剪决策——观测项一旦能改策略，就会和
 * 策略项互相耦合，出问题时分不清是观测误报还是策略错。
 */
internal const val PREFIX_CACHE_MIN_PROMPT_TOKENS = 1024

/** 连续多少轮「大 prompt 且 0 命中」才判定前缀破裂。 */
internal const val PREFIX_CACHE_BROKEN_ROUNDS = 2

/** 触发「命中骤降」诊断时，上一轮至少应命中的 cachedTokens 下限。 */
internal const val PREFIX_CACHE_DROP_MIN_PREV_CACHED = 1024

/** 本轮 cachedTokens 相对上一轮跌破该比例时视为骤降。 */
internal const val PREFIX_CACHE_DROP_RATIO = 0.5f

/** 本轮命中率相对上一轮下降超过该幅度时视为骤降。 */
internal const val PREFIX_CACHE_DROP_RATE_DELTA = 0.35f

internal class PrefixCacheWatcher(
    private val minPromptTokens: Int = PREFIX_CACHE_MIN_PROMPT_TOKENS,
    private val brokenRounds: Int = PREFIX_CACHE_BROKEN_ROUNDS
) {
    /** 最近一轮的缓存命中率（0f..1f）；prompt 为 0 时为 null。 */
    var lastCacheHitRate: Float? = null
        private set

    /** 最近一轮的 prompt 长度，便于日志里对上号。 */
    var lastPromptTokens: Int = 0
        private set

    /** 最近一轮的 cachedTokens，用于命中骤降对比。 */
    var lastCachedTokens: Int = 0
        private set

    /** 最近一轮是否出现「未归零但命中大幅骤降」。 */
    var lastSharpDrop: Boolean = false
        private set

    /** 当前连续「大 prompt 且 0 命中」的轮数。 */
    var zeroHitStreak: Int = 0
        private set

    /** 最近一次哈希比对中发生变化的段名（tools / system / history / config），仅用于诊断日志。 */
    var lastChangedSegments: List<String> = emptyList()
        private set

    private var lastToolsHash: Long? = null
    private var lastStaticSystemHash: Long? = null
    private var lastHistoryPrefixHash: Long? = null
    private var lastConfigHash: Long? = null

    /** 已上报过本次连续段，避免同一段 0 命中每轮都刷日志。 */
    private var reported = false

    /**
     * 记录本轮三段请求前缀的轻量 FNV-1a 哈希（不存储或打印正文）。
     * 与上一轮比较，把发生变化的段名写入 [lastChangedSegments]。
     */
    fun observeHashes(
        toolsHash: Long,
        staticSystemHash: Long,
        historyPrefixHash: Long,
        configHash: Long? = null
    ) {
        val changed = mutableListOf<String>()
        lastToolsHash?.let { if (it != toolsHash) changed += "tools" }
        lastStaticSystemHash?.let { if (it != staticSystemHash) changed += "system" }
        lastHistoryPrefixHash?.let { if (it != historyPrefixHash) changed += "history" }
        if (configHash != null) {
            lastConfigHash?.let { if (it != configHash) changed += "config" }
            lastConfigHash = configHash
        }
        lastToolsHash = toolsHash
        lastStaticSystemHash = staticSystemHash
        lastHistoryPrefixHash = historyPrefixHash
        lastChangedSegments = changed
    }

    /**
     * 记录一轮用量。返回 true 表示「本轮首次跨过破裂阈值」，调用方据此上报一次。
     *
     * prompt 不超过 [minPromptTokens] 时不参与判断：小 prompt 往往没达到供应商建缓存的
     * 最小长度，0 命中是正常现象，统计进来只会制造假信号。
     */
    fun observe(promptTokens: Int, cachedTokens: Int, cacheCreationTokens: Int = 0): Boolean {
        val prevPrompt = lastPromptTokens
        val prevCached = lastCachedTokens
        val prevRate = lastCacheHitRate
        lastPromptTokens = promptTokens
        lastCachedTokens = cachedTokens
        val currentRate = if (promptTokens > 0) {
            cachedTokens.toFloat() / promptTokens.toFloat()
        } else {
            null
        }
        lastCacheHitRate = currentRate
        lastSharpDrop = promptTokens > minPromptTokens &&
            cacheCreationTokens <= 0 &&
            prevPrompt > minPromptTokens &&
            prevCached >= PREFIX_CACHE_DROP_MIN_PREV_CACHED &&
            (
                cachedTokens < prevCached * PREFIX_CACHE_DROP_RATIO ||
                    (cachedTokens < prevCached && prevRate != null && currentRate != null && (prevRate - currentRate) > PREFIX_CACHE_DROP_RATE_DELTA)
            )
        // Anthropic 首轮写入建缓存（cacheCreationTokens > 0）属于正常冷启动，不算前缀破裂。
        val zeroHit = promptTokens > minPromptTokens && cachedTokens <= 0 && cacheCreationTokens <= 0
        if (!zeroHit) {
            zeroHitStreak = 0
            reported = false
            return false
        }
        zeroHitStreak += 1
        if (zeroHitStreak >= brokenRounds && !reported) {
            reported = true
            return true
        }
        return false
    }

    companion object {
        /** 进程内最近一次前缀缓存破裂诊断摘要（仅含 token 数与变化段名，不含正文）。 */
        @Volatile
        var lastBreakDiagnostic: String? = null

        internal const val MAX_BREAK_DIAGNOSTIC_SESSIONS = 64

        /** 按会话隔离的最近一次前缀缓存破裂诊断摘要（有界 LRU，避免长期运行无界增长）。 */
        private val breakDiagnosticsBySession =
            object : LinkedHashMap<Long, String>(MAX_BREAK_DIAGNOSTIC_SESSIONS + 1, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>?): Boolean =
                    size > MAX_BREAK_DIAGNOSTIC_SESSIONS
            }

        fun recordBreakDiagnostic(sessionId: Long?, summary: String) {
            lastBreakDiagnostic = summary
            if (sessionId != null) {
                synchronized(breakDiagnosticsBySession) {
                    breakDiagnosticsBySession[sessionId] = summary
                }
            }
        }

        fun breakDiagnosticFor(sessionId: Long): String? =
            synchronized(breakDiagnosticsBySession) { breakDiagnosticsBySession[sessionId] }

        internal fun breakDiagnosticCountForTest(): Int =
            synchronized(breakDiagnosticsBySession) { breakDiagnosticsBySession.size }

        private const val FNV_OFFSET_BASIS = -0x340d631b7bdddcdbL
        private const val FNV_PRIME = 0x100000001b3L

        /** 轻量 64 位 FNV-1a 哈希，供前缀变化诊断使用。 */
        fun fnv1a64(text: String): Long {
            var hash = FNV_OFFSET_BASIS
            for (ch in text) {
                hash = hash xor ch.code.toLong()
                hash *= FNV_PRIME
            }
            return hash
        }
    }
}
