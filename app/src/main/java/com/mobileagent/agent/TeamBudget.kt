package com.mobileagent.agent

/**
 * 多 Agent 团队任务预算（1.23.34，任务书 3.5）。
 *
 * 在既有 [TeamPolicy] 团队总软预算之上补齐子任务维度：
 * - 团队总预算：沿用 [TeamPolicy.resolveBudget] / [TeamPolicy.effectiveBudget]（设置值与
 *   模型请求值取小、按最严格已知模型窗口 60% 封顶）；
 * - 子任务 token 预算：按任务需求权重分配，**总和 ≤ 团队总预算**；
 * - 子任务最大轮数：沿用 subAgentMaxRounds / maxToolRounds 的既有解析；
 * - 子任务工具调用预算 / 输出预算：run_team 可选参数，0 = 不限（旧行为不变）。
 *
 * 记账不变式（[TeamBudgetLedger]）：
 * 1. 消耗只增不减：account 单调累加，没有 reset/清零入口——重试、换模型、失败重派
 *    都不能把已烧的 token 从账上抹掉（任务书 3.5-4 / 兼容项 9）；
 * 2. 成员结束（成功/失败/取消）时把**未用**份额回收进公共池，仍在跑的成员按比例
 *    共享——只调整未使用的预算，已消耗部分不参与再分配（任务书 3.5-3）；
 * 3. 耗尽处理分级：80% 软收尾（注入一次收尾指令，保住已生成结果）→ 100% 硬停
 *    （不再发起请求，落一条可识别的提示消息）——不是随机截断（任务书 3.5-5/8）。
 */

/** 单个子任务的预算维度；0 = 该维度不限（与旧版本行为一致）。 */
data class SubtaskBudget(
    val memberIndex: Int,
    /** 团队总预算中的份额（tokens）；团队不限时为 0。 */
    val tokenBudget: Int,
    /** 最大工具轮次；0 = 不限。 */
    val maxRounds: Int,
    /** 工具调用次数预算；0 = 不限。 */
    val maxToolCalls: Int,
    /** 输出（completion）token 预算；0 = 不限。 */
    val outputTokenBudget: Int
)

/** 一次团队任务的预算分配计划。 */
data class TeamBudgetPlan(
    /** 团队总预算（tokens）；null = 不限。 */
    val totalTokens: Int?,
    val subtasks: List<SubtaskBudget>
) {
    /** 分配不变式：子任务份额总和不得突破团队总预算。 */
    val allocatedTokens: Int get() = subtasks.sumOf { it.tokenBudget }

    init {
        val total = totalTokens
        if (total != null) {
            require(allocatedTokens <= total) {
                "子任务预算总和 $allocatedTokens 突破团队总预算 $total"
            }
        }
    }
}

/** 子任务份额地板：任务再短也要够跑一轮像样的工具链；团队总额很小时按均分封顶。 */
internal const val SUBTASK_FLOOR_TOKENS = 2_000

/** 需求权重上限：超长任务文本不应把预算全部吸走。 */
internal const val SUBTASK_WEIGHT_CAP = 4_000

/**
 * 分配团队预算（纯函数，便于单测）。
 *
 * 需求感知：权重取任务文本长度（钳在 [1, SUBTASK_WEIGHT_CAP]）——任务描述越长通常
 * 意味着越多的步骤与工具调用。先给每个成员保底 [SUBTASK_FLOOR_TOKENS]（总额不足时
 * 按均分），剩余额度按权重比例分配；整数除法的余量留在团队公共池，不超分。
 * 不按角色硬编码：任何成员走同一条公式。
 *
 * @param totalTokens 团队总预算；null = 不限（子任务 token 份额全部为 0）
 * @param taskWeights 各成员任务的需求权重（如任务文本长度）
 * @param maxRounds 已解析的子任务轮次上限（subAgentMaxRounds ?: maxToolRounds）
 * @param requestedToolCallBudget run_team 显式传入的工具调用预算；0 = 不限
 * @param requestedOutputBudget run_team 显式传入的输出预算；0 = 自动（总预算的 1/4，不限时 0）
 * @param priorities 各成员任务优先级（0 = 默认；越大权重越高）。与需求权重相乘，
 *   不按角色/模型名特判（合并计划书 4.4「预算分配考虑任务优先级和实际需求」）。
 */
internal fun planTeamBudget(
    totalTokens: Int?,
    taskWeights: List<Int>,
    maxRounds: Int,
    requestedToolCallBudget: Int = 0,
    requestedOutputBudget: Int = 0,
    priorities: List<Int> = emptyList(),
    /**
     * 每个成员的固定开销地板（系统提示 + 工具 schema + 任务文本 + 最小输出）。
     * null = 沿用 [SUBTASK_FLOOR_TOKENS] 的旧均分口径（兼容既有调用与测试）。
     */
    memberFloors: List<Int>? = null
): TeamBudgetPlan {
    val n = taskWeights.size
    val weights = taskWeights.mapIndexed { i, weight ->
        val base = weight.coerceIn(1, SUBTASK_WEIGHT_CAP).toLong()
        val priority = (priorities.getOrElse(i) { 0 }).coerceAtLeast(0)
        (base * (1L + priority)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    val floors = if (memberFloors != null && memberFloors.size == n) {
        memberFloors.map { it.coerceAtLeast(1) }
    } else {
        List(n) { SUBTASK_FLOOR_TOKENS }
    }
    val floorSum = floors.sumOf { it.toLong() }
    val allocations = when {
        totalTokens == null || totalTokens <= 0 || n == 0 -> IntArray(n)
        // 预算连地板都不够：均分兜底（正常情况下派发前预检已拒绝，不会走到这里）。
        floorSum >= totalTokens -> IntArray(n) { totalTokens / n }
        else -> {
            val remaining = (totalTokens - floorSum).toInt()
            val weightSum = weights.sumOf { it.toLong() }.coerceAtLeast(1L)
            IntArray(n) { i -> floors[i] + (remaining.toLong() * weights[i].toLong() / weightSum).toInt() }
        }
    }
    return TeamBudgetPlan(
        totalTokens = totalTokens?.takeIf { it > 0 },
        subtasks = weights.indices.map { i ->
            val tokenShare = allocations[i]
            SubtaskBudget(
                memberIndex = i,
                tokenBudget = tokenShare,
                maxRounds = maxRounds.coerceAtLeast(0),
                maxToolCalls = requestedToolCallBudget.coerceAtLeast(0),
                outputTokenBudget = when {
                    requestedOutputBudget > 0 -> requestedOutputBudget
                    tokenShare > 0 -> maxOf(1_024, tokenShare / 4)
                    else -> 0
                }
            )
        }
    )
}

/** 派发前预检拒绝的固定前缀：RunTeamTool 据此把摘要转成工具错误，而不是「成功但什么都没做」。 */
internal const val TEAM_PREFLIGHT_REJECT_PREFIX = "团队未派发："

/**
 * 团队派发前的预算预检结果（1.23.39）。
 *
 * 旧实现把「预算够不够」留到每个成员内部逐轮判断：4 个成员同时发现批不出输出空间，
 * 各插一条提示、各自正常结束 → 卡片全是绿色「完成」，主代理还照着摘要去重派。
 * 预检把这一步提前到派发前：不够就一个成员都不启动，给主代理一条可执行的拒绝原因。
 */
data class TeamBudgetPreflight(
    /** false = 本次不得派发任何成员。 */
    val accepted: Boolean,
    val memberCount: Int,
    val perMemberFloors: List<Int>,
    /** 所有成员各跑一轮所需的固定开销合计。 */
    val requiredTokens: Long,
    /** 团队预算；null = 不限。 */
    val budgetTokens: Int?,
    /** 当前预算最多能支撑多少个成员（按给定顺序累加，预算不足时为 0..memberCount-1）。 */
    val affordableMembers: Int
)

/**
 * 派发前预检：团队预算是否够所有成员各跑**一轮**（纯函数）。
 *
 * 只覆盖固定开销，不含后续工具轮次——预检通过不代表任务一定能做完，
 * 但预检失败时一定连第一轮都发不出去。预算不限（null）恒通过。
 */
internal fun preflightTeamBudget(
    budgetTokens: Int?,
    perMemberFloors: List<Int>
): TeamBudgetPreflight {
    val n = perMemberFloors.size
    val floors = perMemberFloors.map { it.coerceAtLeast(1) }
    val required = floors.sumOf { it.toLong() }
    if (budgetTokens == null || n == 0) {
        return TeamBudgetPreflight(
            accepted = true,
            memberCount = n,
            perMemberFloors = floors,
            requiredTokens = required,
            budgetTokens = budgetTokens,
            affordableMembers = n
        )
    }
    val affordable = floors.fold(0L to 0) { acc, floor ->
        val next = acc.first + floor
        if (next <= budgetTokens) next to (acc.second + 1) else acc
    }.second
    return TeamBudgetPreflight(
        accepted = budgetTokens >= required,
        memberCount = n,
        perMemberFloors = floors,
        requiredTokens = required,
        budgetTokens = budgetTokens,
        affordableMembers = affordable
    )
}


/**
 * 一次原子预留的结果（1.23.34 最终预算闭环修复，任务书 3.2）。
 *
 * 调用方必须知道本轮**实际批准**了多少额度：申请 5000 而账本只批准 2000 时，
 * 请求的输出上限必须按 2000 收敛，不能仍按 5000 发送。
 * - [id] = 0 表示预留失败（[denialReason] 给出可观测的拒绝原因），不得发起请求；
 * - [grantedTokens] 是账本在锁内实际占用的额度（≤ 申请额）；
 * - [fullyGranted] 标记申请是否被完整满足，部分批准时调用方需压缩本轮计划。
 */
data class BudgetReservation(
    val id: Long,
    val requestedTokens: Int,
    val grantedTokens: Int,
    val denialReason: String? = null
) {
    val granted: Boolean get() = id != 0L
    val fullyGranted: Boolean get() = granted && grantedTokens >= requestedTokens

    companion object {
        /** 拒绝结果：不占用任何额度，id 恒为 0。 */
        fun denied(requestedTokens: Int, reason: String): BudgetReservation =
            BudgetReservation(id = 0L, requestedTokens = requestedTokens, grantedTokens = 0, denialReason = reason)
    }
}

/**
 * 原子预算预留门（1.23.34 合并修复，合并计划书 4.4）。
 *
 * 并发成员「检查剩余 → 发请求」两步分离时，两个请求可能同时通过检查而超支。
 * 预留把检查与占用合进同一把锁：[tryAcquire] 返回 [BudgetReservation]，
 * id = 0 = 预算不足（含已被其他成员预留的部分），本次请求不得发起；
 * id > 0 = 预留成功，请求结束后必须 [settle]（按实际/估算消耗记账）或
 * [release]（取消/失败，只退预留不记账）。
 * 两个结算入口都幂等：同一 id 重复调用不重复记账/回收。
 */
interface BudgetGate {
    fun tryAcquire(estimatedTokens: Int): BudgetReservation
    fun settle(reservationId: Long, promptTokens: Int, completionTokens: Int, estimated: Boolean = false)
    fun release(reservationId: Long)
    /** 当前团队在途预留总量（观测用，任务书 5）；不参与结算。 */
    fun reservedInFlight(): Int
}

// ---- 预留/输出额度的显式默认规则（任务书 3.1 / 4.1 / 4.3）----
/** 预留安全余量：吸收任务锚点/收尾指令注入、tokenizer 漂移等请求构建后的增量。 */
internal const val RESERVATION_SAFETY_MARGIN_TOKENS = 1_024
/** 一轮请求的最小合理输出额度：批准额度扣除输入估算后低于它 → 不发请求，释放预留并硬停。 */
internal const val MIN_ROUND_OUTPUT_TOKENS = 64
/** 输出预算软收尾后最后一轮收尾请求的输出额度：保住「给模型一次出结论机会」的既有机制。 */
internal const val WRAP_UP_OUTPUT_ALLOWANCE_TOKENS = 512

/**
 * 团队预算账本：一次 run_team 一个实例，成员并发记账，全部操作加锁。
 *
 * 与旧 teamTokens  map 的差别：除了团队累计，还按成员隔离记账、支持未用份额回收、
 * 提供子任务/团队两级的软收尾与硬耗尽判定。团队结束即丢弃实例——下一次 run_team
 * 是新任务新预算；**同一团队内**没有任何清零路径。
 */
internal class TeamBudgetLedger(val plan: TeamBudgetPlan) {
    private val lock = Any()
    private val n = plan.subtasks.size
    private val used = IntArray(n)
    private val outputUsed = IntArray(n)
    private val finished = BooleanArray(n)
    private var reclaimedPool = 0
    private var totalUsed = 0
    // ---- 原子预留（合并计划书 4.4）：已预留未结算的额度同样占用预算 ----
    private val reserved = IntArray(n)
    private var totalReserved = 0
    private val reservations = HashMap<Long, Pair<Int, Int>>()
    private var nextReservationId = 1L
    private var estimatedSettlements = 0

    /** 单调记账：prompt + completion 都计入团队消耗；负数/零忽略。重试同样累加。 */
    fun account(memberIndex: Int, promptTokens: Int, completionTokens: Int) = synchronized(lock) {
        accountLocked(memberIndex, promptTokens, completionTokens)
    }

    private fun accountLocked(memberIndex: Int, promptTokens: Int, completionTokens: Int) {
        if (memberIndex !in 0 until n) return
        val promptSafe = promptTokens.coerceAtLeast(0).toLong()
        val outSafe = completionTokens.coerceAtLeast(0).toLong()
        val tokens = (promptSafe + outSafe).coerceAtMost(Int.MAX_VALUE.toLong())
        if (tokens <= 0L) return
        used[memberIndex] = (used[memberIndex].toLong() + tokens).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        outputUsed[memberIndex] = (outputUsed[memberIndex].toLong() + outSafe).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        totalUsed = (totalUsed.toLong() + tokens).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * 原子预留：同一把锁内完成「成员/团队剩余额度检查（含在途预留）+ 占用 + 建唯一预留记录」。
     * 预留量 = min(估算消耗, 成员剩余, 团队剩余)；任一剩余 ≤ 0 → 拒绝（id=0，带原因）。
     * 返回 [BudgetReservation]：调用方据此知道实际批准额度（任务书 3.2），
     * 部分批准时不得仍按申请额发送请求。
     * 团队不限预算时不做预留（恒拒绝，reason=team_budget_unlimited，调用方按 [reservationRequired] 区分）。
     */
    fun reserve(memberIndex: Int, estimatedTokens: Int): BudgetReservation = synchronized(lock) {
        val estimate = estimatedTokens.coerceAtLeast(1)
        val total = plan.totalTokens ?: return BudgetReservation.denied(estimate, "team_budget_unlimited")
        if (memberIndex !in 0 until n) return BudgetReservation.denied(estimate, "invalid_member")
        if (finished[memberIndex]) return BudgetReservation.denied(estimate, "member_finished")
        val memberRoom = memberAllocation(memberIndex) - used[memberIndex] - reserved[memberIndex]
        val teamRoom = total - totalUsed - totalReserved
        if (memberRoom <= 0) return BudgetReservation.denied(estimate, "member_budget_exhausted")
        if (teamRoom <= 0) return BudgetReservation.denied(estimate, "team_budget_exhausted")
        val grant = minOf(estimate, memberRoom, teamRoom)
        reserved[memberIndex] += grant
        totalReserved += grant
        val id = nextReservationId++
        reservations[id] = memberIndex to grant
        BudgetReservation(id = id, requestedTokens = estimate, grantedTokens = grant)
    }

    /**
     * 幂等结算：释放预留并按实际（或保守估算）消耗记账。同一 id 重复调用忽略；
     * usage 缺失时调用方传估算值并置 [estimated]，账本记录估算结算次数供观测。
     */
    fun settle(reservationId: Long, promptTokens: Int, completionTokens: Int, estimated: Boolean = false) = synchronized(lock) {
        val (member, amount) = reservations.remove(reservationId) ?: return
        reserved[member] -= amount
        totalReserved -= amount
        if (estimated) estimatedSettlements++
        accountLocked(member, promptTokens, completionTokens)
    }

    /** 取消/失败释放：只退预留，不记账；幂等（重复调用/已结算的 id 忽略）。 */
    fun release(reservationId: Long) = synchronized(lock) {
        val (member, amount) = reservations.remove(reservationId) ?: return
        reserved[member] -= amount
        totalReserved -= amount
    }

    /** 团队是否有有限预算（需要走预留门）。 */
    val reservationRequired: Boolean get() = plan.totalTokens != null

    /** 成员当前在途预留（观测用）。 */
    fun memberReserved(memberIndex: Int): Int = synchronized(lock) { reserved.getOrElse(memberIndex) { 0 } }

    /** 团队当前在途预留总量（观测用）。 */
    fun teamReserved(): Int = synchronized(lock) { totalReserved }

    /**
     * 成员结束（成功/失败均调用）：把未用份额回收进公共池，供仍在跑的成员共享。
     * 幂等：重复调用不重复回收；已消耗部分永不回到池里。
     * 该成员仍在途的预留一并释放（请求已不可能再结算）。
     */
    fun finish(memberIndex: Int) = synchronized(lock) {
        if (memberIndex !in 0 until n || finished[memberIndex]) return
        finished[memberIndex] = true
        val base = plan.subtasks[memberIndex].tokenBudget
        reclaimedPool = (reclaimedPool + (base - used[memberIndex])).coerceAtLeast(0)
        val pending = reservations.entries.filter { it.value.first == memberIndex }
        pending.forEach { (id, pair) ->
            reserved[memberIndex] -= pair.second
            totalReserved -= pair.second
            reservations.remove(id)
        }
    }

    /** 成员当前有效份额 = 基础分配 + 公共池在活跃成员间的均摊（只调整未使用部分）。 */
    fun memberAllocation(memberIndex: Int): Int = synchronized(lock) {
        if (memberIndex !in 0 until n) return 0
        val base = plan.subtasks[memberIndex].tokenBudget
        if (plan.totalTokens == null) return 0
        val active = finished.count { !it }.coerceAtLeast(1)
        base + reclaimedPool / active
    }

    fun memberUsed(memberIndex: Int): Int = synchronized(lock) { used.getOrElse(memberIndex) { 0 } }

    fun memberOutputUsed(memberIndex: Int): Int = synchronized(lock) { outputUsed.getOrElse(memberIndex) { 0 } }

    fun memberRemaining(memberIndex: Int): Int = synchronized(lock) {
        if (plan.totalTokens == null) return Int.MAX_VALUE
        (memberAllocation(memberIndex) - used.getOrElse(memberIndex) { 0 }).coerceAtLeast(0)
    }

    fun teamUsed(): Int = synchronized(lock) { totalUsed }

    fun teamRemaining(): Int? = synchronized(lock) {
        plan.totalTokens?.let { (it - totalUsed).coerceAtLeast(0) }
    }

    /** 子任务或团队任一达到 80% → 该成员收到一次收尾信号（软降级，保住已有结果）。 */
    fun shouldWrapUpMember(memberIndex: Int): Boolean = synchronized(lock) {
        val total = plan.totalTokens
        if (total != null && TeamPolicy.shouldWrapUp(totalUsed, total, alreadyInjected = false)) return true
        val allocation = memberAllocation(memberIndex)
        allocation > 0 && TeamPolicy.shouldWrapUp(used.getOrElse(memberIndex) { 0 }, allocation, alreadyInjected = false)
    }

    /** 子任务份额耗尽（硬停判定）：已用 + 在途预留一起算，防止并发请求同时通过检查。 */
    fun memberExhausted(memberIndex: Int): Boolean = synchronized(lock) {
        val allocation = memberAllocation(memberIndex)
        allocation > 0 && used.getOrElse(memberIndex) { 0 } + reserved.getOrElse(memberIndex) { 0 } >= allocation
    }

    /** 团队总预算耗尽（硬停判定）：已用 + 在途预留一起算。 */
    fun teamExhausted(): Boolean = synchronized(lock) {
        val total = plan.totalTokens ?: return false
        totalUsed + totalReserved >= total
    }

    /** 观测（3.6）：一行统计，只含数值，不含任务文本/凭据。 */
    fun statsLine(): String = synchronized(lock) {
        buildString {
            append("team_used=").append(totalUsed)
            append(" team_total=").append(plan.totalTokens ?: "unlimited")
            append(" team_reserved=").append(totalReserved)
            append(" reclaimed_pool=").append(reclaimedPool)
            if (estimatedSettlements > 0) append(" estimated_settlements=").append(estimatedSettlements)
            for (i in 0 until n) {
                append(" member[").append(i).append("]=").append(used[i]).append('/').append(memberAllocation(i))
                if (reserved[i] > 0) append("(reserved=").append(reserved[i]).append(")")
                if (finished[i]) append("(done)")
            }
        }
    }
}

/**
 * 子任务执行限制（SubAgentRunner → AgentRunner 的传递载体）。
 *
 * [stopSignal] 每轮开始前问一次：返回 null = 继续；返回非空字符串 = 预算耗尽，
 * Runner 把该字符串作为用户可见提示落库并结束本次 run（不再发起请求）。
 * 用回调而不是静态数值：成员有效份额会随公共池回收变化，必须按轮取最新值。
 */
data class RunLimits(
    val stopSignal: (() -> String?)? = null,
    /** 工具调用次数预算；0 = 不限。 */
    val maxToolCalls: Int = 0,
    /** 输出 token 预算；0 = 不限。 */
    val outputTokenBudget: Int = 0,
    /**
     * 原子预算预留门（1.23.34 合并修复）：团队场景由 SubAgentRunner 注入。
     * 每轮请求前 tryAcquire；返回 id=0 = 预算不足（含在途预留），不发起请求；
     * 批准额度（grantedTokens）约束本轮输出上限。
     * null = 不做预留（主会话与独立 spawn 的旧行为不变）。
     */
    val budgetGate: BudgetGate? = null,
    /**
     * 预算硬停回调（1.23.39）：AgentRunner 决定「本轮不发起请求」时把原因回传。
     * 团队据此把成员标成「预算停止」而不是绿色「完成」——否则用户看到 4 个完成、
     * 实际一个都没干，主代理还会照着摘要重派。null = 不需要区分（单人 spawn / 主会话）。
     */
    val onBudgetStop: ((String) -> Unit)? = null
)
