package com.mobileagent.agent

/**
 * 智能体团队的执行编排要点（纯函数集中在这里，便于单测）。
 *
 * 团队与「主会话连续 spawn_agent」的关键差别在**预算口径**与**并发闸门**：
 * - 预算按 token 计（默认 0 = 不限，可在设置页配；到 80% 注入一次收尾指令，不硬断）；
 * - 并发走独立闸门（容量上限 4），不与主会话的 spawn_agent 抢 permit，
 *   否则「4 人团队 + 主会话再派一个」会互锁到软预算耗尽。
 */
object TeamPolicy {

    /** 团队成员数硬上限：再多就不是团队协作，而是把上下文拆碎。 */
    const val MAX_MEMBERS = 6

    /** 团队独立并发上限（在用户配置的 subAgentConcurrency 之上再取 min）。 */
    const val MAX_TEAM_CONCURRENCY = 4

    /** 团队软预算默认值（tokens）；0 = 不限（默认）。 */
    const val DEFAULT_BUDGET_TOKENS = 0

    /** 到预算的这个比例时注入收尾指令。 */
    const val WRAP_UP_RATIO = 0.8

    /**
     * 团队并发容量（纯函数）：0 = 不限时按 [MAX_TEAM_CONCURRENCY] 封顶，
     * 否则取 `min(用户上限, 4)`。下限恒为 1，避免 0 permit 把协程永久挂住。
     */
    fun concurrency(userConfigured: Int): Int {
        val configured = if (userConfigured <= 0) MAX_TEAM_CONCURRENCY else userConfigured
        return configured.coerceIn(1, MAX_TEAM_CONCURRENCY)
    }

    /** 成员数收敛到 [MAX_MEMBERS]；0 或负数按 1 处理（一个成员也是团队）。 */
    fun clampMembers(count: Int): Int = count.coerceIn(1, MAX_MEMBERS)

    /**
     * 把「用户设置值」与「模型传入值」合成一个请求预算（纯函数）。
     *
     * 设置 0（不限）是**硬上限**：不限就是真不限，忽略调用方传入的 budget_tokens，
     * 一律返回 0（[effectiveBudget] 会转成 null），与设置页「不限」文案对齐；
     * 绝不能因为模型传了有限值就把用户选的「不限」悄悄变成有限预算。
     * 设置有限时：模型没传 → 用设置；模型传了 → 取两者较小值。取小而不是取大，
     * 是为了让设置真正成为上限——否则模型一句 `budget_tokens: 5000000`
     * 就能把用户设的 30k 顶掉。
     *
     * 有限结果统一抬到 [MIN_BUDGET_TOKENS]：模型常传 1000 这种「随便给个数」，
     * 不抬的话 80% 阈值在第一个成员第一轮就被触发，团队等于直接收尾。
     * 0 / 不限不被抬升，保持「真不限」语义。
     */
    fun resolveBudget(configured: Int, requested: Int): Int {
        if (configured <= 0) return 0 // 硬上限：不限就是真不限，忽略调用方传入的预算
        val base = if (requested <= 0) configured else minOf(requested, configured)
        return base.coerceAtLeast(MIN_BUDGET_TOKENS)
    }

    /**
     * 有效团队预算（tokens）：0 = 不限（返回 null）。
     *
     * 1.23.39 起**不再**按「模型窗口 × 60%」封顶。原因：这是**累计记账上限**，不是单次
     * 请求大小——4 个成员各跑 5 轮、累计 200k 完全正常，单次请求仍只有 2 万左右。
     * 旧口径把用户授权的 120k 悄悄砍成 76.8k（128k 窗口），4 个成员的固定开销就吃掉全部
     * 预算，结果所有成员连一轮都跑不起来，还都显示「完成」。
     *
     * 单次请求不超窗口由 AgentRunner 的输入估算 + `roundOutputCap` 保证，与本参数无关。
     */
    @Suppress("UNUSED_PARAMETER")
    fun effectiveBudget(requested: Int, modelWindowTokens: Int?): Int? {
        if (requested <= 0) return null
        return requested.coerceAtLeast(MIN_BUDGET_TOKENS)
    }

    /**
     * 团队可能跨角色、主模型与备用模型执行；只用其中最小的已知窗口封顶累计软预算。
     * 未知值不参与比较，全部未知时返回 null，沿用「不按模型名猜窗口」的既有策略。
     */
    fun strictestKnownWindowTokens(windows: Iterable<Int>): Int? =
        windows.filter { it > 0 }.minOrNull()

    /** 未提供 /models 能力元数据时返回 0（未知），不再按模型名称猜窗口大小。 */
    fun modelWindowTokens(model: String): Int = 0 // 保留兼容入口；调用方应优先使用 ModelCapabilitiesCache。

    /**
     * 是否该注入收尾指令（纯函数）。
     *
     * 两个条件：已达 80% 阈值，且**本团队尚未注入过**。
     * 后者是必须的：每轮无条件注入会在历史里堆多条「立即收尾」user 消息，
     * 既污染上下文也让模型反复被催，与既有的 WRAP_UP_AFTER_MS 只在到点时注入一次同套路。
     */
    fun shouldWrapUp(usedTokens: Int, budgetTokens: Int?, alreadyInjected: Boolean): Boolean {
        if (alreadyInjected) return false
        if (budgetTokens == null || budgetTokens <= 0) return false
        return usedTokens >= (budgetTokens * WRAP_UP_RATIO).toInt()
    }

    /** 预算下限：小于它的请求会被抬到这里（否则团队在第一个成员第一轮就被判超预算）。 */
    const val MIN_BUDGET_TOKENS = 8_000
}

/** 单个成员在团队里的产出（供摘要拼装）。 */
data class TeamMemberResult(
    val role: String,
    val conclusion: String?,
    val steps: Int,
    val failed: Boolean = false,
    /** 预算不足未执行，区别于真失败 [failed]；两者互斥。 */
    val budgetSkipped: Boolean = false,
    /**
     * 失败原因（仅 [failed] 时有效）。
     *
     * 原来失败成员在摘要里只落一个「失败」二字，主代理既不知道是超时、还是角色不存在、
     * 还是模型报错，只能盲目重派一次。原因截到 [FAIL_REASON_CHARS] 字，避免一行吃掉半屏。
     */
    val reason: String = "",
    /** 成员落库后的子代理会话 id（非持久模式为 null）；主会话可用 spawn_agent(resume) 追问细节。 */
    val subAgentSessionId: Long? = null
)

/** 团队摘要的拼装（纯函数，便于单测）。 */
object TeamDigest {

    /** 主会话里每成员一句话的字符上限（按句号截断，不额外调模型）。 */
    const val MEMBER_LINE_CHARS = 120

    /** 失败原因的字符上限；比 [MEMBER_LINE_CHARS] 短，失败行不该比结论行还长。 */
    const val FAIL_REASON_CHARS = 40

    /** 返回给主会话时单个成员结论正文的最大字符数（超长按代理对安全截断，保留完整依据）。 */
    const val PARENT_MEMBER_MAX_CHARS = 3_000

    /**
     * 拼给主会话的摘要：结论 + 每成员一行 `角色 · 一句话 · 步数`。
     *
     * 全文留在团队卡片里可展开，主会话只给这个摘要——否则 6 个成员的全文会把
     * 主会话上下文直接吃掉大半。成员的「一句话」**不额外调模型**：取结论首段按
     * 句末标点截断，既省钱又不会引入新的失败点。
     */
    fun build(summary: String?, members: List<TeamMemberResult>): String {
        if (members.isEmpty()) return summary?.takeIf { it.isNotBlank() } ?: "(团队没有成员)"
        return buildString {
            if (!summary.isNullOrBlank()) {
                append(summary.trim()).append("\n\n")
            }
            members.forEach { member ->
                append("- ").append(member.role)
                append(" · ").append(oneLine(member))
                append(" · 步数 ").append(member.steps)
                append('\n')
            }
        }.trimEnd()
    }

    /**
     * 结论 → 一句话：取首段，按首个句末标点截断，再压到 [MEMBER_LINE_CHARS]。
     * 失败成员给「失败：原因」而不是空串或光秃秃一个「失败」——前者会让主代理以为成员什么都没做，
     * 后者让它不知道该怎么补救。0 步且无结论时标出「0 步」，提示这成员根本没跑起来。
     */
    fun oneLine(member: TeamMemberResult): String {
        val line = if (member.failed) {
            val reason = member.reason.trim().ifEmpty { member.conclusion?.trim().orEmpty() }
            if (reason.isEmpty()) "失败" else "失败：" + clip(reason, FAIL_REASON_CHARS)
        } else if (member.budgetSkipped) {
            // 预算不足未执行不是真失败：不写「失败」二字，避免主代理照着失败摘要盲目重派。
            val reason = member.reason.trim()
            if (reason.isEmpty()) "预算不足·未执行" else "预算不足·未执行：" + clip(reason, FAIL_REASON_CHARS)
        } else {
            val text = member.conclusion?.trim().orEmpty()
            if (text.isEmpty()) {
                if (member.steps == 0) "无结论（0 步）" else "无结论"
            } else {
                val firstParagraph = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                val cut = firstParagraph.indexOfFirst { it in SENTENCE_ENDS }
                if (cut > 0) firstParagraph.take(cut) else firstParagraph
            }
        }
        return clip(line, MEMBER_LINE_CHARS)
    }

    /**
     * 拼给主会话的团队完整报告：保留各成员的完整结论、执行步骤与续跑会话 id，
     * 避免旧版 [build] 强压成 120 字单句摘要导致主会话不得不重复查证。
     *
     * 单成员超长时按 [maxCharsPerMember] 做代理对安全截断；保留 [build]/[oneLine] 供紧凑展示与既有契约使用。
     */
    fun buildForParent(
        summary: String?,
        members: List<TeamMemberResult>,
        maxCharsPerMember: Int = PARENT_MEMBER_MAX_CHARS
    ): String {
        if (members.isEmpty()) return summary?.takeIf { it.isNotBlank() } ?: "(团队没有成员)"
        val memberCap = maxCharsPerMember.coerceAtLeast(16)
        return buildString {
            if (!summary.isNullOrBlank()) {
                append(summary.trim()).append("\n\n")
            }
            members.forEachIndexed { index, member ->
                if (index > 0) append("\n\n")
                append("### [").append(index + 1).append("] ").append(member.role)
                when {
                    member.failed -> append("（失败）")
                    member.budgetSkipped -> append("（预算不足·未执行）")
                }
                append(" · 步数 ").append(member.steps)
                member.subAgentSessionId?.let { sid ->
                    append(" · 会话 id：").append(sid)
                }
                append('\n')
                when {
                    member.failed -> {
                        val reason = member.reason.trim().ifEmpty { member.conclusion?.trim().orEmpty() }
                        if (reason.isEmpty()) {
                            append("失败")
                        } else {
                            append("失败：").append(clipSurrogateSafe(reason, memberCap))
                        }
                    }
                    member.budgetSkipped -> {
                        val reason = member.reason.trim()
                        val partial = member.conclusion?.trim().orEmpty()
                        if (reason.isEmpty()) {
                            append("预算不足·未执行")
                        } else {
                            append("预算不足·未执行：").append(clipSurrogateSafe(reason, memberCap))
                        }
                        if (partial.isNotEmpty() && partial != reason) {
                            append('\n').append(clipSurrogateSafe(partial, memberCap))
                        }
                    }
                    else -> {
                        val text = member.conclusion?.trim().orEmpty()
                        if (text.isEmpty()) {
                            append(if (member.steps == 0) "无结论（0 步）" else "无结论")
                        } else if (text.length <= memberCap) {
                            append(text)
                        } else {
                            append(clipSurrogateSafe(text, memberCap))
                            if (member.subAgentSessionId != null) {
                                append("\n（内容过长已截断；如需追问完整细节可用 spawn_agent 的 resume=")
                                    .append(member.subAgentSessionId)
                                    .append("）")
                            } else {
                                append("\n（内容过长已截断）")
                            }
                        }
                    }
                }
            }
        }.trimEnd()
    }

    private fun clip(text: String, max: Int): String =
        if (text.length <= max) text else clipSurrogateSafe(text, max)

    private fun clipSurrogateSafe(text: String, max: Int): String {
        if (text.length <= max) return text
        if (max <= 1) return "…"
        var cut = max - 1
        if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) {
            cut -= 1
        }
        return text.substring(0, cut) + "…"
    }

    /** 中英文句末标点：都收，模型两种都会用。 */
    private const val SENTENCE_ENDS = "。！？.!?\n"
}
