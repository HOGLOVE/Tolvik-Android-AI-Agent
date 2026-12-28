package com.mobileagent.agent

import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.data.repo.MemoryRecallConfig
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.decodeAttachments
import com.mobileagent.model.PerfMode
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.decodeToolSet
import com.mobileagent.model.normalizeToolSchema
import com.mobileagent.model.resolveSubAgentRef
import com.mobileagent.model.withModelRef
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.WireFunctionSpec
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class SubAgentState {
    RUNNING,
    DONE,
    ERROR,
    CANCELED,

    /**
     * 团队预算硬停（1.23.39）：成员没产出任务结果就被预算拦下。
     *
     * 单列而不是复用 [DONE]：旧实现把这种成员画成绿色「完成」，用户看到 4 个完成、
     * 实际一个都没跑；也不能复用 [ERROR]（不是执行错误，是额度不够）。
     */
    BUDGET_STOPPED
}


/** 子代理执行过程中的一步工具调用（ok=null 表示正在执行）。 */
data class SubAgentStep(val name: String, val ok: Boolean?, val elapsedMs: Long)

/** 一个子代理任务的实时进度快照。 */
data class SubAgentRun(
    val id: Long,
    val task: String,
    val state: SubAgentState,
    val round: Int,
    val steps: List<SubAgentStep>,
    val text: String,
    val conclusion: String?,
    /** 角色 id（团队/角色模板功能）；null = 无角色，走既有路径。 */
    val role: String? = null,
    /** 所属团队 id；null = 独立子代理。 */
    val teamId: Long? = null,
    /** 软预算已用 tokens（仅团队有意义，供卡片显示进度）。 */
    val budgetUsedTokens: Int = 0,
    /**
     * 发起这次子代理的 assistant 消息 id；null = 无归属（旧数据/测试直构）。
     *
     * 界面按它把卡片放回对应气泡内（执行过程块下方），不再统一堆在列表尾部。
     * 值来自协程上下文 [SubAgentOwner]，见 [ToolExecutionEngine.executeToolCalls]。
     */
    val ownerMessageId: Long? = null,
    /**
     * 这次子代理所属的会话 id；null = 归属未知（旧数据/测试直构/无 run 作用域）。
     *
     * 界面按它只渲染当前会话的卡片：多会话并行跑任务时，全进程只有一个 run 列表，
     * 不过滤就会把会话 B 的子代理卡片画进会话 A 的聊天流里。
     * 值来自协程上下文 [currentRunSessionId]（见 [RunScope]），与 [ownerMessageId] 同一套机制。
     */
    val sessionId: Long? = null
) {
    companion object {
        /** 进度文本向 UI 推送的最小间隔：流式时每 token 都全量重组列表会让界面掉帧。 */
        const val TEXT_EMIT_INTERVAL_MS = 100L
    }
}

/**
 * 团队成员规格（来自 run_team 的工具参数）。
 * [role] 引用 prefs 里的角色 id；给了但找不到时该成员直接判失败。
 * [priority] 任务优先级（0 = 默认，越大越优先）：只影响预算份额权重，不影响执行顺序。
 */
data class TeamMemberSpec(val role: String?, val task: String, val priority: Int = 0)

/**
 * 统一解析子代理实际设置：角色模型优先，其次 subAgentModel，最后跟随主模型；
 * 供应商槽位与模型引用一起切换。团队预算计算和实际执行必须共用这条路径。
 */
internal fun resolveSubAgentExecutionSettings(settings: AppSettings, role: SubAgentRole?): AppSettings {
    val roleApplied = applySubAgentRole(settings, role)
    val subRef = if (role?.model.isNullOrBlank()) resolveSubAgentRef(roleApplied) else null
    return roleApplied.withModelRef(subRef)
}

/**
 * 汇总团队所有有效成员的真实请求链窗口（角色/子代理模型 + 各自备用模型）。
 * 预算是团队累计 token 软预算，不是单轮上下文长度；调用方只把最严格已知窗口用于
 * TeamPolicy 既有的 60% 封顶。未知窗口不按模型名猜，全部未知时返回 null。
 */
internal fun resolveTeamModelWindowTokens(
    settings: AppSettings,
    members: List<TeamMemberSpec>,
    roles: List<SubAgentRole>,
    resolveWindow: (AppSettings) -> Int
): Int? {
    val windows = buildList {
        members.take(TeamPolicy.MAX_MEMBERS).forEach { member ->
            val role = roles.byIdOrNull(member.role)
            if (!member.role.isNullOrBlank() && role == null) return@forEach
            val childSettings = resolveSubAgentExecutionSettings(settings, role)
            requestModelSettings(childSettings).forEach { candidate ->
                add(resolveWindow(candidate))
            }
        }
    }
    return TeamPolicy.strictestKnownWindowTokens(windows)
}

/**
 * 子代理：用一个内存态 store 跑一遍 [AgentRunner]，返回其最终结论。
 * 只允许一层（子代理的工具集去掉 spawn_agent），可多个并存（各自独立的内存 store）。
 * 运行期间的进度通过 [runs] 暴露，供界面实时展示。
 */
class SubAgentRunner(
    private val registryProvider: () -> ToolRegistry,
    private val tokenStatDao: TokenStatDao,
    /** 并发上限；返回 0 表示不限。 */
    private var concurrencyProvider: () -> Int = { 0 },
    /** 团队软预算的默认值（读设置页；0 = 不限）。模型传了更小的数就取小，见 [TeamPolicy.resolveBudget]。 */
    private val budgetProvider: () -> Int = { TeamPolicy.DEFAULT_BUDGET_TOKENS },
    /** 与 [AgentRunner] 同款注入点：默认用真实 client，测试可换成不联网的假实现。 */
    private val clientFactory: (baseUrl: String, apiKey: String, apiPath: String, headers: Map<String, String>) -> OpenAiClient =
        { baseUrl, apiKey, apiPath, headers -> OpenAiClient(baseUrl, apiKey, apiPath, headers) },
    /**
     * 子代理卡片里的正文与思考段同样展示给用户，所以也要注入输出语言指令。
     * 用 lambda 而不是值：用户在子代理运行期间切语言，下一轮就该跟上。
     * null = 不注入（测试默认）。
     */
    private val outputLanguageInstruction: () -> String? = { null },
    /**
     * 子代理落库的用户可见文案（跟随界面语言）：子代理的消息也会显示在卡片里，
     * 与主对话同源。默认历史写死的中文。
     */
    private val texts: AgentTexts = AgentTexts.Default,
    private val settingsClientFactory: ((AppSettings) -> OpenAiClient)? = null,
    /** 团队预算读取前触发各成员实际模型的能力刷新；失败时仍按既有未知窗口策略处理。 */
    private val modelCapabilitiesRefresh: ((List<AppSettings>) -> Unit)? = null,
    /**
     * 子代理会话存储工厂（1.23.108，批次 B-2）。
     *
     * null = 沿用 [InMemoryChatStore]（跑完即丢，不落库）。这是**默认值**，保证既有
     * 构造点与单测行为逐字节不变。
     *
     * 非 null 时返回 [PersistentChatStore]：子代理会话真实写进 sessions 表，`kind` 标为
     * [com.mobileagent.model.SESSION_KIND_SUBAGENT]，抽屉查询会把它过滤掉。落库后
     * 进程重启仍能回看，也是 resume（批次 B-3）的前提。
     *
     * 用 lambda 而不是实例：每次 run 需要独立的 `boundSessionId`，共享实例会串会话。
     */
    private val chatStoreFactory: (suspend (Long?) -> ChatStore)? = null,
    /**
     * 子代理会话清理器（1.23.108，批次 B-4）。
     *
     * 只有 [chatStoreFactory] 非 null（真正落库）时才需要它；为 null 表示不清理。
     * 注入而非内部 new：单测要能塞假实现验证「跑完会触发」，且清理阈值可配。
     */
    private val sessionPruner: SubAgentSessionPruner? = null
) {

    private val _runs = MutableStateFlow<List<SubAgentRun>>(emptyList())
    val runs: StateFlow<List<SubAgentRun>> = _runs.asStateFlow()

    /**
     * 用户主动终止（1.19.3）：runId → 取消该 run 所在协程的引用。
     *
     * 用 `Job` 而不是「置一个 canceled 标志」：软预算收尾是在轮次之间检查的，
     * 而一次工具调用可能正在跑几十秒，标志位要等它自己结束才生效——那对用户
     * 等于点了没反应。取消 Job 能让 `withContext`/`withTimeout` 立刻抛
     * CancellationException，在途工具链整条退出。
     *
     * 只存 RUNNING 的 run；[runInternal] 的 finally 会清掉自己那条，
     * 避免这张表随会话变长无界增长。
     */
    private val runJobs = ConcurrentHashMap<Long, Job>()

    /**
     * 团队预算账本（1.23.34）：一次 run_team 一个 [TeamBudgetLedger] 实例，
     * 成员并发记账、未用份额回收、子任务/团队两级耗尽判定都在账本里。
     * 旧 teamTokens map 只记团队累计；账本兼容该口径（teamUsed）并补齐子任务维度。
     * run 结束时不清零——团队预算是一次 `run_team` 调用的口径，账本随调用结束丢弃。
     */

    private val seq = AtomicLong(0)

    private val gateLock = Any()
    private var gateLimit = 0
    private var gate: Semaphore? = null
    private val dynamicGate = DynamicConcurrencyGate()

    /**
     * 性能档位闸门：每个档位一个**进程内共享**的信号量。
     *
     * 原实现每次 `run()` 都新建 `Semaphore(modeCap)`，于是并发子代理各自持有一把
     * 独立的锁，慢速档的「限 1」形同虚设（4 个成员同时拿到各自的 1 个 permit）。
     * 按档位缓存后，同一档位下的所有 run 抢的是同一把锁。
     * 档位是用户手动切换的稀有事件，缓存只增不删也不会长大。
     */
    private val modeGates = ConcurrentHashMap<PerfMode, Semaphore>()

    /** 当前并发闸门；null 表示不限并发。仅测试与内部使用。 */
    internal fun gateForTest(): Semaphore? = gate()

    /**
     * 清掉所有已结束的卡片（1.21.23）。
     *
     * [runs] 是进程级 StateFlow，既没有会话归属也会跨轮保留最近几条，
     * 于是上一轮的团队/子代理卡片会挂在新一轮会话里。会话切换与新一轮提问时调一次，
     * 只清终态：正在跑的不动，用户还要看进度。
     */
    fun clearFinished() {
        _runs.update { list -> list.filter { it.state == SubAgentState.RUNNING } }
    }

    /** 仅清理指定会话的终态记录，保留其他会话与所有运行中的子代理。 */
    fun clearFinished(sessionId: Long) {
        _runs.update { list ->
            list.filter { it.state == SubAgentState.RUNNING || it.sessionId != sessionId }
        }
    }

    /** 当前档位闸门；null 表示该档位不收窄。仅测试与内部使用。 */
    internal fun modeGateForTest(mode: PerfMode): Semaphore? = modeGate(mode)

    /** 测试用：改并发上限。 */
    internal fun concurrencyForTest(limit: Int) {
        concurrencyProvider = { limit }
    }

    /**
     * 按当前上限取（或重建）信号量；上限为 0 时返回 null（不限并发）。
     * 固定上限构造一次后不再在运行中重建：重建会让旧 permit 全部作废，
     * 在途协程的计数与实际并发脱钩，反而可能超出上限。
     */
    private fun gate(): Semaphore? = synchronized(gateLock) {
        val limit = concurrencyProvider().coerceAtLeast(0)
        if (limit <= 0) {
            gate = null
            gateLimit = 0
            return null
        }
        val existing = gate
        if (existing != null && gateLimit == limit) {
            return existing
        }
        // 上限变化：沿用已有信号量（若已有），仅在从「不限」切到「限流」时新建。
        // 已经持有/等待 permit 的在途任务不会因为换信号量而被漏算。
        if (existing != null) {
            gateLimit = limit
            return existing
        }
        val created = Semaphore(limit)
        gate = created
        gateLimit = limit
        created
    }

    /** 按性能档位取（并缓存）收窄闸门；[PerfPolicy.subAgentLimitFor] 为 null 时不收窄。 */
    private fun modeGate(mode: PerfMode): Semaphore? {
        val cap = PerfPolicy.subAgentLimitFor(mode) ?: return null
        return modeGates.getOrPut(mode) { Semaphore(cap) }
    }

    suspend fun run(
        task: String,
        settings: AppSettings,
        memories: List<String> = emptyList(),
        role: SubAgentRole? = null,
        teamId: Long? = null,
        /**
         * 续跑既有子代理会话（1.23.108，批次 B-3）：传上次 run 的会话 id，
         * 消息追加进那条会话而不是新开一条。null = 全新运行（默认）。
         *
         * 只对持久 store 生效——内存版每次 run 都是新 store，无从续跑，
         * 此时该参数被忽略（见 [runInternal]）。
         */
        resumeSessionId: Long? = null
    ): String = runWithSteps(task, settings, memories, role, teamId, resumeSessionId = resumeSessionId).text

    /**
     * 与 [run] 同一条路径，但把「本次 run 落库的子代理会话 id」一并带出来（1.23.108）。
     *
     * 为什么不能只改 [run] 的返回值：`run` 的调用方（团队、测试）只要文本，
     * 而 [com.mobileagent.agent.tools.SpawnAgentTool] 需要 id 才能把 resume 的值
     * 回吐给模型。加一个平行入口比改返回类型波及面小得多。
     *
     * 返回的 id 为 null 表示本次走内存版（未落库），此时 resume 不可用。
     */
    data class DetailedRunResult(
        val text: String,
        val subAgentSessionId: Long?,
        val budgetStopped: Boolean = false,
        val stopReason: String? = null,
        val steps: Int = 0,
        val attachments: List<Attachment> = emptyList()
    )

    /** 结构化单子代理入口：向 [com.mobileagent.agent.tools.SpawnAgentTool] 透传预算硬停与步数状态。 */
    suspend fun runDetailedResult(
        task: String,
        settings: AppSettings,
        memories: List<String> = emptyList(),
        role: SubAgentRole? = null,
        resumeSessionId: Long? = null
    ): DetailedRunResult {
        val result = runWithSteps(
            task, settings, memories, role, teamId = null, resumeSessionId = resumeSessionId
        )
        return DetailedRunResult(
            text = result.text,
            subAgentSessionId = result.subAgentSessionId,
            budgetStopped = result.budgetStopped,
            stopReason = result.stopReason,
            steps = result.steps,
            attachments = result.attachments
        )
    }

    suspend fun runDetailed(
        task: String,
        settings: AppSettings,
        memories: List<String> = emptyList(),
        role: SubAgentRole? = null,
        resumeSessionId: Long? = null
    ): Pair<String, Long?> {
        val result = runDetailedResult(
            task, settings, memories, role, resumeSessionId = resumeSessionId
        )
        return result.text to result.subAgentSessionId
    }

    /**
     * 与 [run] 同一条路径，但把「这个子代理实际用了几步」一并带出来。
     *
     * 团队摘要要按成员显示步数，原先靠从返回文本里正则回解「—— 子代理步骤（N）——」，
     * 生产者拼串、消费者解析，改一个字就断。这里直接传结构化的步骤数。
     */
    private suspend fun runWithSteps(
        task: String,
        settings: AppSettings,
        memories: List<String>,
        role: SubAgentRole?,
        teamId: Long?,
        /** 团队预算信号（1.21.23）；单人 spawn 传 null。 */
        budgetSignal: (() -> Boolean)? = null,
        /** 子任务执行限制（1.23.34）；单人 spawn 传 null。 */
        runLimits: RunLimits? = null,
        /** 用量记账回调（1.23.34）：团队账本按成员累计；单人 spawn 传 null。 */
        onUsage: ((promptTokens: Int, completionTokens: Int) -> Unit)? = null,
        /** 续跑的既有会话 id（1.23.108）；null = 新开会话。 */
        resumeSessionId: Long? = null
    ): InternalRunResult {
        // 角色与 subAgentModel 在进闸门前统一解析；团队预算也复用同一设置解析函数。
        val effective = resolveSubAgentExecutionSettings(settings, role)
        // 慢速档额外收窄一层：在用户自设上限之上再按档位取 min。
        // 闸门按档位共享（见 modeGates），不能每次新建——新建等于没限流。
        val outer = modeGate(settings.perfMode)
        val limitProvider = { concurrencyProvider().coerceAtLeast(0) }
        val execute: suspend () -> InternalRunResult = {
            runInternal(task, effective, memories, role, teamId, budgetSignal, runLimits, onUsage, resumeSessionId)
        }
        return if (outer != null) {
            outer.withPermit { dynamicGate.withPermit(limitProvider, execute) }
        } else {
            dynamicGate.withPermit(limitProvider, execute)
        }
    }

    /**
     * 团队执行：多个成员并发跑，返回摘要文本。
     *
     * 与逐个调 [run] 的三点差别：
     * 1. 走**独立闸门**（[TeamPolicy.MAX_TEAM_CONCURRENCY] 封顶），不与主会话的
     *    spawn_agent 抢 permit，否则 4 人团队 + 主代理再派生会互锁到软预算耗尽；
     * 2. 用 `supervisorScope`：单个成员失败只降级成一行「失败」，不取消整队；
     *    但**主代理取消**会经结构化并发传导给全部成员，不留后台空烧；
     * 3. 主会话只拿摘要（[TeamDigest.build]），成员全文留在各自的 run 卡片里。
     *
     * @param roles 可用角色表；[members] 里引用未定义角色时该成员直接判失败，不静默降级
     */
    suspend fun runTeam(
        title: String,
        sharedContext: String,
        members: List<TeamMemberSpec>,
        settings: AppSettings,
        memories: List<String> = emptyList(),
        roles: List<SubAgentRole> = emptyList(),
        /** 模型传入的预算；0 或未填 = 交给 [budgetProvider] 的设置值决定（1.21.23）。 */
        budgetTokens: Int = 0,
        /** 子任务工具调用预算（1.23.34）；0 = 不限（旧行为）。 */
        subtaskMaxToolCalls: Int = 0,
        /** 子任务输出 token 预算（1.23.34）；0 = 自动（团队预算的份额派生），团队不限时不限。 */
        subtaskOutputTokens: Int = 0
    ): String {
        if (members.isEmpty()) return "(团队没有成员)"
        val count = TeamPolicy.clampMembers(members.size)
        val teamId = seq.incrementAndGet()
        val capacity = TeamPolicy.concurrency(settings.subAgentConcurrency)
        val teamGate = Semaphore(capacity)
        val refreshCandidates = members.take(count).flatMap { member ->
            val role = roles.byIdOrNull(member.role)
            if (!member.role.isNullOrBlank() && role == null) emptyList()
            else requestModelSettings(resolveSubAgentExecutionSettings(settings, role))
        }
        modelCapabilitiesRefresh?.invoke(refreshCandidates)
        // 1.23.39：团队预算不再按模型窗口封顶（累计记账 ≠ 单请求大小），
        // 因此不再解析「最严窗口」——单次请求不超窗口由 AgentRunner 的输入估算与
        // roundOutputCap 保证。用户设 120k 就是 120k，不再被悄悄砍成 76.8k。
        val budget = TeamPolicy.effectiveBudget(
            TeamPolicy.resolveBudget(budgetProvider(), budgetTokens),
            modelWindowTokens = null
        )
        // 派发前预检（1.23.39）：先算每个成员跑一轮的固定开销（系统提示 + 工具 schema +
        // 任务文本 + 最小输出）。预算不够就一个都不派发——旧实现让每个成员各自失败并
        // 正常结束，卡片全是绿色「完成」，主代理还会照着摘要重派，形成空转。
        val perMemberFloors = members.take(count).map { spec ->
            estimateMemberFixedTokens(
                settings = settings,
                spec = spec,
                role = roles.byIdOrNull(spec.role),
                sharedContext = sharedContext,
                memories = memories
            )
        }
        val preflight = preflightTeamBudget(budget, perMemberFloors)
        // 观测（3.6）：只含数值，真机上据此核对「每成员固定开销」是否与预检假设一致。
        com.mobileagent.util.AppLog.info(
            "team-budget",
            "preflight: floors=$perMemberFloors required=${preflight.requiredTokens} " +
                "budget=${preflight.budgetTokens} accepted=${preflight.accepted} " +
                "affordable=${preflight.affordableMembers}"
        )
        if (!preflight.accepted) {
            val avgFloor = (preflight.requiredTokens / preflight.memberCount).coerceAtLeast(1)
            val suggestion = if (preflight.affordableMembers > 0) {
                "请把 members 减到 ${preflight.affordableMembers} 个"
            } else {
                "当前预算连 1 个成员都跑不动，请提高团队预算"
            }
            return TEAM_PREFLIGHT_REJECT_PREFIX +
                "$count 个成员各跑一轮至少需要约 $avgFloor tokens（系统提示 + 工具 schema + 任务文本 + 最小输出），" +
                "合计约 ${preflight.requiredTokens}，当前团队预算 ${preflight.budgetTokens} 只够 ${preflight.affordableMembers} 个成员。\n" +
                "$suggestion，或把 budget_tokens 提到 ≥ ${preflight.requiredTokens}；" +
                "也可以在设置里把团队预算调到 240k / 不限。本次未派发任何成员。"
        }
        // 子任务预算分配（1.23.34，3.5）：需求权重 = 任务文本长度 × (1 + 优先级)；
        // 份额总和 ≤ 团队总预算。轮次上限沿用既有解析（subAgentMaxRounds 优先，其次全局 maxToolRounds）。
        val plan = planTeamBudget(
            totalTokens = budget,
            taskWeights = members.take(count).map { it.task.length },
            maxRounds = settings.subAgentMaxRounds.takeIf { it > 0 } ?: settings.maxToolRounds,
            requestedToolCallBudget = subtaskMaxToolCalls,
            requestedOutputBudget = subtaskOutputTokens,
            priorities = members.take(count).map { it.priority },
            memberFloors = perMemberFloors
        )
        val ledger = TeamBudgetLedger(plan)
        com.mobileagent.util.AppLog.info(
            "team-budget",
            "plan: total=${budget ?: "unlimited"} allocations=${plan.subtasks.map { it.tokenBudget }} " +
                "max_rounds=${plan.subtasks.firstOrNull()?.maxRounds ?: 0} " +
                "tool_call_budget=$subtaskMaxToolCalls output_budget=${plan.subtasks.firstOrNull()?.outputTokenBudget ?: 0}"
        )

        val results = supervisorScope {
            val teamJob = coroutineContext[Job]
            val deferreds = members.take(count).mapIndexed { memberIndex, spec ->
                Triple(memberIndex, spec, async {
                    val role = roles.byIdOrNull(spec.role)
                    if (spec.role != null && role == null) {
                        // 未知角色：明确失败，别让人以为成员已经按角色跑过了
                        ledger.finish(memberIndex)
                        return@async TeamMemberResult(
                            role = spec.role,
                            conclusion = "未知角色：${spec.role}",
                            steps = 0,
                            failed = true,
                            reason = "未知角色：${spec.role}"
                        )
                    }
                    val task = if (sharedContext.isBlank()) {
                        spec.task
                    } else {
                        "【团队背景】\n$sharedContext\n\n【你的任务】\n${spec.task}"
                    }
                    // 运行中预算信号：子任务份额或团队总额任一花掉 80%，该成员收到一次收尾提示。
                    val budgetSignal: (() -> Boolean)? = budget?.let { { ledger.shouldWrapUpMember(memberIndex) } }
                    val subtask = plan.subtasks[memberIndex]
                    // 原子预算预留门（1.23.34 合并修复）：检查+占用同锁完成，防并发超支；
                    // 结算（settle）是团队账本唯一的记账入口，onUsage 不再重复记账。
                    val gate: BudgetGate? = if (budget != null) {
                        object : BudgetGate {
                            override fun tryAcquire(estimatedTokens: Int): BudgetReservation =
                                ledger.reserve(memberIndex, estimatedTokens)
                            override fun settle(reservationId: Long, promptTokens: Int, completionTokens: Int, estimated: Boolean) {
                                ledger.settle(reservationId, promptTokens, completionTokens, estimated)
                            }
                            override fun release(reservationId: Long) = ledger.release(reservationId)
                            override fun reservedInFlight(): Int = ledger.teamReserved()
                        }
                    } else null
                    val runLimits = RunLimits(
                        stopSignal = {
                            when {
                                ledger.teamExhausted() ->
                                    "团队 token 预算已用尽（${ledger.teamUsed()} / ${budget ?: 0}），" +
                                        "本子任务停止继续请求；已完成的结果保留在上文。"
                                ledger.memberExhausted(memberIndex) ->
                                    texts.subtaskBudgetExhausted(ledger.memberUsed(memberIndex), ledger.memberAllocation(memberIndex))
                                else -> null
                            }
                        },
                        maxToolCalls = subtask.maxToolCalls,
                        outputTokenBudget = subtask.outputTokenBudget,
                        budgetGate = gate
                    )
                    val text = try {
                        teamGate.withPermit {
                            runWithSteps(
                                task = task,
                                settings = settings,
                                memories = memories,
                                role = role,
                                teamId = teamId,
                                budgetSignal = budgetSignal,
                                runLimits = runLimits,
                                // 有预留门时记账走 settle（含 usage 缺失的保守估算）；
                                // 不限预算时沿用旧的 Usage 事件记账，只作统计。
                                onUsage = if (gate == null) {
                                    { prompt, completion -> ledger.account(memberIndex, prompt, completion) }
                                } else null
                            )
                        }
                    } catch (e: CancellationException) {
                        ledger.finish(memberIndex)
                        if (teamJob?.isActive == true) {
                            return@async TeamMemberResult(
                                role = role?.name?.ifBlank { role.id } ?: spec.role.orEmpty(),
                                conclusion = null,
                                steps = 0,
                                failed = true,
                                reason = "已取消"
                            )
                        }
                        throw e
                    } catch (e: Exception) {
                        // 单成员失败只降级成一行「失败」；未用份额回收给仍在跑的成员。
                        ledger.finish(memberIndex)
                        return@async TeamMemberResult(
                            role = role?.name?.ifBlank { role.id } ?: spec.role.orEmpty(),
                            conclusion = e.message,
                            steps = 0,
                            failed = true,
                            reason = e.message?.takeIf { it.isNotBlank() }
                                ?: (e::class.simpleName ?: "异常")
                        )
                    }
                    ledger.finish(memberIndex)
                    TeamMemberResult(
                        role = role?.name?.ifBlank { role.id } ?: "成员",
                        conclusion = text.text,
                        steps = text.steps,
                        failed = text.failed,
                        // 预算硬停不是「完成」：摘要与卡片都必须能区分，否则主代理会照着
                        // 「已完成」的摘要重派，用户也会以为 4 件事都做完了（1.23.39）。
                        budgetSkipped = text.budgetStopped,
                        reason = when {
                            text.failed -> text.text.takeIf { it.isNotBlank() } ?: "执行失败"
                            text.budgetStopped -> text.stopReason?.takeIf { it.isNotBlank() } ?: "预算耗尽，未完成"
                            else -> ""
                        },
                        subAgentSessionId = text.subAgentSessionId
                    )
                })
            }
            deferreds.map { (memberIndex, spec, deferred) ->
                try {
                    deferred.await()
                } catch (e: CancellationException) {
                    ledger.finish(memberIndex)
                    if (teamJob?.isActive == true) {
                        val role = roles.byIdOrNull(spec.role)
                        TeamMemberResult(
                            role = role?.name?.ifBlank { role.id } ?: spec.role.orEmpty(),
                            conclusion = null,
                            steps = 0,
                            failed = true,
                            reason = "已取消"
                        )
                    } else {
                        throw e
                    }
                }
            }
        }

        // 主会话只回摘要：全文在各自卡片里。预算是否到点由 [TeamPolicy.shouldWrapUp] 决定，
        // 这里只在超预算时给主代理一句提示，不截断成员产出。
        // 口径用账本 teamUsed：`_runs` 只保留最近几条已结束的 run，累加它会漏掉最早的成员。
        val usedTokens = ledger.teamUsed()
        com.mobileagent.util.AppLog.info("team-budget", "settled: ${ledger.statsLine()}")
        val wrapUp = TeamPolicy.shouldWrapUp(usedTokens, budget, alreadyInjected = false)
        val digest = TeamDigest.buildForParent(title.takeIf { it.isNotBlank() }, results)
        if (!wrapUp) return digest
        // 措辞：这是预算状态，不是让主代理立刻收手。原来写「建议现在收尾」，
        // 实际冒险时被读成「主任务必须结束」，于是摘要没读完就草草作答。
        val total = budget ?: 0
        val pct = if (total > 0) (usedTokens * 100L / total).coerceAtMost(100L) else 0
        val exhausted = total > 0 && usedTokens >= total
        // 1.23.39：耗尽时不能再建议「换更小的 budget 重派」——新团队预算更小，
        // 只会立刻再次全灭，主代理会据此陷入「重派 → 假完成 → 再重派」的空转。
        val advice = if (exhausted) {
            "——预算已用尽，重派会立即再次失败，不要重试。请直接用以上已有结果作答，" +
                "并告知用户可提高团队预算（设置 → 子代理 → 团队预算）后重试。"
        } else {
            "——这是预算状态，不是任务终止指令：以上各成员已返回完整结论与执行步骤，够用就直接综合回答；" +
                "仅在存在缺口或失败成员时补充对应部分。"
        }
        return digest + "\n\n[团队预算] 已用 $usedTokens / $total tokens（$pct%" +
            (if (exhausted) "，已用尽" else "") + "）" + advice
    }

    /**
     * 单个成员「跑一轮」的固定开销估算（tokens）：系统提示 + 工具 schema + 任务文本
     * + 最小输出 + 预留安全余量。
     *
     * 与 AgentRunner 的 [estimateRoundInputTokens] 同一口径：预检必须和真实请求算同一笔账，
     * 否则又会出现「预检说够、第一轮就批不出输出」的两套口径。
     */
    private fun estimateMemberFixedTokens(
        settings: AppSettings,
        spec: TeamMemberSpec,
        role: SubAgentRole?,
        sharedContext: String,
        memories: List<String>
    ): Int {
        val child = childSettingsFor(resolveSubAgentExecutionSettings(settings, role))
        val taskText = if (sharedContext.isBlank()) {
            spec.task
        } else {
            "【团队背景】\n$sharedContext\n\n【你的任务】\n${spec.task}"
        }
        val systemChars = estimateSystemPromptChars(
            settings = child,
            personaPrompt = child.systemPrompt.takeIf { it.isNotBlank() },
            outputLanguageInstruction = outputLanguageInstruction(),
            memories = memories,
            contextSummary = null
        )
        val schemaChars = toolSchemaChars(memberToolSchemas(child))
        val history = listOf(
            HistoryItem(wire = WireMessage(role = ROLE_USER, content = JsonPrimitive(taskText)))
        )
        return estimateRoundInputTokens(history, systemChars, schemaChars) +
            MIN_ROUND_OUTPUT_TOKENS + RESERVATION_SAFETY_MARGIN_TOKENS
    }

    /** 子代理实际会下发的工具 schema（与 runInternal 的启用集过滤保持同一条）。 */
    private fun memberToolSchemas(settings: AppSettings): List<WireTool> {
        val enabled = (decodeToolSet(settings.subAgentTools) ?: settings.enabledTools)
            .filterNot { it == "spawn_agent" || it == "run_team" }
            .toSet() - setOf("task", "recall_history")
        return registryProvider().all().filter { it.name in enabled }.map { tool ->
            WireTool(
                function = WireFunctionSpec(
                    name = tool.name,
                    description = tool.description,
                    parameters = normalizeToolSchema(tool.parametersSchema())
                )
            )
        }
    }

    /** 结构化返回：返回文本 + 这个子代理实际执行的工具步数（团队摘要按它显示）。 */
    private data class InternalRunResult(
        val text: String,
        val steps: Int,
        /** 是否因团队预算硬停而结束（1.23.39）；true 时摘要必须标「未完成」。 */
        val budgetStopped: Boolean = false,
        val stopReason: String? = null,
        val failed: Boolean = false,
        /**
         * 这次 run 落库的**子代理自身**会话 id（1.23.108，批次 B-3）。
         *
         * 注意别和 [SubAgentRun.sessionId] 搞混——那个是**父会话** id（UI 按它过滤卡片）。
         * 这个才是 `spawn_agent` 的 `resume` 参数该填的值，是 resume 闭环的唯一出口。
         * null = 本次走内存版，没有落库，无从续跑。
         */
        val subAgentSessionId: Long? = null,
        val attachments: List<Attachment> = emptyList()
    )

    /**
     * 一次子代理 run 的事件累加器。
     *
     * 从 `runInternal` 的 `collect { when (event) ... }` 整块搬出：每个分支只写本 run 的进度
     * （流式文本缓冲 / 最后一条 assistant 消息 id / 错误信息 / 团队预算用量），
     * 不参与控制流，也不读写 `runInternal` 的其它局部变量，因此可以整体搬走而
     * 不改变事件处理顺序或状态机。
     *
     * 缓冲与计时器必须是每个 run 各自的实例——多子代理并发时共享会互相串台。
     */
    private class RunProgressTracker(
        private val runId: Long,
        private val update: (Long, (SubAgentRun) -> SubAgentRun) -> Unit
    ) {
        /** 流式文本的本地累加缓冲：避免每 token 都 copy 整个 SubAgentRun。 */
        private val pendingText = StringBuilder()

        /** 最近一次 `Finished` 报上来的助手消息 id（收尾时按它取结论）。 */
        var lastAssistantId: Long = 0L
            private set

        /** 整轮失败时的错误文案；非 null 表示这次 run 已按失败收尾。 */
        var errorMessage: String? = null
            private set

        private var lastEmitAt = 0L

        /** 处理一条 [AgentEvent]。分支语义与拆分前逐条一致。 */
        fun onEvent(
            event: AgentEvent,
            onUsage: ((promptTokens: Int, completionTokens: Int) -> Unit)?,
            teamId: Long?
        ) {
            when (event) {
                is AgentEvent.Round -> update(runId) { it.copy(round = event.index) }
                is AgentEvent.ToolStart -> update(runId) {
                    it.copy(steps = it.steps + SubAgentStep(event.name, null, 0))
                }
                // Provider-side web-tool progress is surfaced by the main chat UI only.
                // Sub-agent summaries remain based on their existing local step contract.
                is AgentEvent.ProviderToolProgress -> Unit
                is AgentEvent.ToolEnd -> update(runId) { run ->
                    val index = run.steps.indexOfLast { it.name == event.name && it.ok == null }
                    if (index < 0) {
                        run
                    } else {
                        val steps = run.steps.toMutableList()
                        steps[index] = steps[index].copy(ok = event.ok, elapsedMs = event.elapsedMs)
                        run.copy(steps = steps)
                    }
                }
                // 累加到本地缓冲，按间隔整体推送：每 token 都 copy 会触发全列表重组
                is AgentEvent.Delta -> {
                    pendingText.append(event.text)
                    val now = System.currentTimeMillis()
                    if (now - lastEmitAt >= SubAgentRun.TEXT_EMIT_INTERVAL_MS) {
                        lastEmitAt = now
                        update(runId) { it.copy(text = pendingText.toString()) }
                    }
                }
                // 子代理整轮失败时父代理原本只会看到「没有产出结论」，失败原因被丢掉
                is AgentEvent.Error -> {
                    errorMessage = event.message
                    update(runId) {
                        it.copy(state = SubAgentState.ERROR, conclusion = event.message)
                    }
                }
                is AgentEvent.Finished -> lastAssistantId = event.messageId
                // 累计团队预算：团队场景 usage 缺失时按保守估算结算（1.23.34 合并修复），
                // 主会话保持 0。账本按成员记账（含重试累加），卡片进度照旧。
                is AgentEvent.Usage -> {
                    onUsage?.invoke(event.promptTokens, event.completionTokens)
                    if (teamId != null && event.tokens > 0) {
                        update(runId) {
                            it.copy(
                                budgetUsedTokens = it.budgetUsedTokens + event.tokens
                            )
                        }
                    }
                }
                else -> Unit
            }
        }

        /** 节流期间缓冲里可能还有没推送的尾巴：收尾前把全文刷进卡片。 */
        fun flushText() {
            if (pendingText.isNotEmpty()) {
                update(runId) { it.copy(text = pendingText.toString()) }
            }
        }

        /** 取消/失败路径用的半截正文（mini-checkpoint）。 */
        fun partialText(): StringBuilder = pendingText
    }

    /**
     * 成功路径收尾：取结论正文、拼步骤清单、把卡片刷成 [SubAgentState.DONE] 或
     * [SubAgentState.BUDGET_STOPPED]，并返回给父代理的结构化结果。
     *
     * 从 `runInternal` 尾部整块搬出，判定顺序与拼接格式逐字未变。
     */
    private suspend fun finalizeRun(
        runId: Long,
        store: ChatStore,
        progress: RunProgressTracker,
        stopReason: String?,
        /** 本次 run 落库的子代理会话 id（1.23.108）；内存版为 null。 */
        subAgentSessionId: Long? = null
    ): InternalRunResult {
        val finalMessage = store.messageDao.findById(progress.lastAssistantId)
        val conclusion = finalMessage?.content
            ?.takeIf { it.isNotBlank() }
            ?: "(子代理没有产出结论)"
        val attachments = decodeAttachments(finalMessage?.attachmentsJson)
        val steps = store.recordedToolCalls()
        val stepsText = if (steps.isEmpty()) {
            ""
        } else {
            steps.mapIndexed { index, call ->
                val target = summarizeToolCallTarget(call.argsJson)
                val targetPart = if (target.isEmpty()) "" else " ($target)"
                "${index + 1}. ${call.name}$targetPart ${if (call.ok) "✓" else "✗"} ${call.elapsedMs}ms"
            }.joinToString("\n", prefix = stepsHeader(steps.size))
        }
        updateRun(runId) {
            it.copy(
                state = if (stopReason != null) SubAgentState.BUDGET_STOPPED else SubAgentState.DONE,
                conclusion = conclusion
            )
        }
        return InternalRunResult(
            text = conclusion + stepsText,
            steps = steps.size,
            budgetStopped = stopReason != null,
            stopReason = stopReason,
            subAgentSessionId = subAgentSessionId,
            attachments = attachments
        )
    }

    /**
     * 子代理实际运行设置：继承父权限、剔除只属于主会话任务的工具（`task` / `recall_history`）、
     * 套用子代理轮次上限。
     *
     * `runWithSteps` 已统一解析角色模型 / subAgentModel 与供应商槽位，这里只叠加运行权限。
     */
    internal fun childSettingsFor(settings: AppSettings): AppSettings {
        val subAgentTools = decodeToolSet(settings.subAgentTools) ?: settings.enabledTools
        val basePrompt = settings.systemPrompt.trim()
        val effectivePrompt = when {
            basePrompt.contains(SUBAGENT_DELIVERY_CONTRACT_TAG) -> basePrompt
            basePrompt.isEmpty() -> SUBAGENT_DELIVERY_CONTRACT
            else -> "$basePrompt\n\n$SUBAGENT_DELIVERY_CONTRACT"
        }
        return settings.copy(
            systemPrompt = effectivePrompt,
            // 继承父权限：ASK 档下子代理内需确认的工具会被自动拒绝（见 AgentRunner.autoDenyConfirmation）
            toolPermission = settings.toolPermission,
            // 任务状态机（task）与历史检索（recall_history）只属于主会话任务：
            // 子代理的任务上下文来自父代理派单文本，不应维护/翻找父会话的任务状态
            enabledTools = (subAgentTools.filterNot { it == "spawn_agent" || it == "run_team" } - setOf("task", "recall_history")).toSet(),
            maxToolRounds = settings.subAgentMaxRounds.takeIf { it > 0 } ?: settings.maxToolRounds,
            autoMemory = false
        )
    }

    /**
     * 子代理会话的标题文案（1.23.108）。
     *
     * 走 [texts] 注入而非写死中文：持久化后这条标题会出现在工具调用记录页的
     * 会话下拉里，属用户可见文案，英文界面下不该显示中文。
     */
    private fun subAgentSessionTitle(): String = texts.subAgentSessionTitle()

    /**
     * 判断 `resume` 指向的会话能否作为续跑目标（1.23.108，批次 B-3）。
     *
     * 能续跑必须同时满足三条，缺一不可：
     *
     * 1. **store 是持久版**——内存版是每次新建的空 store，目标会话不在其中，
     *    复用只会得到一个空壳会话（消息全丢），必须退回新建。
     * 2. **目标会话真实存在**——不存在时 `AgentRunner` 里 `findById` 拿到 null，
     *    后续 `persistUserTurn` / `touch` 会往一张不存在的会话上写；`messages` 表虽有
     *    `ON DELETE CASCADE`，但 Room 默认不强制外键，孤儿消息会静默留下。
     * 3. **目标必须是子代理会话**——**这是防数据污染的关键**：`resume` 的值来自模型
     *    自由生成，若它随手填了用户主会话的 id，整段子代理消息就会被追加进
     *    用户的主会话里。宁可不续跑，也不能写进别人的会话。
     *
     * 返回目标 id（可续跑）或 null（须新建）。独立成函数是为了能单测——
     * 这段逻辑一旦写错就是数据污染，不能只靠人工验收。
     */
    internal suspend fun resolvableResumeTarget(
        store: ChatStore,
        resumeSessionId: Long?
    ): Long? {
        if (resumeSessionId == null || resumeSessionId <= 0) return null
        if (store !is PersistentChatStore) return null
        val target = store.sessionDao.findById(resumeSessionId) ?: return null
        return target.id.takeIf { target.kind == SESSION_KIND_SUBAGENT }
    }

    /** 装配跑子代理用的 [AgentRunner]：全部 DAO 来自本次 run 的 store，不落真实库。 */
    private fun buildChildRunner(store: ChatStore): AgentRunner = AgentRunner(
        store.sessionDao,
        store.messageDao,
        store.toolCallDao,
        registryProvider(),
        tokenStatDao,
        texts = texts,
        clientFactory = clientFactory,
        settingsClientFactory = settingsClientFactory,
        modelCapabilitiesRefresh = modelCapabilitiesRefresh,
        // 子 run 继承父 run 的检索配置快照；父无作用域（定时任务直调）时用默认配置
        recallConfigProvider = { currentRunRecallConfigOr { MemoryRecallConfig() } }
    )


    private suspend fun runInternal(
        task: String,
        settings: AppSettings,
        memories: List<String>,
        role: SubAgentRole? = null,
        teamId: Long? = null,
        budgetSignal: (() -> Boolean)? = null,
        runLimits: RunLimits? = null,
        onUsage: ((promptTokens: Int, completionTokens: Int) -> Unit)? = null,
        /** 续跑的既有会话 id（1.23.108，批次 B-3）；null = 新开会话。 */
        resumeSessionId: Long? = null
    ): InternalRunResult {
        val runId = seq.incrementAndGet()
        // 预算硬停回执（1.23.39）：成员被团队预算拦下时不发请求，
        // 状态必须落到 BUDGET_STOPPED，而不是正常的 DONE。
        val budgetStopRef = AtomicReference<String?>(null)
        val effectiveLimits = runLimits?.copy(onBudgetStop = { reason ->
            budgetStopRef.set(reason)
            runLimits.onBudgetStop?.invoke(reason)
        })

        // 派发这条子代理的消息 id（由 ToolExecutionEngine 在执行工具时放进协程上下文）。
        // 拿不到就是 null：卡片退回列表尾部的旧渲染，不会因为缺归属而消失。
        val ownerMessageId = currentCoroutineContext()[SubAgentOwner]?.messageId
        // 这次 run 所属的会话：多会话并行时全进程只有一个 run 列表，卡片必须带上会话归属，
        // 否则会话 A 的界面会画出会话 B 的子代理卡片。取不到（无 run 作用域/单测直跑）就是 null。
        val runSessionId = currentRunSessionId()
        // 父会话的助手归属（P1）：子代理与父会话共用同一 personaId，记忆/定时任务写入不因
        // 途中切助手而串池。非 run 上下文（单测直调）为 null → AgentRunner 侧回退全局值。
        val parentPersonaId = currentRunPersonaId()
        val parentWorkspace = currentRunWorkspace()
        // 保留仍在运行的 + 最近若干条已结束的（用户可能还要看上一个子代理的结论），更老的丢弃
        _runs.update { current ->
            current.filter { it.state == SubAgentState.RUNNING } +
                current.filter { it.state != SubAgentState.RUNNING }.takeLast(KEEP_FINISHED_RUNS) +
                SubAgentRun(
                    id = runId,
                    task = task,
                    state = SubAgentState.RUNNING,
                    round = 0,
                    steps = emptyList(),
                    text = "",
                    conclusion = null,
                    role = role?.id,
                    teamId = teamId,
                    ownerMessageId = ownerMessageId,
                    sessionId = runSessionId
                )
        }
        // 流式文本的本地累加缓冲：避免每 token 都 copy 整个 SubAgentRun。
        // 必须是本 run 的局部变量——多子代理并发时共享缓冲会互相串台。
        val progress = RunProgressTracker(runId) { id, transform -> updateRun(id, transform) }
        // 登记可被用户终止的句柄：外层的取消（主代理被停）会连带取消这条 job，
        // 用户点「终止」也走同一条路，两种取消在后续 catch 里同构处理。
        runJobs[runId] = currentCoroutineContext().job
        // 声明在 try 外：取消路径（catch CancellationException）也要读它做 mini-checkpoint
        //
        // 1.23.108（批次 B-2）：有工厂就落库，没有就退回内存版（默认，行为不变）。
        // 持久版构造时还没有会话 id——先建会话拿到 id，再 bind() 回去。
        var store: ChatStore = InMemoryChatStore()
        var persistentSessionId: Long? = null
        try {
            store = chatStoreFactory?.invoke(null) ?: InMemoryChatStore()
            val runner = buildChildRunner(store)
            val childSettings = childSettingsFor(settings)
            // 1.23.108（批次 B-3）：续跑时复用既有会话，不再新建。
            // 三道闸门见 [resolvableResumeTarget]；这里只按结果分派。
            val resumeTarget = resolvableResumeTarget(store, resumeSessionId)
            val sessionId = if (resumeTarget != null) {
                resumeTarget
            } else {
                val now = System.currentTimeMillis()
                store.sessionDao.insert(
                    SessionEntity(
                        title = subAgentSessionTitle(),
                        // 落库后创建时间必须是真实时间：内存版传 0 无所谓（永不落库），
                        // 持久版传 0 会让会话在工具调用记录页显示成 1970 年。
                        createdAt = now,
                        updatedAt = now,
                        // 1.23.108（DB v37）：标记为子代理会话，抽屉查询据此过滤，
                        // 否则用户会在自己的会话列表里看到这些运行记录。
                        kind = SESSION_KIND_SUBAGENT,
                        // 1.23.108（DB v38）：记下父会话归属，父会话被删时据此连带清理
                        // （ChatRepository.deleteSession）。`kind` 只能说「这是子代理会话」，
                        // 说不出属于哪次对话——没有这一列，删父会话就会留下永远清不掉的
                        // 隐形行。取不到（单测直跑/无 run 作用域）就是 null，行为同历史。
                        parentSessionId = runSessionId,
                        personaId = parentPersonaId ?: -1L
                    )
                )
            }
            // 持久版此时才知道自己的会话 id；内存版无需绑定（它恒为单会话）。
            (store as? PersistentChatStore)?.bind(sessionId)
            if (store is PersistentChatStore) persistentSessionId = sessionId
            runner.run(
                sessionId,
                task,
                childSettings,
                childSettings.systemPrompt,
                memories = memories,
                autoDenyConfirmation = true,
                // 软预算而非硬超时：到点后让子代理用已有信息收尾出结论，
                // 已烧的 token 不至于白费（外层也不再套 withTimeout，见 SpawnAgentTool.timeoutMs）。
                wrapUpAfterMs = WRAP_UP_AFTER_MS,
                wrapUpSignal = budgetSignal,
                outputLanguageInstruction = outputLanguageInstruction(),
                runLimits = effectiveLimits,
                // 与父会话同一助手（P1）：子代理 run 内的 RunScope.personaId 不取自全局。
                personaId = parentPersonaId,
                // 与父会话同一工作区：子代理沿用父 run 冻结的工作区，不因途中切全局工作区而串目录。
                workspace = parentWorkspace
            ).collect { event -> progress.onEvent(event, onUsage, teamId) }

            progress.errorMessage?.let { message ->
                // 已按失败收尾，不再当成成功结论回给父代理，但保留实际已执行的工具步数
                return InternalRunResult(message, steps = store.recordedToolCallsNow().size, failed = true, subAgentSessionId = sessionId.takeIf { store is PersistentChatStore })
            }

            // 节流期间缓冲里可能还有没推送的尾巴：收尾前把全文刷进卡片
            progress.flushText()

            return finalizeRun(
                runId, store, progress, budgetStopRef.get(),
                subAgentSessionId = sessionId.takeIf { store is PersistentChatStore }
            )
        } catch (e: CancellationException) {
            // 取消不是「子代理失败」：状态单列为 CANCELED，然后原样抛出，
            // 否则上层取消后这里还会继续跑，卡片也会把用户主动中断显示成红字失败。
            // P1（RC6）：把已完成的步骤摘要挂到卡片上，父代理/用户能看到「做到哪了」。
            updateRun(runId) { run ->
                run.copy(
                    state = SubAgentState.CANCELED,
                    conclusion = null,
                    text = miniCheckpointText(store, progress.partialText())
                        .let { if (it != null) run.text + "\n\n" + it else run.text }
                )
            }
            throw e
        } catch (e: Exception) {
            val message = "子代理执行失败：${e.message ?: e::class.simpleName}"
            updateRun(runId) { it.copy(state = SubAgentState.ERROR, conclusion = message) }
            return InternalRunResult(message, steps = store.recordedToolCallsNow().size, failed = true, subAgentSessionId = persistentSessionId)
        } finally {
            // 无论成功/失败/取消都要摘掉句柄：否则表会随会话变长无界增长，
            // 且已结束的 run 还能被「终止」按钮点到（点了会静默无效）。
            runJobs.remove(runId)
            // 1.23.108（批次 B-4）：顺手回收过老的子代理会话。
            // 放 finally 里是因为「跑完一条就多一条」，任何结局都该触发；
            // pruner 自身吞掉所有异常，不会让这里抛出而盖掉上面的正常返回。
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { sessionPruner?.prune() }
        }
    }

    private fun updateRun(id: Long, transform: (SubAgentRun) -> SubAgentRun) {
        _runs.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    /**
     * 用户主动终止某个子代理（1.19.3）。返回是否真的取消了在跑的 run。
     *
     * 取消信号直接打到该 run 的协程上：`runInternal` 里的 catch 会把它记成
     * [SubAgentState.CANCELED]（不是失败），因此主代理拿到的是「被用户终止」
     * 这一事实，而不是一条红字异常。
     */
    fun kill(runId: Long): Boolean {
        val job = runJobs.remove(runId) ?: return false
        job.cancel()
        return true
    }

    /** 当前是否可以终止（界面据它决定按钮是否置灰）。 */
    fun canKill(runId: Long): Boolean = runJobs.containsKey(runId)

    companion object {
        /** 新任务起跑时最多保留多少条已结束的子代理记录（供界面回看上一个结论）。 */
        const val KEEP_FINISHED_RUNS = 5

        /**
         * 子代理软预算（毫秒）：超过后不再让模型继续调用工具，而是注入收尾指令，
         * 让它用已收集到的信息产出结论。0 = 不按墙钟收尾（默认），
         * 只由 token 预算与轮次上限约束；原先的 600s 会在长审计任务里误伤。
         */
        const val WRAP_UP_AFTER_MS = 0L

        /**
         * 子代理被取消时的「已做摘要」：从内存 store 里取已记录的工具调用 + 半截正文。
         * null = 无可摘要内容（还没来得及调工具也没吐字）。
         */
        private fun miniCheckpointText(store: ChatStore, pendingText: StringBuilder): String? {
            val calls = store.recordedToolCallsNow()
            val partial = pendingText.toString().trim().take(200)
            if (calls.isEmpty() && partial.isEmpty()) return null
            return buildString {
                append("—— 子代理被终止时的进度 ——\n")
                if (calls.isNotEmpty()) {
                    append("已完成 ").append(calls.size).append(" 步：")
                    calls.takeLast(8).forEach { call ->
                        append("\n- ").append(call.name).append(if (call.ok) " ✓" else " ✗")
                    }
                    append('\n')
                }
                if (partial.isNotEmpty()) append("结论片段：").append(partial)
            }
        }

        /**
         * 步骤清单的标题行。
         *
         * 步数现在由 `InternalRunResult` 结构化传递，消费者不再解析这段文本，
         * 但这行仍拼进给主代理的结论里，格式保持原样。
         */
        private fun stepsHeader(count: Int): String = "\n\n—— 子代理步骤（$count）——\n"

        internal const val SUBAGENT_DELIVERY_CONTRACT_TAG = "[子代理交付要求]"

        internal const val SUBAGENT_DELIVERY_CONTRACT =
            "$SUBAGENT_DELIVERY_CONTRACT_TAG\n" +
                "你是被主会话派发执行子任务的代理。最终回复必须完整、自包含，让主会话无需重复查证即可直接采信：\n" +
                "1. 给出明确结论及支撑该结论的关键证据（具体文件路径/行号、命令或查询结果、关键数值与原文要点），不要只写一句笼统摘要；\n" +
                "2. 如实列出已核实项、未核实项以及遇到的错误或限制，不得省略或编造。"

        private const val STEP_TARGET_MAX_CHARS = 60
        private val STEP_TARGET_NEWLINE_REGEX = Regex("[\r\n\t]+")
        private val STEP_TARGET_SPACES_REGEX = Regex(" {2,}")

        private val STEP_TARGET_KEYS = listOf(
            "path", "file", "file_path", "filepath", "dir", "directory",
            "url", "uri", "query", "pattern", "command", "cmd", "task", "title", "name", "action"
        )

        /**
         * 从工具调用参数 JSON 中提取可读目标摘要（仅限白名单键，避免泄露密钥/正文大段内容），
         * 让主会话一眼看到子代理实际读了哪些文件、查了什么词或跑了什么命令。
         */
        internal fun summarizeToolCallTarget(argsJson: String): String {
            if (argsJson.isBlank()) return ""
            val obj = runCatching { Json.parseToJsonElement(argsJson) as? JsonObject }.getOrNull()
                ?: return ""
            for (key in STEP_TARGET_KEYS) {
                val raw = (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()
                if (!raw.isNullOrEmpty()) {
                    val sanitized = raw
                        .replace(STEP_TARGET_NEWLINE_REGEX, " ")
                        .replace(STEP_TARGET_SPACES_REGEX, " ")
                        .trim()
                    if (sanitized.isEmpty()) continue
                    if (sanitized.length <= STEP_TARGET_MAX_CHARS) return sanitized
                    var cut = STEP_TARGET_MAX_CHARS - 1
                    if (cut > 0 && Character.isHighSurrogate(sanitized[cut - 1])) {
                        cut -= 1
                    }
                    return sanitized.substring(0, cut) + "…"
                }
            }
            return ""
        }
    }
}

/**
 * 支持运行时动态调整上限的协程并发闸门（0 表示不限并发）。
 * 上限调高时立即唤醒排队中的等待者；上限调低时不中断在途任务，仅阻塞新任务直到在途数回落。
 */
internal class DynamicConcurrencyGate {
    private val lock = Any()
    private var active = 0
    private val waiters = ArrayDeque<kotlinx.coroutines.CompletableDeferred<Unit>>()

    suspend fun <T> withPermit(limitProvider: () -> Int, block: suspend () -> T): T {
        acquire(limitProvider)
        try {
            return block()
        } finally {
            release(limitProvider)
        }
    }

    fun onLimitChanged(limitProvider: () -> Int) {
        val toWake = mutableListOf<kotlinx.coroutines.CompletableDeferred<Unit>>()
        synchronized(lock) {
            drainWaitersLocked(limitProvider, toWake)
        }
        toWake.forEach { it.complete(Unit) }
    }

    private suspend fun acquire(limitProvider: () -> Int) {
        val waiter: kotlinx.coroutines.CompletableDeferred<Unit>? = synchronized(lock) {
            val limit = limitProvider()
            if (waiters.isEmpty() && (limit <= 0 || active < limit)) {
                active++
                null
            } else {
                kotlinx.coroutines.CompletableDeferred<Unit>().also { waiters.addLast(it) }
            }
        }
        if (waiter == null) return
        try {
            waiter.await()
        } catch (e: Throwable) {
            val alreadyGranted = synchronized(lock) { !waiters.remove(waiter) }
            if (alreadyGranted) {
                release(limitProvider)
            }
            throw e
        }
    }

    private fun release(limitProvider: () -> Int) {
        val toWake = mutableListOf<kotlinx.coroutines.CompletableDeferred<Unit>>()
        synchronized(lock) {
            if (active > 0) active--
            drainWaitersLocked(limitProvider, toWake)
        }
        toWake.forEach { it.complete(Unit) }
    }

    private fun drainWaitersLocked(
        limitProvider: () -> Int,
        toWake: MutableList<kotlinx.coroutines.CompletableDeferred<Unit>>
    ) {
        val limit = limitProvider()
        val wakeCount = if (limit <= 0) waiters.size else (limit - active).coerceAtLeast(0)
        repeat(wakeCount) {
            val w = waiters.removeFirstOrNull() ?: return@repeat
            active++
            toWake.add(w)
        }
    }
}
