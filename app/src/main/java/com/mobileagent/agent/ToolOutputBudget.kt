package com.mobileagent.agent

/**
 * 工具结果交付的**剩余**上下文预算（1.23.33 融合修订版，任务书 Batch 2 / Batch 5）。
 *
 * 与 1.23.33 初版的区别：初版只按「模型窗口 × 固定份额」推导单条上限，
 * 既不看当前上下文已经用掉多少，也不在多条结果之间扣减——并行工具因此各自
 * 拿到同一份未扣减的预算快照，合起来必然突破窗口。
 *
 * 这里把预算显式建模为两个维度：
 * - [remainingChars]：字符护栏（与历史裁剪 [historyBudgetChars] 同口径）；
 * - [remainingTokens]：token 估算护栏（中文/Emoji/JSON 上字符口径会误判，
 *   吸收 TRAE 版 ToolOutputPlanner 的双口径设计思想）。
 *
 * 两个维度都是「剩余」，不是「总量」；任一维度耗尽即视为预算耗尽。
 */
internal data class ToolOutputBudget(
    val remainingChars: Int,
    val remainingTokens: Int
) {
    /** 预算耗尽：不允许再按 FULL 交付完整结果。 */
    val exhausted: Boolean get() = remainingChars <= 0 || remainingTokens <= 0

    companion object {
        /** 未知预算（模型元数据缺失且无历史可计量）：不额外收紧，沿用工具自声明上限。 */
        val UNBOUNDED = ToolOutputBudget(Int.MAX_VALUE, Int.MAX_VALUE)

        /** 一页有效正文的最小字符量；低于此值分页没有意义，应降级为摘要 + 引用。 */
        const val MIN_USEFUL_PAGE_CHARS = 200
    }
}

/**
 * 一次原子预留的凭据（二次完善 Batch 5）：结算时必须原样传回，
 * 以便把「主预算扣减」与「协议池支取」分别归还到各自的池子。
 */
internal data class ToolOutputReservation(
    /** 本次获配的总字符上限（主预算 + 协议池支取）。 */
    val grantedChars: Int,
    /** 其中来自协议池的字符数。 */
    val protocolChars: Int,
    /** 其中来自协议池的 token 数。 */
    val protocolTokens: Int,
    /**
     * 本次走的是恢复通道（1.23.38）：额度不来自主预算与协议池，
     * 结算时不得向任何池归还，否则会凭空放大主预算。
     */
    val recovered: Boolean = false
)

/**
 * 统一预算分配器：一轮工具交付共享一个实例，**原子扣减**。
 *
 * 线程安全：并行工具在各自协程里完成执行后交付，reserve/settle 都加锁，
 * 不会出现「两个任务读到同一个剩余值」的竞争（任务书 Batch 5.1–5.3）。
 *
 * 交付流程固定为 reserve → 渲染 → settle：
 * - reserve 先按请求上限扣减，保证并发交付方立刻看到收紧后的剩余；
 * - settle 归还未用额度，并按**实际交付文本**校准 token 扣减。
 *
 * 字符与 token **两个维度同时约束**（二次完善 Batch 5）：协议预留池在播种时
 * 同时从字符总额与 token 总额扣出；支取协议池时两个维度一起扣，结算时一起还。
 * 不变式：
 * - 字符：剩余 + 已交付 + 协议池剩余 == 初始字符 + 初始字符池；
 * - token：剩余 + 实际消耗 + 协议池剩余 == 初始 token + 初始 token 池。
 *
 * 工具执行失败/取消/超时不会走到交付，也就不会扣预算；失败结果本身作为
 * 错误文本交付时照常扣减，且享有 [ToolInlineBudget.MIN_ERROR_INLINE_CHARS]
 * 地板（但地板同样不得突破剩余总量，任务书 Batch 2.7）。
 */
internal class ToolOutputBudgetLedger(
    remainingChars: Int,
    remainingTokens: Int,
    /**
     * 协议预留池（字符）：预算耗尽时仍必须发一条非空 tool 消息，这段最短提示
     * 开销在播种时就从总额里扣出来单独存放，交付时按需支取——不临时超支。
     */
    protocolReserveChars: Int = 0,
    /** 协议预留池（token）：与字符池同额折算，两个维度都不临时超支。 */
    protocolReserveTokens: Int = TokenBudget.estimateTokensFromCharCount(protocolReserveChars.coerceAtLeast(0)),
    /**
     * 本轮允许启用恢复通道的次数（1.23.38）。
     *
     * 恢复通道（[ToolOutputPolicy.recoveryChars] > 0 的工具）在主预算不足时按请求额度
     * 全额交付，不占主预算。以「次数」而非「字符」计量，是为了让每次恢复交付的文本
     * 与本轮/回灌两侧口径一致：若按字符记账，同一轮第二次调用会读到更短的页，
     * 下一轮从 DB 重建却按满额渲染，前缀缓存整段失效。
     *
     * 0 = 本轮不提供恢复通道（调用方未声明任何恢复工具）。
     */
    recoveryCallsPerRound: Int = 0,
    /**
     * run 级熔断计数（1.24.6）：跨轮累计的载体，生成侧传 [RunScope.toolOutputExhaustionCounter]。
     *
     * 为什么提到 run 级：ledger 每轮在 executeToolCalls 里新建，挂在 ledger 上的计数跨轮恒归零，
     * 一轮只调 1 个工具时永远攒不到 [EXHAUSTION_BREAKER_THRESHOLD]。null = 单测 / 回灌重放
     * （回灌是历史重演，不得污染真实交付的计数），退回 ledger 内自有计数。
     */
    private val sharedExhaustion: java.util.concurrent.atomic.AtomicInteger? = null
) {
    private val lock = Any()
    private var chars: Int = remainingChars.coerceAtLeast(0)
    private var tokens: Int = remainingTokens.coerceAtLeast(0)
    private var protocol: Int = protocolReserveChars.coerceAtLeast(0)
    private var protocolTokens: Int = protocolReserveTokens.coerceAtLeast(0)
    private var recoveryLeft: Int = recoveryCallsPerRound.coerceAtLeast(0)
    private var streak: Int = 0

    /** 协议池剩余（只读，供断言与诊断）。 */
    fun protocolRemaining(): Int = synchronized(lock) { protocol }

    /** 协议池 token 剩余（只读，供断言与诊断）。 */
    fun protocolTokensRemaining(): Int = synchronized(lock) { protocolTokens }

    /** 剩余恢复通道次数（只读，供断言与诊断）。 */
    fun recoveryCallsRemaining(): Int = synchronized(lock) { recoveryLeft }

    /**
     * 连续「落到最短提示」的交付次数（1.23.38 熔断观测）。
     *
     * 模型拿不到任何正文时会不停换招；连续达到阈值说明上下文已无空间，
     * 交付文案要升级为「停止调用工具、直接总结」，否则模型会一直重试到轮次上限。
     */
    fun exhaustionStreak(): Int = synchronized(lock) { sharedExhaustion?.get() ?: streak }

    /** 当前剩余快照（只读；用于渲染决策与日志）。 */
    fun snapshot(): ToolOutputBudget = synchronized(lock) { ToolOutputBudget(chars, tokens) }

    /**
     * 原子预留：返回本次实际获配凭据，并立即在字符与 token 两个维度扣减。
     *
     * @param requestedChars 策略/窗口推导出的期望上限
     * @param floorChars 最小可用额度（错误结果的错因地板）；同样被剩余量钳制
     * @param allowRecovery 该工具是否是恢复通道工具（1.23.38）；
     *        主预算给不满且本轮仍有恢复次数时，改为按 [requestedChars] 全额交付，
     *        不占主预算、不动协议池。主预算充足时仍走正常路径，不浪费次数。
     */
    fun reserve(
        requestedChars: Int,
        floorChars: Int = 0,
        allowRecovery: Boolean = false
    ): ToolOutputReservation = synchronized(lock) {
        // token → 字符：与 RequestBudget 同一口径（2.5 字符/token，整数 5/2）。
        val tokenCap = (tokens.toLong() * CHARS_PER_TOKEN_NUM / CHARS_PER_TOKEN_DEN)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val available = minOf(chars, tokenCap)
        val mainGrant = requestedChars.coerceAtMost(available)
            .coerceAtLeast(minOf(floorChars.coerceAtLeast(0), available))
            .coerceAtLeast(0)
        val useRecovery = allowRecovery && recoveryLeft > 0 && mainGrant < requestedChars
        val base: Int
        if (useRecovery) {
            recoveryLeft--
            // 错误结果的错因地板在恢复路径下同样有效：窗口极小的模型上
            // desiredInline 可能低于 MIN_ERROR_INLINE_CHARS，不能因此让错因被截断。
            base = maxOf(requestedChars.coerceAtLeast(0), floorChars.coerceAtLeast(0))
        } else {
            chars -= mainGrant
            tokens = (tokens - TokenBudget.estimateTokensFromCharCount(mainGrant)).coerceAtLeast(0)
            base = mainGrant
        }
        // 连一条最短提示都放不下时，从协议池补足（池已在播种时从两个维度扣除）。
        // 支取量同时受字符池与 token 池钳制：任何一个维度都不超支。
        val wanted = if (base < MIN_DELIVERY_CHARS) MIN_DELIVERY_CHARS - base else 0
        val topUp = minOf(
            wanted,
            protocol,
            (protocolTokens.toLong() * CHARS_PER_TOKEN_NUM / CHARS_PER_TOKEN_DEN)
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        )
        val topUpTokens = TokenBudget.estimateTokensFromCharCount(topUp)
        protocol -= topUp
        protocolTokens = (protocolTokens - topUpTokens).coerceAtLeast(0)
        val total = base + topUp
        // 熔断计数：只统计「连摘要块都放不下、只剩最短提示」这一档——正是模型
        // 拿不到任何正文的那一档。恢复通道交付的全文不计入，计数会被正常交付清零。
        // 1.24.6：共享计数非空时写 run 级（跨轮累计），否则退回 ledger 内自有计数（单测/回灌）。
        if (total < MIN_META_DELIVERY_CHARS) {
            streak++
            sharedExhaustion?.incrementAndGet()
        } else {
            streak = 0
            sharedExhaustion?.set(0)
        }
        ToolOutputReservation(
            grantedChars = total,
            protocolChars = topUp,
            protocolTokens = topUpTokens,
            recovered = useRecovery
        )
    }

    /**
     * 交付结算：归还未用额度（主预算与协议池各归各位），并把 token 扣减校准到
     * 实际交付文本。必须在 reserve 之后、同一次交付内传回同一凭据调用。
     *
     * 恢复通道的交付不占任何池，直接返回——否则未用额度会被错还进主预算。
     */
    fun settle(reservation: ToolOutputReservation, deliveredText: String) = synchronized(lock) {
        if (reservation.recovered) return@synchronized
        val unused = (reservation.grantedChars - deliveredText.length).coerceAtLeast(0)
        val protocolUnused = minOf(unused, reservation.protocolChars)
        chars += unused - protocolUnused
        protocol += protocolUnused
        val actualTokens = TokenBudget.estimateTokens(deliveredText)
        val mainReserved = TokenBudget.estimateTokensFromCharCount(reservation.grantedChars - reservation.protocolChars)
        val mainUsed = minOf(actualTokens, mainReserved)
        val protocolUsed = minOf(actualTokens - mainUsed, reservation.protocolTokens)
        tokens += mainReserved - mainUsed
        protocolTokens += reservation.protocolTokens - protocolUsed
    }

    companion object {
        /** 与 [RequestBudget.CHARS_PER_TOKEN] 同一口径：2.5 字符 ≈ 1 token（整数 5/2）。 */
        private const val CHARS_PER_TOKEN_NUM = 5L
        private const val CHARS_PER_TOKEN_DEN = 2L
    }
}

/**
 * 一轮工具交付的预算种子计算（纯函数，便于单测）。
 *
 * 显式计入任务书 Batch 2.3 要求的全部占用项：
 * - 系统提示词 [systemChars]
 * - 工具定义（schema）[toolSchemaChars]
 * - 对话历史 + 用户消息 + 已有工具调用结果 [historyChars]
 *
 * 取两条独立护栏的较严者，避免重复预留：
 * 1. 历史回灌护栏：[historyBudgetChars] 已按窗口 0.65 派生，天然为系统段/工具
 *    schema/回复留了 35%，因此这条只减历史占用；
 * 2. 输入窗口护栏：整段输入额度减去系统段、工具 schema 与历史占用。
 *
 * [inputChars] <= 0 表示窗口未知（模型元数据缺失）→ 只用第 1 条，安全降级。
 */
internal fun seedToolOutputBudget(
    historyUsedChars: Int,
    historyBudgetChars: Int,
    inputChars: Int,
    systemChars: Int = 0,
    toolSchemaChars: Int = 0
): ToolOutputBudget {
    val used = historyUsedChars.coerceAtLeast(0)
    val byHistory = (historyBudgetChars - used).coerceAtLeast(0)
    val remaining = if (inputChars <= 0) {
        byHistory
    } else {
        minOf(byHistory, (inputChars - systemChars.coerceAtLeast(0) - toolSchemaChars.coerceAtLeast(0) - used).coerceAtLeast(0))
    }
    return ToolOutputBudget(remaining, TokenBudget.estimateTokensFromCharCount(remaining))
}

/**
 * 由种子建立分配器：本轮交付（[ToolExecutionEngine]）与历史回灌重建
 * （[replayHistoryItems]）必须走同一个入口，否则两侧口径漂移会让同一条消息
 * 在生成与恢复后渲染出不同文本（前缀缓存整段失效）。
 */
/**
 * 供工具输出预算分配器（ToolOutputBudgetLedger）使用的稳定 system 预留口径。
 * 只依赖纯静态 system 段与历史预算比例（零阶梯悬崖、零 DB 迁移），
 * 确保跨回合记忆/摘要变化不会重新截断历史已交付的工具信封。
 * 安全预检（ContextBudgetManager.plan）仍使用完整的 estimateSystemPromptChars。
 */
internal fun toolLedgerSystemChars(
    staticSystemChars: Int,
    historyBudgetChars: Int
): Int {
    val dynamicReserve = (historyBudgetChars * 0.1).toInt().coerceIn(2_000, 8_000)
    return staticSystemChars.coerceAtLeast(0) + dynamicReserve
}

internal fun newToolOutputLedger(
    historyUsedChars: Int,
    historyBudgetChars: Int,
    inputChars: Int,
    systemChars: Int = 0,
    toolSchemaChars: Int = 0,
    /** 本次可能交付的 tool 消息条数：每条都要能发出一条最短提示。 */
    protocolMessages: Int = 32,
    /**
     * 本轮恢复通道可用次数（1.23.38）：本轮工具里有声明
     * [ToolOutputPolicy.recoveryChars] 的，按 [RECOVERY_CALLS_PER_ROUND] 给；
     * 没有则 0，行为与旧版完全一致。
     */
    recoveryCallsPerRound: Int = 0,
    /**
     * run 级熔断计数（1.24.6）：生成侧传 [RunScope.toolOutputExhaustionCounter]，
     * 回灌重放（ToolHistoryReplay）不传——重演历史不得污染真实交付的计数。
     */
    sharedExhaustion: java.util.concurrent.atomic.AtomicInteger? = null
): ToolOutputBudgetLedger {
    val seed = seedToolOutputBudget(historyUsedChars, historyBudgetChars, inputChars, systemChars, toolSchemaChars)
    val pool = MIN_DELIVERY_CHARS * protocolMessages.coerceAtLeast(1)
    val poolTokens = TokenBudget.estimateTokensFromCharCount(pool)
    return ToolOutputBudgetLedger(
        // 协议要求 tool 消息正文非空：预算耗尽时仍要发一条最短提示，
        // 这段开销先一次性从**字符与 token 两个维度**预留，交付时不临时超支。
        remainingChars = (seed.remainingChars - pool).coerceAtLeast(0),
        remainingTokens = (seed.remainingTokens - poolTokens).coerceAtLeast(0),
        // 协议池是「保底交付」，不随种子收缩：此前这里取 min(pool, seed.remaining)，
        // 预算种子为 0（系统提示 + 工具 schema + 历史吃满输入额度）时池也是 0，
        // 每条 tool 结果只剩 1 个字符，模型看到的就是「工具返回空」。
        // 种子充足时 pool 本就 ≤ seed，行为不变；只在预算耗尽时多出至多
        // MIN_DELIVERY_CHARS × 条数 的协议最小开销——这是唯一允许的超支，且有上界。
        protocolReserveChars = pool,
        protocolReserveTokens = poolTokens,
        recoveryCallsPerRound = recoveryCallsPerRound,
        sharedExhaustion = sharedExhaustion
    )
}

/** 本轮恢复通道默认次数：足够「先搜索、再读一页」，再多就该考虑新开会话。 */
internal const val RECOVERY_CALLS_PER_ROUND = 2

/** 工具定义（schema）在请求里的字符占用：本轮交付与历史回灌共用同一口径。 */
internal fun toolSchemaChars(schemas: List<com.mobileagent.net.WireTool>): Int = schemas.sumOf {
    val spec = it.function ?: return@sumOf 0
    spec.name.length + spec.description.orEmpty().length + (spec.parameters?.toString()?.length ?: 0)
}

/** 回灌历史的字符占用（与裁剪层 [wireCharCount] 同口径，含 tool_calls/附件/思考回灌）。 */
internal fun historyItemChars(item: HistoryItem, replayReasoning: Boolean = false): Int {
    val wire = item.wire
    // 与 RequestDiagnostics / WireHistoryTrim 共用同一口径：多模态 JsonArray 里的
    // image_url 按 IMAGE_ATTACHMENT_ESTIMATE_CHARS(2_560) 折算，绝不按 base64 原文长度计价。
    val contentChars = com.mobileagent.net.estimateWireContentChars(wire.content)
    val callChars = wire.toolCalls?.sumOf { it.function.arguments.length + it.function.name.length } ?: 0
    val nativeChars = (wire.serverToolCalls?.toString()?.length ?: 0) + (wire.annotations?.toString()?.length ?: 0)
    val reasoningChars = if (replayReasoning) (wire.reasoningContent?.length ?: 0) else 0
    // JsonArray 内已按 image_url 计价，不再重复叠加 item.images。
    val imageChars = if (wire.content is kotlinx.serialization.json.JsonArray) {
        0
    } else {
        item.images.size * IMAGE_ATTACHMENT_ESTIMATE_CHARS
    }
    return contentChars + callChars + nativeChars + reasoningChars + imageChars
}