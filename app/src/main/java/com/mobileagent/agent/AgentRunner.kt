package com.mobileagent.agent

import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.data.task.TaskSnapshots
import com.mobileagent.data.task.TaskCheckpointCollector
import com.mobileagent.data.task.TaskSnapshot
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.TASK_INTERRUPTED
import com.mobileagent.model.TASK_FAILED
import com.mobileagent.model.decodeAttachments
import com.mobileagent.model.encodeAttachments
import com.mobileagent.model.normalizeToolSchema
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_INTERRUPTED
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.STATUS_STREAMING
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.model.replayReasoningFor
import com.mobileagent.model.SessionOverride
import com.mobileagent.model.runOverride
import com.mobileagent.net.AnthropicStreamAccumulator
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.ApiKeyPoolClient
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireTool
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.sanitizedSnapshot
import com.mobileagent.net.RequestTracer
import com.mobileagent.net.classifyRequestError
import com.mobileagent.net.sanitizeEndpoint
import com.mobileagent.net.sanitizeTraceText
import com.mobileagent.util.AppLog
import com.mobileagent.util.runCatchingCancellable
import com.mobileagent.util.WireJson
import com.mobileagent.util.parseHeaders
import com.mobileagent.util.humanizeError
import com.mobileagent.net.reasoningEffortFor
import com.mobileagent.net.resolveReasoningEffort
import com.mobileagent.net.resolveModelCapabilities
import com.mobileagent.net.supportsImageInput
import com.mobileagent.net.requiresReasoningReplay
import com.mobileagent.net.shouldStripParams
import com.mobileagent.net.supportsTemperature
import com.mobileagent.net.decodeWireToolCalls
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import java.io.IOException
import kotlinx.serialization.json.jsonObject

class AgentRunner(
    private val sessionDao: SessionDao,
    private val messageDao: MessageDao,
    private val toolCallDao: ToolCallDao,
    private val toolRegistry: ToolRegistry,
    private val tokenStatDao: TokenStatDao,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * 取「最近一次被中断的任务」快照：新会话（历史不超过 1 条）发起对话时自动注入，
     * 让模型知道用户想接着哪件事做。为空表示不自动注入（子代理、单测）。
     */
    private val latestInterruptedTask: (suspend () -> TaskSnapshot?)? = null,
    /**
     * 用户可见的落库文案（跟随界面语言）。默认历史写死的中文，
     * 生产路径由 [com.mobileagent.ServiceLocator] 注入资源文案。
     */
    private val texts: AgentTexts = AgentTexts.Default,
    private val clientFactory: (baseUrl: String, apiKey: String, apiPath: String, headers: Map<String, String>) -> OpenAiClient =
        { baseUrl, apiKey, apiPath, headers -> OpenAiClient(baseUrl, apiKey, apiPath, headers) },
    /**
     * 浏览器站点放行短路（1.21.29）：该工具在当前站点已放行时返回 true，跳过确认浮层。
     * 注入成函数而不是直接依赖 BrowserEngine，AgentRunner 保持纯 JVM，单测不用起 WebView。
     */
    private val browserSiteAllowed: (String) -> Boolean = { false },
    /**
     * 任务状态 DAO（1.21.34，RC1/RC6）：null = 不启用任务状态层（子代理/单测默认关）。
     * 生产路径由 ServiceLocator 注入；TaskTool/recall_history 的会话绑定也走这里。
     */
    private val taskStateDaoOrNull: com.mobileagent.data.db.TaskStateDao? = null,
    /**
     * 每轮记忆重召回（1.21.34 P1，RC4）：传入则从第 2 轮起按最近上下文重新检索长期记忆，
     * 追加到首轮注入结果之后（调用方负责去重与预算）。null = 不启用（子代理/单测）。
     *
     * 1.21.41（P2-8）：第二参 sessionId 由 Runner 显式传入——原实现由持有方从进程级单槽取
     * 「最近一次 run 的记忆」，并发两个会话时后启动的会覆盖前一个，去重基线错位。
     */
    private val memoryRecallProvider: (suspend (String, Long) -> List<String>)? = null,
    /**
     * 记忆检索配置（1.23.79）：run 启动时读一次，存进 [RunScope.recallConfig]。
     *
     * 注入成 provider 而不是直接依赖 SettingsStore：AgentRunner 保持纯 JVM 可单测；
     * null = 不启用（子代理/单测），[RunScope.recallConfig] 留空，取用方回退实时 prefs。
     */
    private val recallConfigProvider: (suspend () -> com.mobileagent.data.repo.MemoryRecallConfig)? = null,
    /** 主会话生产路径提供 Room 实例，使工具调用记录与结果消息在同一事务内落库。 */
    private val database: AgentDatabase? = null,
    /** 以完整设置快照构造客户端，保留 providerId（同一 Base URL 可能对应多家供应商）。 */
    private val settingsClientFactory: ((AppSettings) -> OpenAiClient)? = null,
    /** 首次使用或缓存失效时异步补齐模型能力；测试默认不触发网络请求。 */
    private val modelCapabilitiesRefresh: ((List<AppSettings>) -> Unit)? = null,
    /** 是否启用第 2 轮起的记忆重召回；关闭后同一 run 内仅保留首轮记忆以稳住前缀缓存。 */
    private val enableMidRunMemoryRecall: Boolean = true
) {

    /**
     * 上下文压缩。声明为 `internal var` 而非 `private val` 的唯一原因是**可测性**：
     * golden 回放需要在不发真实网络请求的前提下让摘要路径走通（见 AgentRunnerGoldenTest）。
     * 生产路径没有任何地方赋值，行为与 `private val` 完全一致。
     */
    internal var summaryManager: SummaryManager = SummaryManager(clientFactory, settingsClientFactory)

    /** 任务规划旁路（P2-7②）：建档后替模型把任务拆成步骤；失败静默，不影响主流程。同上，仅测试可替换。 */
    internal var taskPlanner: TaskPlanner = TaskPlanner(clientFactory, settingsClientFactory)

    fun run(
        sessionId: Long,
        userText: String,
        settings: AppSettings,
        personaPrompt: String?,
        attachments: List<Attachment> = emptyList(),
        memories: List<String> = emptyList(),
        /** 子代理等无界面场景：需要确认的工具直接拒绝（否则会永远等不到答复）。 */
        autoDenyConfirmation: Boolean = false,
        /**
         * 显式带入的未完成任务上下文（分享入口「带到当前会话」）。
         * 为空时，新会话（历史不超过 1 条）会尝试自动注入最近一次中断的任务。
         */
        carryOver: TaskSnapshot? = null,
        /**
         * 子代理等后台长任务的软预算（毫秒）：超过后不再套外层超时刀，
         * 而是给模型注入一条「立即收尾」指令，让它用已有信息产出结论。
         * null = 不设预算（普通对话由用户自己喊停）。
         */
        wrapUpAfterMs: Long? = null,
        /**
         * 已渲染好的「输出语言」指令（见 [OutputLanguage]）。由调用方传入而不是 Runner
         * 自己读 Context：Runner 是纯 JVM 可测的类，拿 Context 会把单测拖进 Robolectric。
         * null = 不注入（保持旧行为）。
         */
        outputLanguageInstruction: String? = null,
        /**
         * 运行中预算信号（1.21.23）：每轮开始前问一次，true = 预算已用掉约 80%。
         * 与 [wrapUpAfterMs] 互补——那个按墙钟时间，这个按 token 消耗。
         * 只注入一次：每轮都塞一条会把模型反复打断，反而更难出结论。
         *
         * 1.21.43：主会话不再传此参数（上下文由 [ContextTrimCoordinator] 裁剪压缩兜底，
         * 不需要让模型知道「预算余量」）；仅团队场景按成员预算使用。
         */
        wrapUpSignal: (() -> Boolean)? = null,
        /**
         * 落库用的用户原文（引用回复）：引用前缀只属于本轮请求，不该写进历史。
         * 默认 = [userText]，旧调用方行为不变。
         */
        storedText: String = userText,
        /**
         * 子任务执行预算（1.23.34，3.5）：团队场景由 SubAgentRunner 注入。
         * null = 不限（主会话与独立 spawn 的旧行为不变）。
         */
        runLimits: RunLimits? = null,
        /**
         * 本次 run 的助手 id（P1）：进 [RunScope]，让 memory / schedule 等工具在 run 内
         * 一律按启动时的助手归属写入，而不是实时读全局 activePersonaId（途中切助手即串）。
         * null = 未知（定时任务、插件桥、单测直调），工具回退全局值，与旧行为一致。
         */
        personaId: Long? = null,
        /**
         * run 启动瞬间的**全局**设置原样（P2②）：进 [RunScope.globalSettingsAtStart]，
         * 作为图像/翻译/OCR 三个角色工具的「供应商槽基准」。
         *
         * 与 [settings] 严格区分：settings 是「本轮请求实际生效的设置」（全局 + 会话覆盖 +
         * persona 合并 + run 覆盖），这里是**未经任何叠加的全局值**。两者不互换——用 settings
         * 当槽基准会让会话覆盖的模型把角色工具的供应商一起带偏；用全局值当 settings 则会丢
         * 掉会话覆盖。
         *
         * 调用方必须传「入队/发送时刻捕获并冻结」的那份（ChatViewModel 的 baseSettings），
         * 不得在 run 内回读 `_state.value.settings`，否则运行中改全局会让本轮图像供应商漂移。
         * null = 未知（子代理、定时任务、插件桥、单测直调），工具回退各自注入的闭包兜底。
         */
        globalSettings: AppSettings? = null,
        /**
         * 本轮相关技能的注入文本（1.23.97）：由调用方用 [SkillCatalog.renderRelevant]
         * 渲染好再传入，Runner 不依赖技能仓库（保持纯 JVM 可测，与
         * [outputLanguageInstruction] 同一模式）。
         *
         * 为什么不像技能目录那样拼进 personaPrompt：那段在系统提示**首段**，注释明确要求
         * 「跨轮逐字一致才能命中前缀缓存」（见 buildMessages）；而这里的内容按本轮输入筛选，
         * 每轮都不同，拼进去会让整段前缀缓存逐轮失效。它走的是与长期记忆同一条通道——
         * 历史之后、本轮用户提问之前的独立 system 消息。
         *
         * null / 空串 = 不注入（未启用技能、无命中、或子代理等场景）。
         */
        skillRelevantText: String? = null,
        /**
         * 路径触发规则（1.23.107）：技能在 frontmatter 声明 `paths:` 后，文件类工具触碰
         * 命中路径时自动把技能正文注入那次工具结果。
         *
         * 与 [skillRelevantText] 同一模式——Runner 不依赖技能仓库，规则由调用方
         * 从已启用技能里算好传进来，保持纯 JVM 可测。
         *
         * 空列表 = 不启用（未声明 paths 的技能、子代理、单测直调），此时
         * `decorators` 为空链，`decorateSafely` 直接返回原结果，零开销。
         */
        pathRules: List<PathRuleDecorator.PathRule> = emptyList(),
        /**
         * 工具执行期心跳（1.23.115）：长工具（run_team / spawn_agent / run_shell 等
         * `timeoutMs == null`）执行期间一条事件都不发，上层看门狗会按「无事件」误杀整条 run。
         * 这里按固定间隔回调一次，仅用于刷新存活时间戳，不产生事件。
         * 默认空实现＝不启用（子代理、定时任务、单测直调），旧行为不变。
         */
        onToolHeartbeat: () -> Unit = {},
        /** 本次 run 启动时冻结的工作区快照；null = 非会话/单测入口，工具回退全局工作区。 */
        workspace: com.mobileagent.data.workspace.Workspace? = null
    ): Flow<AgentEvent> = flow {
        require(settings.isConfigured) { "尚未配置 API Key 或 Base URL" }
        // 不阻塞首轮请求：缓存缺失时后台拉取 /models，后续轮次/会话自动采用新能力。
        // 刷新失败由协调器冷却重试，本轮继续使用用户手动值或保守预算。
        modelCapabilitiesRefresh?.invoke(requestModelSettings(settings))

        // 用户本轮消息落库与会话 touch 已抽到 persistUserTurn（WP-2.1 阶段 A）。
        val userTurn = messageStore.persistUserTurn(sessionId, attachments, storedText)
        val sessionApproved = userTurn.sessionApproved
        val now = userTurn.now
        val storedUserText = userTurn.storedUserText
        val userMessageId = userTurn.userMessageId

        val session = sessionDao.findById(sessionId)
        val initialContextSummary = session?.contextSummary
        val initialSummaryUpToId = session?.summaryUpToId
        // 会话绑定：task / recall_history 工具运行期经协程上下文读这个 scope（1.21.50）。
        // 原先是 ServiceLocator 的三个进程级单槽，并发两个会话会互相覆盖。
        // 注意：这里必须用初始 summaryUpToId（会话已有摘要边界），不能用装配后回写的值；
        // assemble() 内部压缩成功时会 runScope.updateSummary(cutId) 同步新边界，故 scope 必须先于装配构造。
        // personaId 与 settings 都取本次调用的实参（即调用方合并后的生效设置）：
        // settings 不在这里回读全局，否则会话覆盖的模型/供应商会在工具层丢失。
        val runScope = RunScope(
            sessionId,
            initialSummaryUpToId,
            personaId = personaId?.takeIf { it >= 0 },
            settings = settings,
            // 全局原样快照（P2②）：上面刚说 settings 是合并后的生效设置，这里刻意传另一份，
            // 别合并、别回读。角色工具的供应商槽以它为准，模型名仍取 settings。
            globalSettingsAtStart = globalSettings,
            // 记忆检索配置快照（1.23.79）：在 run 的挂起上下文里读一次，之后整轮不再读 prefs。
            // 这样跑到一半改 TopK / 配额 / 字符预算，不会改变本轮已启动 run 的检索口径。
            recallConfig = recallConfigProvider?.invoke(),
            currentUserText = userText,
            workspace = workspace
        )
        // 上下文装配段（WP-2.1 阶段 B）：历史还原 + ContextAssembly + carryOver 判定统一抽到 prepareContext。
        val prepared = prepareContext(
            sessionId = sessionId,
            userText = userText,
            storedUserText = storedUserText,
            userMessageId = userMessageId,
            settings = settings,
            personaPrompt = personaPrompt,
            outputLanguageInstruction = outputLanguageInstruction,
            memories = memories,
            carryOver = carryOver,
            initialContextSummary = initialContextSummary,
            initialSummaryUpToId = initialSummaryUpToId,
            runScope = runScope,
            skillRelevantText = skillRelevantText
        )
        val allHistory = prepared.allHistory
        // 1.23.118：可变——本轮内降级水位回写后要同步更新，否则同一 run 的下一轮
        // 会用旧摘要把刚写进库的水位冲掉。
        var contextSummary = prepared.contextSummary
        var summaryUpToId = prepared.summaryUpToId
        val wireHistory = prepared.wireHistory
        val client = prepared.client
        (client as? ApiKeyPoolClient)?.bindSession(sessionId)
        val replayReasoning = prepared.replayReasoning
        val systemPromptChars = prepared.systemPromptChars
        val ledgerSystemChars = prepared.ledgerSystemChars
        val toolSchemaCharsForBudget = prepared.toolSchemaCharsForBudget
        val budgetPlan = prepared.budgetPlan
        var toolSchemas = prepared.toolSchemas
        val activeLazyGroups = prepared.activeLazyGroups.let { java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { addAll(it) } }
        val lazySchemaLock = Any()
        val carryOverSnapshot = prepared.carryOverSnapshot

        // 上下文压缩失败提示（1.24.9）：重试一次仍失败 / 摘要校验不过时，历史只增不减，
        // 长会话会被顶爆，而用户看不到任何征兆。同一会话只提示一次（进程内去重，
        // 与 [budgetWarnedSessions] 同一理由：提醒一次就够，不往 prefs 加一次性标记）。
        // 注意：压缩失败后本轮仍会走 [ContextTrimCoordinator.trimHistory] 按预算裁掉
        // 最老的整条消息（降级为截断旧消息），但那是丢历史而非压摘要，用户需要知道。
        if (compressWarnedSessions.size >= MAX_WARNED_SESSIONS) compressWarnedSessions.clear()
        if (prepared.compressFailed && compressWarnedSessions.add(sessionId)) {
            messageDao.insert(
                MessageEntity(
                    sessionId = sessionId,
                    role = ROLE_ASSISTANT,
                    content = texts.contextCompressFailed(),
                    toolCallsJson = null,
                    toolCallId = null,
                    name = null,
                    model = settings.model,
                    status = STATUS_OK,
                    createdAt = clock()
                )
            )
            AppLog.error("compress", "压缩失败已向用户提示 session=$sessionId")
        }

        var lastAssistantMessageId = 0L
        // 本次 run 产出的附件累积快照：工具结果经 onToolResult 回灌后按 path 去重加入，
        // 最终写到助手消息自身的 attachmentsJson，使图片/视频像正常聊天发图一样直接显示。
        val runAttachments = mutableListOf<Attachment>()
        val runStartedAt = clock()

        // ---- 任务状态记忆（RC1）：本次 run 的任务建档与防空转状态 ----
        // 建档（目标推导 / 延续或新开 / 规划旁路）已抽到 TaskStateBootstrap（1.23.50），
        // 这里只取结果；循环内的 checkpoint 落库仍在下方原地。
        val taskBootstrap = TaskStateBootstrap(taskStateDaoOrNull, taskPlanner, clock)
            .bootstrap(userText, allHistory, sessionId, settings, texts)
        val taskSeed = taskBootstrap.taskSeed
        var taskState = taskBootstrap.taskState
        val taskStateDao = taskStateDaoOrNull
        val checkpointCollector = taskState?.let { TaskCheckpointCollector(it.goal) }
        val loopDetector = LoopDetector()
        val progressTracker = ProgressTracker()
        var lastCheckpointCallCount = 0
        var toolCallCounter = 0
        // 空转兜底计数（1.24.9）：无 tool_calls 且未完成时续推的次数，到 MAX_IDLE_NUDGES 后收尾。
        var idleNudgeCount = 0

        // 任务起点（1.21.12）：锚定对象从「本轮这条消息」上提到「这次任务的目标」。
        // 用户常用「好，开工」这类零信息确认语推进，本轮消息本身不含目标；照抄它等于把
        // 一句没有目标的话再说一遍（实测模型会去 recall_task 翻旧会话，白烧一轮工具调用）。
        // 1.21.34：锚点职能并入任务状态块（TaskStateBlock），taskSeed 仍用于建档与兜底。
        // 1.21.44：原 anchorInjected 一次性开关已删（见下方 anchorText 处说明）。
        // 方案 2：会话级 append-only 冻结记忆/技能基线，后续轮次只把新增差量追加在尾部。
        val resolvedContext = sessionContextPrefix.resolve(sessionId, memories, skillRelevantText)
        val stableMemories = resolvedContext.baseMemories
        val stableSkillText = resolvedContext.baseSkillText
        val deltaSkillText = resolvedContext.deltaSkillText
        // 每轮重召回的追加记忆（P1/RC4）：首轮 memories 固定保留；第 2 轮起用最近
        // user+assistant 文本再检一次，调用方去重，每轮最多追加 2 条防噪声与预算膨胀。
        var extraMemories: List<String> = resolvedContext.deltaMemories
        var midRunRecallDone = false
        // 本次任务内已下发过全文的只读键（read_file:path / search:path）。
        // 同一路径重复读不再把全文塞第二遍，历史里已有一份，模型照旧能看到。
        val readKeys = ReadCache()
        val injectedKeys: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
        // 前缀缓存观测（1.21.30 L0）：只记指标与「疑似破裂」信号，不改裁剪 / 压缩策略。
        val prefixCacheWatcher = PrefixCacheWatcher()

        // 收尾与止损阶段（1.23.50 从 run() 抽出）：三处软收尾注入、预算到顶判定、
        // 防空转强停/提醒的判定与去重状态都在 WrapUpStage 内，这里只负责落库与日志。
        val wrapUpStage = WrapUpStage(
            wrapUpAfterMs = wrapUpAfterMs,
            wrapUpSignal = wrapUpSignal,
            runLimits = runLimits,
            clock = clock,
            runStartedAt = runStartedAt,
            stallNudgeRounds = STALL_NUDGE_ROUNDS
        )
        // 子任务预算计量（1.23.34）：本次 run 的累计消耗，只增不减；重试/换模型同样累加。
        var runUsedTokens = 0
        var runOutputTokens = 0
        // 一轮预算账本（1.23.43 抽取）：预留在请求前、结算在请求后，规则本体见 BudgetLedger。
        val budgetLedger = BudgetLedger(texts, runLimits?.budgetGate, runLimits?.outputTokenBudget ?: 0)
        // 预算闸门（1.23.50 从 run() 抽出）：账本按 run 复用，闸门只在每轮开头问一次。
        val roundBudgetGate = RoundBudgetGate(
            warnedSessions = budgetWarnedSessions.also { if (it.size >= MAX_WARNED_SESSIONS) it.clear() },
            ledger = budgetLedger,
            stopSignal = runLimits?.stopSignal,
            todayUsage = { usageTracker.usedTodaySummary() },
            sessionUsage = { id -> usageTracker.usedTokensThisSession(id) }
        )

        var midRunCompactions = 0
        var lastCompactionRound = 0
        for (round in 1..roundLoopUpperBound(settings.maxToolRounds)) {
            emit(AgentEvent.Round(round, settings.maxToolRounds))

            // 循环内自动压缩（防熔断早停）：在连续退化接近 EXHAUSTION_BREAKER_THRESHOLD 前
            // 主动复用 ContextAssembly 压摘要并重建 wireHistory，随后清零退化计数继续执行。
            if (runScope.toolOutputExhaustionCounter.get() >= EXHAUSTION_BREAKER_THRESHOLD - 1 &&
                midRunCompactions < MAX_MID_RUN_COMPACTIONS &&
                round - lastCompactionRound >= 2
            ) {
                val rebuilt = runCatchingCancellable {
                    prepareContext(
                        sessionId = sessionId,
                        userText = userText,
                        storedUserText = storedUserText,
                        userMessageId = userMessageId,
                        settings = settings,
                        personaPrompt = personaPrompt,
                        outputLanguageInstruction = outputLanguageInstruction,
                        memories = memories,
                        carryOver = carryOver,
                        initialContextSummary = contextSummary,
                        initialSummaryUpToId = summaryUpToId,
                        runScope = runScope,
                        skillRelevantText = skillRelevantText
                    )
                }.getOrNull()
                midRunCompactions++
                lastCompactionRound = round
                val compactedRebuilt = rebuilt?.takeIf {
                    !it.compressFailed &&
                        (it.summaryUpToId != summaryUpToId || it.wireHistory.size < wireHistory.size)
                }
                if (compactedRebuilt != null) {
                    wireHistory.clear()
                    wireHistory.addAll(compactedRebuilt.wireHistory)
                    wireHistory.addAll(wrapUpStage.emittedNotices())
                    contextSummary = compactedRebuilt.contextSummary
                    summaryUpToId = compactedRebuilt.summaryUpToId
                    readKeys.clear()
                    runScope.toolOutputExhaustionCounter.set(0)
                    AppLog.info(
                        "agent",
                        "循环内自动压缩上下文完成（第 $midRunCompactions 次，round=$round），已重置熔断计数"
                    )
                } else {
                    AppLog.warn(
                        "agent",
                        "循环内自动压缩未生效（第 $midRunCompactions 次，round=$round，compressFailed=${rebuilt?.compressFailed}）"
                    )
                }
            }

            // 轮间刷新（1.24.7）：run 开头只取一次快照，模型上一轮用 task(plan/step/regoal)
            // 写进库的进度要在这里读回，否则下一轮 TaskStateBlock.render 与 checkpoint
            // 仍是旧计划 / 旧目标（表现为「步骤表被重置成旧计划」）。
            val freshDao = taskStateDao
            val currentTaskState = taskState
            if (freshDao != null && currentTaskState != null) {
                val fresh = runCatchingCancellable { freshDao.byId(currentTaskState.id) }.getOrNull()
                if (fresh != null) {
                    taskState = fresh
                    checkpointCollector?.syncGoal(fresh.goal)
                }
            }

            // ---- 本轮预算闸门（1.23.50 抽出到 RoundBudgetGate）----
            // 每日/会话/费用上限 → 子任务硬停信号 → 团队原子预留，三段顺序与抽出前一致。
            // 位置仍在「创建本轮 assistant 气泡」之前：超限时不该先插一条永远显示「…」的
            // streaming 消息再把它弃掉。
            val gate = enterBudgetGate(
                roundBudgetGate = roundBudgetGate,
                settings = settings,
                sessionId = sessionId,
                wireHistory = wireHistory,
                systemPromptChars = systemPromptChars,
                toolSchemaCharsForBudget = toolSchemaCharsForBudget,
                budgetPlan = budgetPlan,
                runOutputTokens = runOutputTokens,
                wrapUpStage = wrapUpStage,
                runUsedTokens = runUsedTokens,
                runLimits = runLimits
            )
            if (gate.stopNoticeId != null) {
                lastAssistantMessageId = gate.stopNoticeId
                break
            }
            val traceRequestId = gate.decision.traceRequestId
            val roundOutputCap = gate.decision.outputCap
            val budgetGate = runLimits?.budgetGate

            // 请求前准备（WP-2.1 从 run 提取）：占位消息落库 → 软收尾注入 → 任务锚点 →
            // RequestProgress → 每轮重召回。对 wireHistory 的 addAll 是原地副作用，顺序不变；
            // lastAssistantMessageId 与 extraMemories 的回写按返回值在这里完成。
            val prepared = prepareRequest(
                sessionId = sessionId,
                settings = settings,
                round = round,
                wireHistory = wireHistory,
                wrapUpStage = wrapUpStage,
                runOutputTokens = runOutputTokens,
                taskState = taskState,
                userText = userText,
                taskSeed = taskSeed,
                budgetLedger = budgetLedger,
                extraMemories = extraMemories,
                midRunRecallDone = midRunRecallDone,
                baseMemories = stableMemories
            )
            lastAssistantMessageId = prepared.assistantMessageId
            extraMemories = prepared.extraMemories
            midRunRecallDone = prepared.midRunRecallDone
            val assistantMessageId = prepared.assistantMessageId
            val anchorText = prepared.anchorText
            val progress = prepared.progress
            val outcome = try {
                roundExecutor.execute(
                    assistantMessageId = assistantMessageId,
                    requestStartedAt = clock(),
                    settings = settings,
                    wireHistory = wireHistory,
                    personaPrompt = personaPrompt,
                    memories = stableMemories,
                    contextSummary = contextSummary,
                    carryOverSnapshot = carryOverSnapshot,
                    userText = userText,
                    toolSchemas = toolSchemas,
                    client = client,
                    progress = progress,
                    emitDelta = { emit(AgentEvent.Delta(it)) },
                    emitEvent = { emit(it) },
                    outputLanguageInstruction = outputLanguageInstruction,
                    // 每轮计算出的任务状态块必须进入实际请求；否则历史裁剪移除原始 user
                    // 任务后，模型只能看到工具结果与长期记忆，长任务就会表现为「忘记任务」。
                    taskAnchorText = anchorText,
                    replayReasoning = replayReasoning,
                    traceRequestId = traceRequestId,
                    // 本轮输出硬上限（任务书 4）：原子预留批准额度 ∩ 成员输出预算 ∩ 模型能力。
                    // null = 主会话/不限预算旧行为（省略 max_tokens，服务端默认）。
                    maxOutputTokens = roundOutputCap,
                    // 本轮相关技能（1.23.97）：按输入筛选、每轮不同，故与记忆同通道注入。
                    skillRelevantText = stableSkillText,
                    sessionId = sessionId,
                    prefixCacheWatcher = prefixCacheWatcher,
                    extraMemories = extraMemories,
                    // 第 1 轮也统一放尾部，保护 [system, ..., history, user_1] 前缀（含 Anthropic 下不改写 user_1 content 数组）。
                    insertAnchorAtTail = true,
                    deltaSkillText = deltaSkillText,
                    // 超限降级的水位回写（1.23.118）：把丢弃位置记进会话摘要列（注释块形态，
                    // 不新增列/不迁移），下一轮装配按水位丢弃同一段历史。
                    onHistoryWatermark = { watermark ->
                        val merged = embedHistoryDegradeWatermark(contextSummary, watermark)
                        sessionDao.updateSummary(sessionId, merged, summaryUpToId)
                        // 同一 run 的后续轮次用同一份摘要，不能再用旧的把它冲掉。
                        contextSummary = merged
                    },
                    onHistoryDegraded = { degraded ->
                        wireHistory.clear()
                        wireHistory.addAll(degraded)
                    },
                    // 超限降档档位回写（1.23.118）：降到底仍超时，把本轮实际降到的最低档位
                    // 记进会话的 thinkingOverride。其它覆盖维度（供应商/模型/节奏/图像模型）
                    // 先从当前行原样读出再回写，避免这次更新把用户选的模型清掉。
                    onPersistDowngradedEffort = { effort ->
                        val level = thinkingLevelForWireEffort(effort)
                        if (level != null) {
                            val current = sessionDao.findById(sessionId)?.runOverride ?: SessionOverride.NONE
                            val next = current.merge(thinkingLevel = level)
                            sessionDao.updateRunOverrides(
                                id = sessionId,
                                providerId = next.providerId,
                                model = next.model,
                                thinking = next.thinkingLevel?.name,
                                perf = next.perfMode?.name,
                                imageModel = next.imageModel,
                                videoModel = next.videoModel
                            )
                            AppLog.info(
                                "request",
                                "budget: 降档档位已写入会话覆盖 thinking=${next.thinkingLevel?.name}（下一轮直接生效）"
                            )
                        }
                    }
                )
            } catch (e: Exception) {
                // 失败/取消结算（任务书 5.1）：区分「未发送」与「已发送但无可靠 usage」。
                // 已发送的尝试按保守估算入账，绝不当零消耗；未发送的释放全部预留。
                if (budgetLedger.reservationId != 0L) {
                    val inflightPrompt = when {
                        // 取消可能发生在请求已发出之后：按在途尝试的输入估算保守入账。
                        e is CancellationException -> progress.inflightPromptEstimate
                        // 网络类失败（含重试耗尽）：请求可能已到达服务端，保守入账。
                        e is IOException && !(e is ApiHttpException && e.statusCode in 400..499) ->
                            progress.inflightPromptEstimate
                        // 其余异常（构建/逻辑错误）视为未发送；已收到的流式正文仍须入账。
                        else -> 0
                    }
                    budgetLedger.settleAfterFailure(
                        promptTokens = progress.estimatedSpentPromptTokens + inflightPrompt,
                        completionTokens = progress.estimatedSpentCompletionTokens + progress.partialCompletionChars / 3,
                        traceRequestId = traceRequestId,
                        releaseReason = if (e is CancellationException) "cancelled" else "request_failed"
                    )
                }
                // 取消不是“请求失败”：原样抛出，否则会被记成错误并打乱结构化并发。
                // 但抛之前必须把这条 streaming 消息收尾——否则取消后气泡永远显示「…」，
                // 而且半截 streaming 消息还会在下一轮被回灌给模型。
                if (e is CancellationException) {
                    RequestTracer.recordFailed(traceRequestId, "cancelled")
                    withContext(NonCancellable) { messageStore.failAssistant(assistantMessageId, e, markCancelled = true, runAttachments = runAttachments) }
                    throw e
                }
                RequestTracer.recordFailed(traceRequestId, classifyRequestError(e), sanitizeTraceText(e.message))
                messageStore.failAssistant(assistantMessageId, e, runAttachments = runAttachments)
                usageTracker.recordTokenStat(settings, progress.usedModel, usage = null, retries = progress.attempt, ok = false, isWarmRound = round > 1)
                AppLog.error("agent", "对话请求最终失败：${humanizeError(e)}", e)
                emit(AgentEvent.Error(humanizeError(e)))
                return@flow
            }

            // 用量口径（1.23.34 合并修复）：Provider 返回 usage 时按真实值；团队预算场景
            // （budgetGate != null）下 usage 缺失不得按零消耗放行——按回灌历史与产出文本
            // 保守估算（2.5 字符/token），并记录估算来源。主会话无预算门时保持旧行为。
            // 最终预算闭环修复（任务书 5.1）：本轮内已发送但失败的尝试（网络中断/5xx）
            // 各自独立计量，保守估算累加进结算，不因重试成功而清空此前消耗。
            val settled = usageTracker.settleRoundUsage(
                outcome = outcome,
                progress = progress,
                budgetGate = budgetGate,
                wireHistory = wireHistory,
                systemPromptChars = systemPromptChars,
                toolSchemaCharsForBudget = toolSchemaCharsForBudget,
                budgetLedger = budgetLedger,
                settings = settings,
                assistantMessageId = assistantMessageId,
                prefixCacheWatcher = prefixCacheWatcher,
                runUsedTokens = runUsedTokens,
                runOutputTokens = runOutputTokens,
                traceRequestId = traceRequestId,
                emitUsage = { p, c -> emit(AgentEvent.Usage(p, c)) },
                sessionId = sessionId,
                isWarmRound = round > 1
            )
            runUsedTokens = settled.first
            runOutputTokens = settled.second

            // 无 tool_calls 时的收尾落库（WP-2.1 阶段 G）。1.24.9 起返回三态信号：
            // 中断态（熔断 / 上下文耗尽）不再当最终回答落库；空转先续推再收尾。
            when (persistFinalOutcome(
                assistantMessageId = assistantMessageId,
                outcome = outcome,
                settings = settings,
                runAttachments = runAttachments,
                interrupted = runScope.toolOutputExhaustionCounter.get() >= EXHAUSTION_BREAKER_THRESHOLD,
                idleNudgeCount = idleNudgeCount
            )) {
                FinalOutcomeSignal.CONTINUE_TOOLS -> Unit
                FinalOutcomeSignal.DONE -> break
                FinalOutcomeSignal.NUDGE_RETRY -> {
                    idleNudgeCount++
                    // 把模型刚说的计划与「直接调用工具」提醒塞回历史，下一轮续推。
                    wireHistory.add(
                        HistoryItem(
                            WireMessage(
                                role = ROLE_ASSISTANT,
                                content = outcome.content.takeIf { it.isNotBlank() }?.let { JsonPrimitive(it) }
                            )
                        )
                    )
                    wireHistory.add(
                        HistoryItem(WireMessage(role = ROLE_USER, content = JsonPrimitive(IDLE_NUDGE_NOTICE)))
                    )
                    continue
                }
            }

            // 轮次 / 工具调用 / 输出预算到顶的判定与「先给一次收尾机会」的宽限逻辑
            // 都在 WrapUpStage 内（1.23.50 抽出），这里只按结论落库或继续。
            when (handleBudgetStop(
                round = round,
                settings = settings,
                toolCallCounter = toolCallCounter,
                pendingToolCalls = outcome.toolCalls.size,
                runOutputTokens = runOutputTokens,
                wireHistory = wireHistory,
                wrapUpStage = wrapUpStage,
                taskState = taskState,
                taskStateDao = taskStateDao,
                checkpointCollector = checkpointCollector,
                runLimits = runLimits,
                assistantMessageId = assistantMessageId,
                runAttachments = runAttachments
            )) {
                BudgetStopSignal.NONE -> Unit
                BudgetStopSignal.CONTINUE -> continue
                BudgetStopSignal.BREAK -> break
            }

            messageStore.persistAssistantRound(assistantMessageId, outcome, runAttachments)

            wireHistory.add(
                HistoryItem(
                    WireMessage(
                        role = ROLE_ASSISTANT,
                        content = outcome.content.takeIf { it.isNotBlank() }?.let { JsonPrimitive(it) },
                        // 与上面自检铺垫那处同一口径：带 tool_calls 的 assistant 消息
                        // 在 DeepSeek / Kimi 思考模式下必须附回 reasoning_content，否则 400。
                        reasoningContent = if (replayReasoning) {
                            AnthropicStreamAccumulator.stripRedactedThinkingPlaceholder(outcome.reasoning)
                        } else null,
                        toolCalls = outcome.toolCalls
                    )
                )
            )

            // 工具执行与防空转评估（WP-2.1 从 run 提取）：工具执行 → 防空转三件套评估 →
            // checkpoint 周期落库 → 强停/提醒/硬停判定，全部在 runToolStage 内完成；
            // 两处跳转按返回值在这里执行，位置与抽出前逐行一致。
            val toolStage = runToolStage(
                settings = settings,
                outcome = outcome,
                assistantMessageId = assistantMessageId,
                sessionId = sessionId,
                runScope = runScope,
                wireHistory = wireHistory,
                sessionApproved = sessionApproved,
                autoDenyConfirmation = autoDenyConfirmation,
                readKeys = readKeys,
                injectedKeys = injectedKeys,
                userText = userText,
                systemPromptChars = ledgerSystemChars,
                activeLazyGroups = activeLazyGroups,
                replayReasoning = replayReasoning,
                round = round,
                toolCallCounter = toolCallCounter,
                lastCheckpointCallCount = lastCheckpointCallCount,
                lastAssistantMessageId = lastAssistantMessageId,
                runAttachments = runAttachments,
                taskState = taskState,
                taskStateDao = taskStateDao,
                checkpointCollector = checkpointCollector,
                loopDetector = loopDetector,
                progressTracker = progressTracker,
                wrapUpStage = wrapUpStage,
                pathRules = pathRules,
                onToolHeartbeat = onToolHeartbeat,
                onActivateLazyGroups = { newlyActivated ->
                    synchronized(lazySchemaLock) {
                        if (activeLazyGroups.addAll(newlyActivated)) {
                            toolSchemas = toolExecutionEngine.toolSchemas(
                                settings,
                                activeLazyGroups = activeLazyGroups.toSet(),
                                includeLazyActivator = true
                            )
                        }
                    }
                },
                onRefreshToolSchemas = {
                    synchronized(lazySchemaLock) {
                        toolSchemas = toolExecutionEngine.toolSchemas(
                            settings,
                            activeLazyGroups = activeLazyGroups.toSet(),
                            includeLazyActivator = true
                        )
                    }
                },
                emit = { emit(it) }
            )
            toolCallCounter = toolStage.toolCallCounter
            lastCheckpointCallCount = toolStage.lastCheckpointCallCount
            lastAssistantMessageId = toolStage.lastAssistantMessageId
            when (toolStage.signal) {
                ToolStageSignal.CONTINUE -> Unit
                // 工具阶段异常：日志与 Error 事件已在阶段内发出，结束本次 run
                // （不再 touch 会话、不再 emit Finished），与抽出前的 return@flow 一致。
                ToolStageSignal.END_FLOW -> return@flow
                // 防空转硬停：任务已标 FAILED、提示已落库，退出轮次循环。
                ToolStageSignal.BREAK -> break
            }
        }

        sessionDao.touch(sessionId, clock())
        emit(AgentEvent.Finished(lastAssistantMessageId))
    }

    /**
     * 无 tool_calls 收尾阶段的三态信号（1.24.9）。
     * 取代原来的 Boolean：中断态与空转态不能一律当「最终回答」break。
     */
    internal enum class FinalOutcomeSignal {
        /** 有 tool_calls，交给调用方执行工具（原 false）。 */
        CONTINUE_TOOLS,
        /** 确实结束（最终回答 / 空内容提示 / 中断态收尾）。 */
        DONE,
        /** 只说了计划没调工具（空转）：注入提醒后续推。 */
        NUDGE_RETRY
    }

    /**
     * 收尾预算停止阶段的跳转信号（WP-2.1 从 [run] 提取）。
     * [handleBudgetStop] 负责全部落库副作用，跳转（continue/break）交给调用方。
     */
    private enum class BudgetStopSignal { NONE, CONTINUE, BREAK }

    /**
     * 收尾预算停止判定与落库（WP-2.1 从 [run] 提取）。逐行搬自原 for 循环内
     * `when (wrapUpStage.budgetStop(...))` 的三个分支，副作用顺序与两个 `!!` 断言保留；
     * 原来的 `continue`/`break` 改由返回信号交给调用方，本方法体内不含跳转。
     */
    private suspend fun handleBudgetStop(
        round: Int,
        settings: AppSettings,
        toolCallCounter: Int,
        pendingToolCalls: Int,
        runOutputTokens: Int,
        wireHistory: MutableList<HistoryItem>,
        wrapUpStage: WrapUpStage,
        taskState: com.mobileagent.model.TaskStateEntity?,
        taskStateDao: com.mobileagent.data.db.TaskStateDao?,
        checkpointCollector: TaskCheckpointCollector?,
        runLimits: RunLimits?,
        assistantMessageId: Long,
        runAttachments: List<Attachment> = emptyList()
    ): BudgetStopSignal {
        return when (val stop = wrapUpStage.budgetStop(
            round = round,
            maxToolRounds = settings.maxToolRounds,
            toolCallCounter = toolCallCounter,
            pendingToolCalls = pendingToolCalls,
            runOutputTokens = runOutputTokens,
            hasTaskState = taskState != null
        )) {
            WrapUpStage.BudgetStop.None -> BudgetStopSignal.NONE
            is WrapUpStage.BudgetStop.AwaitConclusion -> {
                wireHistory.add(stop.notice)
                BudgetStopSignal.CONTINUE
            }
            is WrapUpStage.BudgetStop.Exhausted -> {
                checkpointCollector?.let { collector ->
                    val state = taskState
                    if (taskStateDao != null && state != null) {
                        val cp = collector.snapshot(round, clock())
                        // 字段级定向 UPDATE（1.24.6）：原 taskState!!.copy(...) 整行覆盖会把模型
                        // 轮内写进库的 planJson 打回 run 开头的旧快照。
                        taskStateDao.finishWithCheckpoint(state.id, TASK_INTERRUPTED, cp.encode(), clock())
                    }
                }
                val limitNotice = when (stop.reason) {
                    WrapUpStage.BudgetStop.Reason.OUTPUT ->
                        texts.outputBudgetExhausted(runLimits!!.outputTokenBudget)
                    WrapUpStage.BudgetStop.Reason.TOOL_CALL ->
                        texts.toolCallLimit(runLimits!!.maxToolCalls)
                    WrapUpStage.BudgetStop.Reason.ROUND -> texts.roundLimit(settings.maxToolRounds)
                }
                messageDao.findById(assistantMessageId)?.let {
                    messageDao.update(
                        it.copy(
                            content = limitNotice,
                            toolCallsJson = null,
                            status = STATUS_OK,
                            attachmentsJson = if (runAttachments.isNotEmpty()) encodeAttachments(runAttachments) else it.attachmentsJson
                        )
                    )
                }
                BudgetStopSignal.BREAK
            }
        }
    }

    /** 工具执行与防空转评估阶段的跳转信号（WP-2.1 从 [run] 提取）。 */
    private enum class ToolStageSignal {
        /** 本轮工具处理完毕，进入下一轮。 */
        CONTINUE,

        /** 工具阶段抛出非取消失败：已落日志并发出 Error 事件，调用方应结束整个 run。 */
        END_FLOW,

        /** 防空转硬停：提示已落库，调用方应退出轮次循环。 */
        BREAK
    }

    /** [runToolStage] 的产出：三个被原地改写的计数器回写值 + 跳转信号。 */
    private class ToolStageOutcome(
        val toolCallCounter: Int,
        val lastCheckpointCallCount: Int,
        val lastAssistantMessageId: Long,
        val signal: ToolStageSignal
    )

    /**
     * 工具执行与防空转评估阶段（WP-2.1 从 [run] 提取）。逐行搬自原 for 循环内
     * `try { executeToolCalls }` 到 `when (wrapUpStage.loopGuard(...))` 的整段：
     * 工具执行 → 防空转三件套评估 → checkpoint 周期落库 → 强停/提醒/硬停判定。
     *
     * 两处跳转改由返回值表达（原 `return@flow` → [ToolStageSignal.END_FLOW]，
     * 原 `break` → [ToolStageSignal.BREAK]），调用方按返回值执行跳转；
     * 副作用顺序、日志文案、落库条件与抽出前逐行一致，本方法体内不含任何跳转。
     */
    private suspend fun runToolStage(
        settings: AppSettings,
        outcome: RoundOutcome,
        assistantMessageId: Long,
        sessionId: Long,
        runScope: RunScope,
        wireHistory: MutableList<HistoryItem>,
        sessionApproved: MutableSet<String>,
        autoDenyConfirmation: Boolean,
        readKeys: ReadCache,
        injectedKeys: MutableSet<String>,
        userText: String,
        systemPromptChars: Int,
        activeLazyGroups: Set<String> = emptySet(),
        replayReasoning: Boolean,
        round: Int,
        toolCallCounter: Int,
        lastCheckpointCallCount: Int,
        lastAssistantMessageId: Long,
        runAttachments: MutableList<Attachment>,
        taskState: TaskStateEntity?,
        taskStateDao: com.mobileagent.data.db.TaskStateDao?,
        checkpointCollector: TaskCheckpointCollector?,
        loopDetector: LoopDetector,
        progressTracker: ProgressTracker,
        wrapUpStage: WrapUpStage,
        /** 路径触发规则（1.23.107）：由 [run] 透传，见其参数说明。 */
        pathRules: List<PathRuleDecorator.PathRule>,
        /** 工具执行期心跳（1.23.115）：透传自 [run]，见其参数说明。 */
        onToolHeartbeat: () -> Unit = {},
        onActivateLazyGroups: (Set<String>) -> Unit = {},
        onRefreshToolSchemas: () -> Unit = {},
        emit: suspend (AgentEvent) -> Unit
    ): ToolStageOutcome {
        // 局部可变量：与原 run() 里被 onToolResult / 周期落库改写的同名 var 一一对应。
        // runAttachments 与 wireHistory 是原地修改，无需回写。
        var toolCalls = toolCallCounter
        var checkpointCalls = lastCheckpointCallCount
        var lastMessageId = lastAssistantMessageId
        val succeededFingerprints = mutableListOf<String>()

        try {
            // 装饰器链（1.23.107）：规则为空时保持空链，`decorateSafely` 直接返回原结果，
            // 行为与未接入前逐字一致。链的构造放在这里而非 Runner 字段：规则是本次 run 的
            // 入参，run 结束即弃，不跨 run 复用（避免上一轮禁用的技能规则继续生效）。
            val decorators: List<ToolResultDecorator> = if (pathRules.isEmpty()) {
                emptyList()
            } else {
                listOf(PathRuleDecorator { pathRules })
            }
            toolExecutionEngine.executeToolCalls(
                settings = settings,
                outcome = outcome,
                assistantMessageId = assistantMessageId,
                sessionId = sessionId,
                runScope = runScope,
                wireHistory = wireHistory,
                sessionApproved = sessionApproved,
                autoDenyConfirmation = autoDenyConfirmation,
                readCache = readKeys,
                emit = { emit(it) },
                taskUserText = userText,
                systemPromptChars = systemPromptChars,
                replayReasoning = replayReasoning,
                decorators = decorators,
                injectedKeys = injectedKeys,
                onToolHeartbeat = onToolHeartbeat,
                activeLazyGroups = activeLazyGroups,
                onActivateLazyGroups = onActivateLazyGroups,
                onToolResult = { name, args, ok, result, attachments ->
                    toolCalls++
                    if (ok) succeededFingerprints += "$name#${args.hashCode()}"
                    loopDetector.onCall(name, args, result, ok)
                    checkpointCollector?.record(name, args, ok, result)
                    val calledGroup = ToolSchemaGroups.groupOf(name)
                    if (calledGroup in ToolSchemaGroups.LAZY_GROUPS) {
                        onActivateLazyGroups(setOf(calledGroup))
                    } else if (ok && (name == "install_plugin" || name == "plugin" || name == "mcp_manage")) {
                        onRefreshToolSchemas()
                    }
                    for (a in attachments) {
                        if (runAttachments.none { it.path == a.path }) {
                            runAttachments.add(a)
                        }
                    }
                }
            )
            // 本轮工具产出了新附件时，立即同步到当前助手消息，避免等待下一轮总结时取消/失败导致媒体丢失
            if (runAttachments.isNotEmpty()) {
                messageDao.findById(assistantMessageId)?.let { cur ->
                    val encoded = encodeAttachments(runAttachments)
                    if (cur.attachmentsJson != encoded) {
                        messageDao.update(cur.copy(attachmentsJson = encoded))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 工具阶段此前裸奔：这里的异常会绕过请求层的 humanize 转换直冲 UI，
            // message 为 null 时只剩一句「运行失败」。与请求层同款收尾：
            // 落日志 + 人话错误事件后结束本轮（助手消息已成文 STATUS_OK，不再覆写）。
            AppLog.error("agent", "工具执行阶段异常：${humanizeError(e)}", e)
            emit(AgentEvent.Error(humanizeError(e)))
            return ToolStageOutcome(toolCalls, checkpointCalls, lastMessageId, ToolStageSignal.END_FLOW)
        }
        // ---- 防空转三件套评估（RC5，每轮工具执行完一次）----
        progressTracker.onRoundEnd(round, succeededFingerprints)
        // 防空转 checkpoint 周期落库（WP-2.1 阶段 I）：抽到 syncCheckpointIfDue，
        // due 时它返回写回后的 toolCallCounter；循环外 lastCheckpointCallCount 由此承接。
        checkpointCalls = syncCheckpointIfDue(
            taskState = taskState,
            checkpointCollector = checkpointCollector,
            taskStateDao = taskStateDao,
            toolCallCounter = toolCalls,
            lastCheckpointCallCount = checkpointCalls,
            wrapUpStage = wrapUpStage,
            round = round
        )
        val stall = progressTracker.stallRounds(round)
        val loopSignal = loopDetector.evaluate(readOnlyNames = READ_ONLY_TOOL_NAMES)
        // 防空转判定同样在 WrapUpStage 内（1.23.50 抽出）：强停宽限轮 / 硬停 / 提醒
        // 的去重状态是阶段对象内部状态，这里只按结论落库、写日志。
        when (val guard = wrapUpStage.loopGuard(outcome.toolCalls.size, stall, loopSignal)) {
            WrapUpStage.LoopGuard.None -> Unit
            is WrapUpStage.LoopGuard.GraceRound -> {
                AppLog.info("agent", "防空转强停：${loopDetector.describeStall()}")
                wireHistory.add(guard.notice)
            }
            is WrapUpStage.LoopGuard.Nudge -> {
                AppLog.info("agent", "防空转提醒：连续 $stall 轮无进展")
                wireHistory.add(guard.notice)
            }
            WrapUpStage.LoopGuard.HardStop -> {
                // 宽限轮已过，模型仍在调工具：强制收束（RC5）。
                // 存 checkpoint、任务标 FAILED、插入用户可见提示后退出循环。
                checkpointCollector?.let { collector ->
                    val state = taskState
                    if (taskStateDao != null && state != null) {
                        val cp = collector.snapshot(round, clock())
                        // 字段级定向 UPDATE（1.24.6）：原整行 update(taskState.copy(...)) 会用 run 开头的
                        // 旧快照覆盖模型轮内写进库的 planJson。
                        taskStateDao.finishWithCheckpoint(state.id, TASK_FAILED, cp.encode(), clock())
                    }
                }
                val forcedMessageId = messageDao.insert(
                    MessageEntity(
                        sessionId = sessionId,
                        role = ROLE_ASSISTANT,
                        content = FORCE_STOP_NOTICE,
                        toolCallsJson = null,
                        toolCallId = null,
                        name = null,
                        model = settings.model,
                        status = STATUS_OK,
                        createdAt = clock()
                    )
                )
                lastMessageId = forcedMessageId
                AppLog.info("agent", "防空转：宽限轮后仍在重复调用工具，已强制结束本次任务")
                return ToolStageOutcome(toolCalls, checkpointCalls, lastMessageId, ToolStageSignal.BREAK)
            }
        }
        return ToolStageOutcome(toolCalls, checkpointCalls, lastMessageId, ToolStageSignal.CONTINUE)
    }


    /**
     * 防空转 checkpoint 周期落库（WP-2.1 阶段 I 从 [run] 提取）。逐行搬自原 for 循环内
     * `if (taskState != null && ...)` 块，副作用顺序与空安全判断保留；due 时返回写回后的
     * [toolCallCounter]（原 `lastCheckpointCallCount = toolCallCounter`），否则原样返回
     * [lastCheckpointCallCount]。方法内无 break/continue/return@flow。
     */
    private suspend fun syncCheckpointIfDue(
        taskState: com.mobileagent.model.TaskStateEntity?,
        checkpointCollector: TaskCheckpointCollector?,
        taskStateDao: com.mobileagent.data.db.TaskStateDao?,
        toolCallCounter: Int,
        lastCheckpointCallCount: Int,
        wrapUpStage: WrapUpStage,
        round: Int
    ): Int {
        if (taskState != null && checkpointCollector != null && taskStateDao != null) {
            val steps = TaskStateBlock.parseSteps(taskState.planJson)
            checkpointCollector.syncSteps(steps)
            checkpointCollector.syncNotes(taskState.notes)
            val due = toolCallCounter - lastCheckpointCallCount >= CHECKPOINT_EVERY_CALLS ||
                wrapUpStage.forceStopArmed
            if (due) {
                val cp = checkpointCollector.snapshot(round, clock())
                // 字段级定向 UPDATE（1.24.6）：不再整行 update(taskState.copy(...))——那会用
                // run 开头的旧快照覆盖模型轮内写进库的 planJson / notes，步骤表被打回旧计划。
                taskStateDao.updateCheckpoint(taskState.id, cp.encode(), clock())
                return toolCallCounter
            }
        }
        return lastCheckpointCallCount
    }

    /**
     * 本轮预算闸门的产出。WP-2.1 从 [run] 提取：
     * [decision] 是闸门的全部结论；[stopNoticeId] 非 null 表示本轮不发起请求，
     * 值为停止提示落库后的消息 id（调用方据此更新 lastAssistantMessageId 并 break）。
     */
    private data class BudgetGateOutcome(
        val decision: RoundBudgetGate.Decision,
        val stopNoticeId: Long?
    )

    /**
     * 本轮预算闸门（WP-2.1 从 [run] 提取）。逐行搬自 run() 内 for 循环，
     * 落库顺序与停止分支顺序不变；原 break 交给调用方根据 [BudgetGateOutcome.stopNoticeId] 决定。
     */
    private suspend fun enterBudgetGate(
        roundBudgetGate: RoundBudgetGate,
        settings: AppSettings,
        sessionId: Long,
        wireHistory: List<HistoryItem>,
        systemPromptChars: Int,
        toolSchemaCharsForBudget: Int,
        budgetPlan: ContextBudgetManager.ContextBudgetPlan,
        runOutputTokens: Int,
        wrapUpStage: WrapUpStage,
        runUsedTokens: Int,
        runLimits: RunLimits?
    ): BudgetGateOutcome {
        val budgetDecision = roundBudgetGate.enter(
            settings = settings,
            sessionId = sessionId,
            inputEstimate = estimateRoundInputTokens(
                wireHistory,
                systemPromptChars,
                toolSchemaCharsForBudget
            ),
            modelOutputCeiling = budgetPlan.candidates
                .mapNotNull { it.resolved.capabilities.maxOutputTokens?.takeIf { v -> v > 0 } }
                .minOrNull(),
            consumedOutputTokens = runOutputTokens,
            wrapUpInjected = wrapUpStage.outputWrapUpInjected
        )
        // 80% 提示先落库：它与子任务停止不是互斥关系，与抽出前的落库顺序一致。
        budgetDecision.warningNotice?.let { notice ->
            messageDao.insert(
                MessageEntity(
                    sessionId = sessionId,
                    role = ROLE_ASSISTANT,
                    content = notice,
                    toolCallsJson = null,
                    toolCallId = null,
                    name = null,
                    model = settings.model,
                    status = STATUS_OK,
                    createdAt = clock()
                )
            )
        }
        val budgetStopNotice = budgetDecision.stopNotice
        if (budgetStopNotice != null) {
            val noticeId = messageDao.insert(
                MessageEntity(
                    sessionId = sessionId,
                    role = ROLE_ASSISTANT,
                    content = budgetStopNotice,
                    toolCallsJson = null,
                    toolCallId = null,
                    name = null,
                    model = settings.model,
                    status = STATUS_OK,
                    createdAt = clock()
                )
            )
            AppLog.info("agent", "子任务预算耗尽，本次不发起请求（run 累计 $runUsedTokens tokens）")
            // 团队据此把成员标成「预算停止」而不是「完成」（1.23.39）。
            // 只回传子任务预算的停止原因：每日/会话/费用上限是用户侧限制，不该算成员失败。
            if (budgetDecision.stopIsSubTaskBudget) {
                runLimits?.onBudgetStop?.invoke(budgetStopNotice)
            }
            return BudgetGateOutcome(budgetDecision, noticeId)
        }
        return BudgetGateOutcome(budgetDecision, null)
    }

    /**
     * 请求前准备阶段的产出（WP-2.1 从 [run] 提取）。
     * [assistantMessageId] 是本轮占位助手消息 id，[anchorText] 是任务状态块/兜底锚点文本，
     * [progress] 是本轮可变的请求进度，[extraMemories] 是本轮重召回后的记忆列表。
     */
    private data class PreparedRequest(
        val assistantMessageId: Long,
        val anchorText: String?,
        val progress: RequestProgress,
        val extraMemories: List<String>,
        val midRunRecallDone: Boolean = false
    )

    /**
     * 请求前准备（WP-2.1 从 [run] 提取）：占位消息落库 → 软收尾注入 → 任务锚点 →
     * [RequestProgress] 构造 → 每轮重召回。逐行搬自 run()，落库与注入顺序不变。
     *
     * [wireHistory] 原地 addAll 软收尾注入（副作用），[extraMemories] 的当前值仅用于
     * 「只在尚未追加过时检索一次」判定，新值经 [PreparedRequest.extraMemories] 回传；
     * [lastAssistantMessageId] 的回写交给调用方按返回的 id 完成。无 break/continue/return@flow。
     */
    private suspend fun prepareRequest(
        sessionId: Long,
        settings: AppSettings,
        round: Int,
        wireHistory: MutableList<HistoryItem>,
        wrapUpStage: WrapUpStage,
        runOutputTokens: Int,
        taskState: TaskStateEntity?,
        userText: String,
        taskSeed: String,
        budgetLedger: BudgetLedger,
        extraMemories: List<String>,
        midRunRecallDone: Boolean = false,
        baseMemories: List<String> = emptyList()
    ): PreparedRequest {
        val assistantMessageId = messageDao.insert(
            MessageEntity(
                sessionId = sessionId,
                role = ROLE_ASSISTANT,
                content = "",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = settings.model,
                status = STATUS_STREAMING,
                createdAt = clock()
            )
        )

        // 软预算到点：从这一轮起停止继续扩展，让模型用已收集到的信息正常总结。
        // 对比 withTimeout 硬砍——硬砍会丢弃在途结果并抛 TimeoutCancellationException，
        // 已烧的 token 与半成品全部作废；软收尾至少能产出可用结论。
        // 三处注入的判定与「只注入一次」去重都在 WrapUpStage 内（1.23.50 抽出）。
        wireHistory.addAll(wrapUpStage.softWrapUps(round, runOutputTokens))

        // 任务状态块（1.21.34，RC1）：替代旧 taskAnchorText 的每轮判定——
        // 目标原文仍在历史里时省略「目标」行，其余进度/约束每轮常驻；无任务时退化为旧锚点语义。
        //
        // 1.21.44：去掉「一次注入后永不再补」的 anchorInjected 开关。理由是它与本块要解决的
        // 问题直接对立——长任务第 30 轮原文早被预算裁出窗口，恰恰是最需要重新钉回目标的时候，
        // 而旧开关在首轮就置 true 让它永不复现。现在每轮都重算：原文在历史里就省略，不在就补，
        // 判定本身已是幂等且便宜的纯文本比对，不需要额外开关兜着。
        val anchorText = taskState?.let {
            val goalInHistory = isTaskGoalInHistory(it.goal, wireHistory.map { h -> h.wire })
            if (round <= 2) {
                AppLog.info(
                    "agent",
                    "taskAnchor round=$round taskId=${it.id} goalInHistory=$goalInHistory " +
                        "wireSize=${wireHistory.size} goal=${it.goal.take(40).replace('\n', ' ')}"
                )
            }
            TaskStateBlock.render(
                it,
                // 判定对象必须是「任务目标」而不是本轮 userText（1.21.44 修）：
                // 本轮消息此刻必然在 wireHistory 里，拿它判定恒为 true，
                // 「【任务目标】」这一行于是永远被省略——长任务几十轮后模型
                // 视野里只剩工具结果和记忆块，目标彻底消失（误停手的直接成因）。
                taskStillInHistory = goalInHistory,
                round = round,
                currentUserText = userText
            )
        } ?: taskAnchorText(userText, wireHistory.map { h -> h.wire }, taskSeed)
        val progress = RequestProgress(usedModel = settings.model).also {
            it.budgetRequestedTokens = budgetLedger.requestedTokens
            it.budgetGrantedTokens = budgetLedger.grantedTokens
            it.budgetInFlightTokens = budgetLedger.inFlightTokens
        }
        // 每轮重召回（P1/RC4）：查询 = 最近 user + 最近 assistant 正文，各截 300 字符。
        // 只在尚未追加过时检索一次（同 run 多轮反复召回收益递减且抖动排序），失败静默回退。
        var mergedMemories = extraMemories
        var recallDone = midRunRecallDone
        val provider = memoryRecallProvider
        if (enableMidRunMemoryRecall && round > 1 && provider != null && !recallDone) {
            recallDone = true
            val recentUser = wireHistory.lastOrNull { it.wire.role == ROLE_USER }
            val recentAssistant = wireHistory.lastOrNull { it.wire.role == ROLE_ASSISTANT }
            val query = buildString {
                (recentUser?.wire?.content as? JsonPrimitive)?.contentOrNull?.let { append(it.take(300)) }
                append('\n')
                (recentAssistant?.wire?.content as? JsonPrimitive)?.contentOrNull?.let { append(it.take(300)) }
            }.trim()
            if (query.isNotBlank()) {
                val recalled = runCatchingCancellable { provider.invoke(query, sessionId) }
                    .getOrElse {
                        val detail = it.message ?: it::class.simpleName ?: "null"
                        AppLog.error("memory", "每轮重召回失败，本轮沿用首轮记忆：$detail")
                        emptyList()
                    }
                if (recalled.isNotEmpty()) {
                    val seen = (baseMemories + extraMemories).toSet()
                    val added = recalled.filter { it !in seen }.distinct()
                    if (added.isNotEmpty()) {
                        mergedMemories = extraMemories + added
                        AppLog.info("memory", "第 $round 轮重召回补充 ${added.size} 条记忆")
                    }
                }
            }
        }
        return PreparedRequest(assistantMessageId, anchorText, progress, mergedMemories, recallDone)
    }

    /**
     * 阶段 A（用户回合落库）的产出。WP-2.1 从 [run] 提取：
     * [sessionApproved] 是本次运行内「总是允许」的工具集合，后续工具执行阶段原地修改，
     * 因此这里返回同一个可变集合引用，语义与提取前一致。
     */

    internal suspend fun persistFinalOutcome(
        assistantMessageId: Long,
        outcome: RoundOutcome,
        settings: AppSettings,
        runAttachments: List<Attachment>,
        interrupted: Boolean = false,
        idleNudgeCount: Int = 0
    ): FinalOutcomeSignal = messageStore.persistFinalOutcome(
        assistantMessageId = assistantMessageId,
        outcome = outcome,
        settings = settings,
        runAttachments = runAttachments,
        interrupted = interrupted,
        idleNudgeCount = idleNudgeCount
    )

    /**
     * 上下文装配结果（WP-2.1 阶段 B）：run() 在请求循环之前一次性装配好、循环内只读的上下文集合。
     *
     * 字段类型逐字对应 [ContextAssembly.Assembled] 的返回类型，另加本段顺带算出的
     * [allHistory] 与 [carryOverSnapshot]。[contextSummary] / [summaryUpToId] 是装配
     * （含可能的压缩落库）之后的值，run() 内以 val 只读使用。
     */
    private data class PreparedContext(
        val allHistory: List<MessageEntity>,
        val contextSummary: String?,
        val summaryUpToId: Long?,
        val wireHistory: MutableList<HistoryItem>,
        val client: OpenAiClient,
        val replayReasoning: Boolean,
        val systemPromptChars: Int,
        val ledgerSystemChars: Int,
        val toolSchemaCharsForBudget: Int,
        val budgetPlan: ContextBudgetManager.ContextBudgetPlan,
        val toolSchemas: List<WireTool>,
        val activeLazyGroups: Set<String> = emptySet(),
        val carryOverSnapshot: TaskSnapshot?,
        /** 本轮压缩失败（重试一次仍失败 / 摘要校验不过）：调用方据此给用户一条可见提示。 */
        val compressFailed: Boolean = false
    )

    /**
     * 上下文装配阶段（WP-2.1 阶段 B，从 [run] 提取）：历史还原 + [ContextAssembly] + carryOver 判定。
     *
     * 这些都是请求循环之前只做一次的事，共用同一套字符口径，与循环内的「每轮请求」无关。
     * [runScope] 由调用方在装配前构造并传入：assemble 内部压缩成功时会 runScope.updateSummary，
     * 因此 scope 必须存在且用初始摘要边界构造，这里不改动它。
     */
    private suspend fun prepareContext(
        sessionId: Long,
        userText: String,
        storedUserText: String,
        userMessageId: Long,
        settings: AppSettings,
        personaPrompt: String?,
        outputLanguageInstruction: String?,
        memories: List<String>,
        carryOver: TaskSnapshot?,
        initialContextSummary: String?,
        initialSummaryUpToId: Long?,
        runScope: RunScope,
        skillRelevantText: String? = null
    ): PreparedContext {
        // 引用前缀不入库：库里存用户原话，而模型本轮必须仍看到带前缀的版本，
        // 否则「引用了哪条消息」这条信息在请求里就丢了。只还原本轮刚插入的那条。
        val allHistory = messageDao.bySessionRecent(sessionId, HISTORY_READ_LIMIT).filter { it.isSendable() }
            .map { if (it.id == userMessageId) it.copy(content = userText.ifBlank { storedUserText }) else it }
        // D 项按需注入：本会话历史里调用过的 deep/demo 插件工具，其组在本会话内保持激活，
        // 避免开关开启后把用户正在用的插件一刀切移除（会话级稳定，不逐轮动态增删）。
        val activeLazyGroups = if (settings.lazyPluginSchemas) {
            val intentTexts = buildList {
                allHistory.filter { it.role == "user" }.forEach { add(it.content) }
                skillRelevantText?.takeIf { it.isNotBlank() }?.let(::add)
                carryOver?.userText?.takeIf { it.isNotBlank() }?.let(::add)
                carryOver?.checkpointText?.takeIf { it.isNotBlank() }?.let(::add)
            }
            val usedNames = allHistory.flatMap { decodeWireToolCalls(it.toolCallsJson) }.map { it.function.name } +
                carryOver?.toolCalls?.map { it.name }.orEmpty()
            ToolSchemaGroups.activeLazyGroupsFrom(
                usedToolNames = usedNames,
                userTexts = intentTexts,
                enabledToolNames = settings.enabledTools
            )
        } else emptySet()
        // 主模型与备用模型分别解析窗口、输出预留；历史裁剪采用整个请求链最严格预算。
        // 这样主模型失败切换备用模型时，不会把按主模型大窗口保留的历史原样送入小窗口模型。
        // 1.23.34：统一经 ContextBudgetManager 计算（元数据来源优先级 + 可解释计划）。
        // 上下文装配（1.23.50 抽出到 ContextAssembly）：系统段/工具 schema 口径 → 预算计划
        // → 早期历史压摘要 → 按预算裁剪并重建 wire 历史。只做装配，不发请求。
        val contextAssembly = ContextAssembly(
            summaryManager = summaryManager,
            sessionDao = sessionDao,
            outputPolicyForTool = { name -> toolExecutionEngine.outputPolicy(name) },
            outputMetadataFor = { name -> toolExecutionEngine.outputMetadata(name) },
            toolSchemas = { s -> toolExecutionEngine.toolSchemas(s, activeLazyGroups = activeLazyGroups, includeLazyActivator = true) },
            clientFactory = clientFactory,
            settingsClientFactory = settingsClientFactory
        ).assemble(
            allHistory = allHistory,
            sessionId = sessionId,
            settings = settings,
            personaPrompt = personaPrompt,
            outputLanguageInstruction = outputLanguageInstruction,
            memories = memories,
            contextSummary = initialContextSummary,
            summaryUpToId = initialSummaryUpToId,
            runScope = runScope
        )
        // 未完成任务上下文：显式带入优先；否则新会话（此刻历史只有刚插入的这条用户消息）
        // 自动带上最近一次被中断的任务，避免新会话里 AI 只能靠猜。
        val carryOverSnapshot = carryOver ?: if (allHistory.size <= 1) {
            // 自动路径带保鲜期：过期（或中断时间在未来）的旧任务不再注入，避免抢走当前意图
            latestInterruptedTask?.invoke()?.takeIf { it.isFreshAt(clock()) }
        } else {
            null
        }
        return PreparedContext(
            allHistory = allHistory,
            contextSummary = contextAssembly.contextSummary,
            summaryUpToId = contextAssembly.summaryUpToId,
            wireHistory = contextAssembly.wireHistory,
            client = contextAssembly.client,
            replayReasoning = contextAssembly.replayReasoning,
            systemPromptChars = contextAssembly.systemPromptChars,
            ledgerSystemChars = contextAssembly.ledgerSystemChars,
            toolSchemaCharsForBudget = contextAssembly.toolSchemaChars,
            budgetPlan = contextAssembly.budgetPlan,
            toolSchemas = contextAssembly.toolSchemas,
            activeLazyGroups = activeLazyGroups,
            carryOverSnapshot = carryOverSnapshot,
            compressFailed = contextAssembly.compressFailed
        )
    }

    private companion object {
        val json = WireJson.parsing
        const val RETRY_BASE_DELAY_MS = 600L

        /** 检查点间隔：每累计多少次工具调用强制存一次（RC6）。 */
        const val CHECKPOINT_EVERY_CALLS = 8

        /**
         * 请求历史的读取上限（1.23.42）。
         *
         * 不读全表的原因：5,000 条消息的会话每发一条消息都要反序列化整表，而真正进入
         * 请求的只有预算窗口内的尾部（更早的已被 contextSummary 摘要或被裁剪）。
         * 800 条对 128K 窗口仍远超实际可用额度（按每条 200 token 估算约 160K），
         * 同时把最坏读取量从「无上限」压到固定值。压缩逻辑随之只看窗口内消息：
         * 窗口外消息不再参与摘要，但它们本来就不会被发送。
         */
        const val HISTORY_READ_LIMIT = 800

        /** 强制收束时插入的用户可见提示。 */
        const val FORCE_STOP_NOTICE =
            "（已因检测到重复执行而强制停止本次任务；已收集的信息与进度已保存，" +
                "发送「继续」可接着做，或换个说法描述需求。）"

        /** 无进展 NUDGE 阈值：连续多少轮无新进展后注入一次提醒。 */
        const val STALL_NUDGE_ROUNDS = 3

        /** 单次 run 内自动热压缩上下文的上限，防止压缩无效时死循环。 */
        private const val MAX_MID_RUN_COMPACTIONS = 3

        /** 空转兑底的重发提醒（1.24.9）：模型只说了计划时注入，要求它直接调工具。 */
        const val IDLE_NUDGE_NOTICE =
            "（上一轮你只输出了计划/说明，没有调用任何工具。这是中断，不是完成。" +
                "请直接调用工具继续执行，不要只描述计划；确实无法继续时，按「已完成 / 未完成 / 下一步建议」三段说明。）"

        /**
         * 只读工具名单（LoopDetector 的 FORCE_STOP 豁免）：单一来源是
         * [ToolReadOnlyPolicy.READ_ONLY_TOOLS]（1.21.43 由已删的 ReviewPolicy 迁来，
         * 新增只读工具只改那一处）。
         */
        val READ_ONLY_TOOL_NAMES = ToolReadOnlyPolicy.READ_ONLY_TOOLS + setOf(
            "recall_history"
        )

        /**
         * 单次 run 的请求总预算：主模型重试与换备用模型后的全部请求都计入。
         * 不设上限时，子代理并发会把最坏情况放大到数十次请求，直接触发供应商 429 连锁。
         */
        const val RETRY_JITTER_MS = 300L

        /**
         * 单轮里并行工具的最大并发数（每个占一个 IO 线程）。
         * 取值与 [PerfPolicy] 的 FAST 档同源——慢速档不走并行分支，闸门只对 FAST 生效。
         */
        const val MAX_PARALLEL_TOOLS = PerfPolicy.MAX_PARALLEL_TOOLS
    }

    /**
     * 本实例的并行闸门。必须是实例字段而非进程共享：父代理在持有自己 permit 的
     * 协程里等待子代理（spawn_agent），若父子共用同一闸门，4 个 permit 全被
     * 等待中的父协程占住、子代理的并行批次又抢同一批 permit，就会永久挂起。
     */
    internal val parallelGate: kotlinx.coroutines.sync.Semaphore =
        kotlinx.coroutines.sync.Semaphore(MAX_PARALLEL_TOOLS)

    /**
     * 已经插过「今日用量已达 80%」提示的会话（1.21.52）。
     *
     * 进程内去重即可：这是一条「提醒一次就够」的话术，重启后再说一次不算问题；
     * 而为了它往 prefs 里加一个一次性标记，反而会在换设备/清数据时留下不一致状态。
     */
    private val budgetWarnedSessions: MutableSet<Long> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 已经提示过「上下文压缩失败」的会话：进程内去重，同 [budgetWarnedSessions] 的理由。 */
    private val compressWarnedSessions: MutableSet<Long> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    private val MAX_WARNED_SESSIONS = 1_000

    /** 单轮请求执行器（第 4 阶段从本类抽出的 RoundExecutor）：预检降级、重试与备用模型切换。 */
    /** 会话级 append-only 记忆与技能前缀（放类体里避免变动构造函数位置参数）。 */
    private val sessionContextPrefix = SessionContextPrefix()

    private val roundExecutor = RoundExecutor(
        messageDao = messageDao,
        clock = clock,
        texts = texts,
        clientFactory = clientFactory,
        settingsClientFactory = settingsClientFactory
    )

    private val toolExecutionEngine = ToolExecutionEngine(
        toolRegistry, toolCallDao, messageDao, clock, browserSiteAllowed, parallelGate, database
    )

    private val messageStore = RunMessageStore(
        messageDao = messageDao,
        sessionDao = sessionDao,
        clock = clock,
        texts = texts
    )

    private val usageTracker = RunUsageTracker(
        tokenStatDao = tokenStatDao,
        messageDao = messageDao,
        clock = clock,
        persistRoundMeta = messageStore::persistRoundMeta
    )
}
