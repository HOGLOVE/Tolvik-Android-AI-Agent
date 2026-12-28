package com.mobileagent.agent

import androidx.room.withTransaction

import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.TOOL_DECISION_AUTO_ALLOW
import com.mobileagent.model.TOOL_DECISION_AUTO_DENY
import com.mobileagent.model.TOOL_DECISION_SESSION_ALLOW
import com.mobileagent.model.TOOL_DECISION_UNKNOWN
import com.mobileagent.model.TOOL_DECISION_USER_ALLOW
import com.mobileagent.model.TOOL_DECISION_USER_DENY
import com.mobileagent.model.encodeAttachments
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_OK
import com.mobileagent.net.WireTool
import com.mobileagent.util.AppLog
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireFunctionSpec
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.CompletableDeferred
import com.mobileagent.model.normalizeToolSchema
import com.mobileagent.util.WireJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 从 [AgentRunner] 拆出的工具执行协作者：负责工具调用的实际执行
 * （并行/串行两条路径）、确认门控、读缓存去重、落库与 schema 组装。
 * 工具记录与结果消息在生产 Room 路径下使用单事务写入，并在事务内验证父消息仍存在，
 * 防止删除会话/助手与工具执行并发时写入已级联删除的消息。
 */
internal class ToolExecutionEngine(
    private val toolRegistry: ToolRegistry,
    private val toolCallDao: ToolCallDao,
    private val messageDao: MessageDao,
    private val clock: () -> Long,
    private val browserSiteAllowed: (String) -> Boolean,
    private val parallelGate: Semaphore,
    private val database: AgentDatabase? = null,
    /**
     * 工具执行期心跳间隔（毫秒）。心跳只用于让上层知道「这条 run 还活着」，
     * 不产生任何 AgentEvent——长工具（run_team / spawn_agent / run_shell）执行期间
     * 本来一条事件都没有，看门狗会把整条 run 误判成僵死并取消。
     */
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS
) {
    /**
     * 执行本轮工具调用（并行或串行两条路径）。
     *
     * 从 [AgentRunner.run] 里整段抽出，只为缩小单函数长度：分支条件、错误文案、
     * 落库/回灌顺序均逐字未改。抽取时把 flow 的 emit 换成显式回调，
     * 语义等价（同一条 flow 的收集器）。
     */
    internal suspend fun executeToolCalls(
        settings: AppSettings,
        outcome: RoundOutcome,
        assistantMessageId: Long,
        sessionId: Long,
        /** 本次 run 的作用域：工具执行期间挂进协程上下文（1.21.50，替换全局单槽）。 */
        runScope: RunScope,
        wireHistory: MutableList<HistoryItem>,
        sessionApproved: MutableSet<String>,
        autoDenyConfirmation: Boolean,
        readCache: ReadCache,
        emit: suspend (AgentEvent) -> Unit,
        /**
         * 当前任务的用户原文（1.23.9）：轮间裁头时据此把任务原文固定在保留段之前，
         * 见 [trimHistoryItemsByBudget]。为空则不固定（沿用旧行为）。
         */
        taskUserText: String? = null,
        /** 每条工具结果回灌后回调一次（防空转检测与 checkpoint 累计用）。 */
        onToolResult: (name: String, argsJson: String, ok: Boolean, resultText: String, attachments: List<Attachment>) -> Unit = { _, _, _, _, _ -> },
        /**
         * 本轮系统提示词字符数（1.23.33 融合修订版，任务书 Batch 2.3）。
         * 与工具 schema 一起显式计入剩余预算；0 = 调用方未提供（只按历史预算护栏）。
         */
        systemPromptChars: Int = 0,
        /** 是否回灌思考过程：计价口径必须与历史裁剪/回灌一致（1.23.33 融合修订版）。 */
        replayReasoning: Boolean = false,
        /**
         * 工具结果装饰器链（1.23.105）。
         *
         * 默认空列表 = 完全不启用，此时 `decorateSafely` 直接返回原结果，**零开销**，
         * 行为与 1.23.105 之前逐字一致（这是本参数能安全加到既有调用方的前提）。
         * 路径触发规则只是链上的第一个实现（[PathRuleDecorator]），不是特例。
         */
        decorators: List<ToolResultDecorator> = emptyList(),
        /**
         * 「已注入」记账集合，会话级；仅在 [decorators] 非空时被使用。
         * 由调用方（AgentRunner）按会话持有，换会话自然重置。
         */
        injectedKeys: MutableSet<String> = mutableSetOf(),
        /**
         * 工具执行期心跳（1.23.115）：工具真正跑起来的那段时间里，按 [heartbeatIntervalMs]
         * 周期回调一次。默认空实现＝不启用，旧调用方与单测行为不变。
         *
         * 为什么需要它：`run_team` / `spawn_agent` / `run_shell` 这类工具 `timeoutMs == null`
         * 且能跑几分钟，执行期间一条 [AgentEvent] 都不发，上层（ChatViewModel 看门狗）
         * 只看事件刷新时间，于是 120 秒后把整条 run 连同子代理成员一起取消。
         * 心跳只刷新「这条 run 还活着」的时间戳，不产生事件、不改任何业务状态。
         */
        onToolHeartbeat: () -> Unit = {},
        activeLazyGroups: Set<String> = emptySet(),
        onActivateLazyGroups: (Set<String>) -> Unit = {}
    ) {
    // 1.23.33 融合修订版：单条内联额度 = min(工具自声明上限, 窗口份额, **剩余预算**)。
    // 剩余预算按「当前回灌历史占用 + 系统提示词 + 工具 schema」实时推导，
    // 并由统一分配器在每条结果交付后原子扣减——并行工具不再共享未扣减的快照。
    val requestChainBudget = resolveRequestChainContextBudget(settings)
    val envelopeWindowTokens = requestChainBudget.compressionWindowTokens
    // 预算耗尽时仍必须发一条非空 tool 消息（协议要求）；这段最短提示开销由
    // newToolOutputLedger 一次性预留，交付时不临时超支（任务书 Batch 2.6/2.7）。
    val historyUsedChars = wireHistory.sumOf { historyItemChars(it, replayReasoning) }
    val schemaChars = toolSchemaChars(toolSchemas(settings, activeLazyGroups = activeLazyGroups))
    val budgetDiag = "history_used=$historyUsedChars history_budget=${requestChainBudget.historyChars} " +
        "input_chars=${requestChainBudget.inputChars} system_chars=$systemPromptChars " +
        "schema_chars=$schemaChars"
    val ledger = newToolOutputLedger(
        historyUsedChars = historyUsedChars,
        historyBudgetChars = requestChainBudget.historyChars,
        inputChars = requestChainBudget.inputChars,
        systemChars = systemPromptChars,
        toolSchemaChars = schemaChars,
        protocolMessages = outcome.toolCalls.size,
        // 恢复通道（1.23.38）：本轮只要有工具声明了恢复额度，就开「每轮 N 次」的通道。
        // 判定看能力声明，不看工具名——插件声明同样生效，宿主不硬编码任何插件。
        recoveryCallsPerRound = if (
            outcome.toolCalls.any { toolRegistry.outputPolicy(it.function.name).recoveryChars > 0 }
        ) RECOVERY_CALLS_PER_ROUND else 0,
        // 熔断计数提到 run 级（1.24.6）：ledger 每轮新建，计数留在 ledger 上会跨轮恒归零，
        // 一轮只调 1 个工具时永远攒不到 EXHAUSTION_BREAKER_THRESHOLD。
        sharedExhaustion = runScope.toolOutputExhaustionCounter
    )

    // 本轮一次性解析参数 + 参数级确认判定，供 canParallel 判定与串行分支共用。
    //
    // 为什么要预计算：canParallel 现在必须排除「参数级需要确认」「高危工具」「非法 JSON」，
    // 这些都依赖解析后的参数与 needsConfirmation；若退回串行分支再算一遍，既重复开销又可能
    // 因两次判定之间插件热更新而不一致。统一算一次，两条分支读同一份快照。
    //
    // needsConfirmation 内部已 Fail-Closed：普通异常记日志并返回 true，取消原样透传——
    // 这里不再包 runCatching.getOrDefault(false)，否则会把「需要确认」降级成放行、并吞掉取消。
    val parsedCalls = outcome.toolCalls.map { call ->
        val parsed = parseArgs(call.function.arguments)
        val args = parsed.getOrNull()
        ParsedCallInfo(
            args = args ?: JsonObject(emptyMap()),
            parseOk = args != null,
            // 参数非法时不判确认：串行分支会把解析错误原样回灌给模型（见 invokeToolCached）。
            needsConfirm = args?.let { withContext(RunScopeElement(runScope)) { toolRegistry.needsConfirmation(call.function.name, it) } } ?: false
        )
    }

    // 只读工具且“自动允许”时并行执行，随后按原顺序落库/回灌。
    // 慢速档（GENTLE/SLOW）不走并行分支：直接落到下面的串行分支，
    // 复用现成逻辑，不新写并发语义（见 PerfPolicy.canParallelTools）。
    //
    // 安全修复：并行分支「逐条不弹确认」，因此任何需要确认的工具都不得进入——
    // 显式排除参数级 needsConfirmation、confirmHighRisk 开关下的高危工具、非法 JSON 参数。
    // 任何一条不满足就整轮退回串行分支（那里有完整的确认门控）。
    val canParallel = PerfPolicy.canParallelTools(settings.perfMode) &&
        settings.toolPermission == ToolPermission.ALLOW &&
        outcome.toolCalls.size > 1 &&
        outcome.toolCalls.indices.all { i ->
            val call = outcome.toolCalls[i]
            val info = parsedCalls[i]
            info.parseOk &&
                !info.needsConfirm &&
                !(settings.confirmHighRisk && HighRiskTools.isHighRisk(call.function.name)) &&
                (call.function.name == ToolSchemaGroups.ACTIVATE_TOOLS_NAME || toolRegistry.isReadOnly(call.function.name) || toolRegistry.isParallelSafe(call.function.name))
        }

    if (canParallel) {
        // 1.23.115：ToolStart 必须在本轮工具**开始执行时**就发出去，而不是等 awaitAll() 回来。
        // 并行工具可能跑很久（run_team / spawn_agent 都是 parallelSafe），旧写法让界面在
        // 整个执行期间都看不到「正在调用工具」，与串行分支也不一致（串行是执行前发）。
        outcome.toolCalls.forEach { call ->
            emit(AgentEvent.ToolStart(call.function.name, call.function.arguments))
        }
        val results = coroutineScope {
            outcome.toolCalls.map { call ->
                async(Dispatchers.IO) {
                    // 并行上限：模型一次能返回十几个 tool_calls，不设限就会同时拉起同等数量的
                    // IO 线程（文件/截屏/网络各占一个），把设备压垮
                    parallelGate.withPermit {
                        val startedAt = clock()
                        // 所属消息 id 只能靠协程上下文传给 spawn_agent / run_team，
                        // 见 SubAgentOwner：改了 AgentTool 接口就要动全部工具与三类 ToolSource。
                        val result = withSubAgentOwner(assistantMessageId, runScope) {
                            invokeToolWithHeartbeat(onToolHeartbeat, settings, call, readCache, onActivateLazyGroups)
                        }
                        Triple(call, result, clock() - startedAt)
                    }
                }
            }.awaitAll()
        }
        results.forEach { (call, result, elapsed) ->
            // 并行分支只在全局「允许」时才走，且逐条不弹确认：决策来源只可能是
            // 「全局允许」或「本次运行内总是允许」（后者说明该工具已在 sessionApproved 里）。
            val decision = if (call.function.name in sessionApproved) {
                TOOL_DECISION_SESSION_ALLOW
            } else {
                TOOL_DECISION_AUTO_ALLOW
            }
            // 装饰器链（1.23.105）：空链时返回同一引用，零开销。放在落库/回灌之前，
            // 保证写进数据库和发给模型的是同一份装饰后文本（否则回看会话看不到规则）。
            val decorated = decorators.decorateSafely(
                DecoratorContext(call.function.name, call.function.arguments, sessionId, injectedKeys),
                result
            )
            val persistedId = recordTool(sessionId, assistantMessageId, call, decorated, elapsed, decision)
            wireHistory.add(envelopedItem(call, decorated, persistedId, envelopeWindowTokens, ledger, budgetDiag))
            onToolResult(call.function.name, call.function.arguments, !decorated.isError, decorated.text, decorated.attachments)
            emit(AgentEvent.ToolEnd(call.function.name, !decorated.isError, elapsed))
        }
    } else {
    for ((toolIndex, call) in outcome.toolCalls.withIndex()) {
        // 慢速档：开始下一个工具前先歇一会，把 CPU 峰值摊薄（GENTLE/SLOW 生效，
        // FAST 档 toolGapMsFor 返回 0，行为与历史完全一致）。
        val gap = PerfPolicy.toolGapMsFor(settings.perfMode, toolIndex)
        if (gap > 0) delay(gap)
        val permission = settings.toolPermission

        // 这次调用的决策来源（只做记录，不参与任何判定）。默认「全局允许直接执行」；
        // 若该工具在本次运行内已被「总是允许」，后续轮次不再弹窗，来源记 session_allow。
        var decisionSource = if (call.function.name in sessionApproved) {
            TOOL_DECISION_SESSION_ALLOW
        } else {
            TOOL_DECISION_AUTO_ALLOW
        }

        if (permission == ToolPermission.DENY) {
            val denied = ToolResult.error("用户已禁用工具 ${call.function.name}")
            // 全局「禁用工具」是系统侧直接拦下，没有人点过确认 → auto_deny
            val deniedId = recordTool(sessionId, assistantMessageId, call, denied, 0, TOOL_DECISION_AUTO_DENY)
            wireHistory.add(envelopedItem(call, denied, deniedId, envelopeWindowTokens, ledger, budgetDiag))
            onToolResult(call.function.name, call.function.arguments, false, denied.text, emptyList())
            emit(AgentEvent.ToolEnd(call.function.name, false, 0))
            continue
        }

        // 参数级确认（1.23.40）：同一工具的不同参数风险不同（settings 的 temperature 与 base_url）。
        // 工具自己判断「这次调用要不要确认」，与工具级 ASK / 高危名单叠加生效。
        // 复用 canParallel 判定阶段已解析的结果（含 Fail-Closed 的 needsConfirmation），不重复计算。
        val info = parsedCalls[toolIndex]
        val callArgs = info.args
        val toolNeedsConfirm = info.needsConfirm

        // 高危工具（run_shell / device）：即使全局为「允许」也要确认（可在设置里关闭）。
        // 无人值守运行（子代理 / 定时任务）忽略「本次运行内总是允许」（1.23.50，WP-1.4 步骤 3）：
        // 那个名单是**用户在主会话里亲手点的**，没有理由外溢到没人能看见确认浮层的运行中；
        // 更关键的是，一旦将来有人把父会话的名单传下来，判定顺序会让它以「已允许」身份
        // 直接执行高危工具——把 autoDenyConfirmation 放到前面，这条旁路就不成立。
        val sessionAllowed = !autoDenyConfirmation && call.function.name in sessionApproved
        val forcedHighRisk = settings.confirmHighRisk &&
            permission == ToolPermission.ALLOW &&
            HighRiskTools.isHighRisk(call.function.name)
        val forcedToolConfirm = toolNeedsConfirm
        val isActivatorMetaTool = call.function.name == ToolSchemaGroups.ACTIVATE_TOOLS_NAME
        val needsConfirmation = !isActivatorMetaTool &&
            (permission == ToolPermission.ASK || forcedHighRisk || forcedToolConfirm) &&
            !sessionAllowed &&
            !browserSiteAllowed(call.function.name)

        if (needsConfirmation) {
            if (autoDenyConfirmation) {
                // 子代理里没人能点确认：直接拒绝并把原因回给模型
                val refusal = ToolResult.error("当前为无人值守运行（子代理/定时任务），无法确认，已自动拒绝 ${call.function.name}")
                val refusalId = recordTool(sessionId, assistantMessageId, call, refusal, 0, TOOL_DECISION_AUTO_DENY)
                wireHistory.add(envelopedItem(call, refusal, refusalId, envelopeWindowTokens, ledger, budgetDiag))
                onToolResult(call.function.name, call.function.arguments, false, refusal.text, emptyList())
                emit(AgentEvent.ToolEnd(call.function.name, false, 0))
                continue
            }
            val decision = CompletableDeferred<ToolDecision>()
            // 文件类工具先算 diff 给用户看；算不出来（读盘失败/超大文件降级）不阻塞确认
            val diff = try {
                withContext(RunScopeElement(runScope)) { toolRegistry.preview(call.function.name, callArgs) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            emit(
                AgentEvent.ConfirmTool(
                    name = call.function.name,
                    argsJson = call.function.arguments,
                    respond = { decision.complete(it) },
                    diffPreview = diff,
                    perCallOnly = toolRegistry.confirmPerCall(call.function.name)
                )
            )

            when (decision.await()) {
                ToolDecision.DENY -> {
                    val refusal = ToolResult.error("用户已拒绝执行 ${call.function.name}")
                    val refusalId = recordTool(sessionId, assistantMessageId, call, refusal, 0, TOOL_DECISION_USER_DENY)
                    wireHistory.add(envelopedItem(call, refusal, refusalId, envelopeWindowTokens, ledger, budgetDiag))
                    onToolResult(call.function.name, call.function.arguments, false, refusal.text, emptyList())
                    emit(AgentEvent.ToolEnd(call.function.name, false, 0))
                    continue
                }
                ToolDecision.ALLOW_FOR_SESSION -> {
                    // 设置类工具按次确认：不写入「本会话总是允许」，否则一次放行会把整类设置放开。
                    if (!toolRegistry.confirmPerCall(call.function.name)) {
                        sessionApproved.add(call.function.name)
                    }
                    decisionSource = TOOL_DECISION_SESSION_ALLOW
                }
                ToolDecision.ALLOW_ONCE -> decisionSource = TOOL_DECISION_USER_ALLOW
            }
        }

        emit(AgentEvent.ToolStart(call.function.name, call.function.arguments))

        val startedAt = clock()
        val result = withSubAgentOwner(assistantMessageId, runScope) {
            invokeToolWithHeartbeat(onToolHeartbeat, settings, call, readCache, onActivateLazyGroups)
        }
        val elapsed = clock() - startedAt

        // 装饰器链（1.23.105）：与并行分支同位置、同语义——在落库/回灌之前。
        val decorated = decorators.decorateSafely(
            DecoratorContext(call.function.name, call.function.arguments, sessionId, injectedKeys),
            result
        )

        val persistedId = recordTool(sessionId, assistantMessageId, call, decorated, elapsed, decisionSource)

        wireHistory.add(envelopedItem(call, decorated, persistedId, envelopeWindowTokens, ledger, budgetDiag))

        onToolResult(call.function.name, call.function.arguments, !decorated.isError, decorated.text, decorated.attachments)

        emit(AgentEvent.ToolEnd(call.function.name, !decorated.isError, elapsed))
    }
    }
        // 熔断只体现为「交付文案升级 + 错误日志」，不往 wireHistory 注入额外消息：
        // 注入的旁注不落库，会破坏 `生成与回灌逐字一致` 的不变量（前缀缓存从该点整段失效），
        // 恢复会话后也会凭空消失。模型每条耗尽结果都能读到停止指令，信号已经足够强。
        // 轮次之间再按预算收一次：本次 run 会跑几十轮，每轮都往 wireHistory 追加
        // assistant(tool_calls) + tool 结果，只在开跑前裁一次的话长任务必然膨胀到 400。
        // 1.21.13 起优先原地压缩老工具输出（条数不变、前缀缓存保住），压不回去才裁头。
        // 1.21.34（RC3）：发生了裁头（条数变少）→ 读缓存占位承诺失效，全部作废允许重读。
        // 工具轮间裁剪也必须考虑备用模型，否则轮间增长会重新突破备用模型窗口。
        val budget = resolveRequestChainContextBudget(settings).historyChars
        val sizeBefore = wireHistory.size
        val trimmed = spillHistoryItemsToBudget(
            wireHistory,
            budget,
            MIN_RECENT_MESSAGES,
            outputPolicyFor = { name -> toolRegistry.outputPolicy(name) }
        ) ?: trimHistoryItemsByBudget(
                wireHistory, budget, MIN_RECENT_MESSAGES,
                floorChars = historyTrimFloorChars(budget),
                pinUserText = taskUserText
            )
        if (trimmed.size < sizeBefore) {
            readCache.clear()
            // 诊断（1.23.9）：「模型忘了任务」类问题的直接证据——裁了多少、任务原文是否还在窗口里。
            val taskKept = !taskUserText.isNullOrBlank() &&
                trimmed.any { isTaskUserItem(it, taskUserText) }
            AppLog.info(
                "context",
                "轮间裁头 $sizeBefore→${trimmed.size} 条，预算 $budget 字符，任务原文" +
                    if (taskUserText.isNullOrBlank()) "未提供" else if (taskKept) "仍在窗口" else "已被裁出"
            )
        }
        // 原地替换以保持调用方持有的同一个列表实例。这里不能按 size 判断是否变化：
        // 压缩不改变条数，比 size 会漏掉整次压缩（缓存前缀优化等于白做）。
        wireHistory.clear()
        wireHistory.addAll(trimmed)
    }

    /**
     * 保存一条工具调用结果（工具调用记录 + tool 角色消息各写一条）。
     * 返回 tool 消息的落库 id（1.23.33：作为完整结果引用 msg#id）；
     * 父消息已被并发删除时返回 null（引用不可用，envelope 降级为 TRUNCATE 并告警）。
     */
    internal suspend fun recordTool(
        sessionId: Long,
        messageId: Long,
        call: WireToolCall,
        result: ToolResult,
        elapsedMs: Long,
        // 这次调用的权限决策来源（TOOL_DECISION_* 常量），只落库、不参与判定。
        decision: String = TOOL_DECISION_UNKNOWN
    ): Long? {
        val persist: suspend () -> Long = {
            // 供应商没给调用 id（个别兼容实现返回空串）时不能靠 id 回填：正文只留在
            // tool_calls 这一行（旧行为），否则这条记录永远读不到内容。
            val callId = call.id
            toolCallDao.insert(
                ToolCallEntity(
                    messageId = messageId,
                    name = call.function.name,
                    argsJson = call.function.arguments,
                    // 正文只写 messages 一处（1.23.45）：这里留空，读取时按 toolCallId 回查。
                    // 工具输出往往是库里最大的文本，双写等于每轮多存一份。
                    resultText = if (callId.isBlank()) result.text else "",
                    ok = !result.isError,
                    elapsedMs = elapsedMs,
                    createdAt = clock(),
                    decision = decision,
                    toolCallId = callId
                )
            )

            messageDao.insert(
                MessageEntity(
                    sessionId = sessionId,
                    role = ROLE_TOOL,
                    content = result.text,
                    toolCallsJson = null,
                    toolCallId = call.id,
                    name = call.function.name,
                    model = null,
                    status = if (result.isError) STATUS_ERROR else STATUS_OK,
                    // 附件必须落库：截屏缩略图与跨轮的视觉注入都从这条记录里读图
                    attachmentsJson = encodeAttachments(result.attachments),
                    createdAt = clock()
                )
            )
        }

        val db = database
        return if (db == null) {
            // 子代理与纯 JVM 测试使用 InMemoryChatStore，没有 Room 外键并发问题。
            persist()
        } else {
            // 删除消息/会话可能与工具执行同时发生。把父消息校验、tool_calls 与 tool 结果
            // 放进一个 Room 事务：删除先发生则跳过；写入先发生则由外键级联一起删除。
            // 这样不吞普通数据库错误，也不会留下半条工具记录。
            db.withTransaction {
                if (messageDao.findById(messageId) != null) persist() else null
            }
        }
    }

    /** 1.23.33：统一走信封渲染；引用取落库 id，元数据取工具自描述（缺省安全回落）。 */
    private fun envelopedItem(
        call: WireToolCall,
        result: ToolResult,
        persistedMessageId: Long?,
        windowTokens: Int,
        ledger: ToolOutputBudgetLedger? = null,
        budgetDiag: String = ""
    ): HistoryItem = toolItemEnveloped(
        call = call,
        result = result,
        outputPolicy = toolRegistry.outputPolicy(call.function.name),
        outputMetadata = toolRegistry.outputMetadata(call.function.name),
        fullResultRef = persistedMessageId?.let { ToolResultRefs.of(it) },
        windowTokens = windowTokens,
        ledger = ledger,
        // 策略选择可观测（1.23.34，3.6）：只记数值与策略名，不记结果正文。
        onRendered = { rendered ->
            val remaining = ledger?.snapshot()
            val streak = ledger?.exhaustionStreak() ?: 0
            // 预算耗尽退化（只发最短提示、无结构化摘要）必须在日志里可见：
            // 这是「模型看到工具返回近乎空」的直接证据，info 级的 strategy 行不足以让人发现。
            if (rendered.strategy == ToolOutputStrategy.SUMMARY && rendered.meta == null) {
                if (streak >= EXHAUSTION_BREAKER_THRESHOLD) {
                    // 熔断已生效（1.23.38）：交付文案不再是「去 recall_history 读」，
                    // 而是明确要求停止调用工具——否则模型会一直换招到轮次上限。
                    AppLog.error(
                        "tool-output",
                        "上下文熔断：连续 $streak 条工具结果只剩最短提示，已要求模型停止调用工具并总结；" +
                            "工具 ${call.function.name} result_chars=${result.text.length}"
                    )
                } else {
                    AppLog.error(
                        "tool-output",
                        "上下文预算耗尽：工具 ${call.function.name} 结果仅交付最短提示 " +
                            "result_chars=${result.text.length} delivered_chars=${rendered.text.length} " +
                            "$budgetDiag；请检查系统提示/工具 schema/历史是否占满输入额度"
                    )
                }
            }
            AppLog.info(
                "tool-output",
                "strategy=${rendered.strategy} tool=${call.function.name} result_chars=${result.text.length} " +
                    "delivered_chars=${rendered.text.length} " +
                    "remaining_chars=${remaining?.remainingChars ?: "unbounded"} " +
                    "remaining_tokens=${remaining?.remainingTokens ?: "unbounded"}"
            )
        }
    )

    internal fun outputPolicy(name: String?): ToolOutputPolicy = toolRegistry.outputPolicy(name)

    internal fun outputMetadata(name: String?): ToolOutputMetadata = toolRegistry.outputMetadata(name)

    internal fun toolSchemas(
        settings: AppSettings,
        allowedGroups: Set<String>? = null,
        activeLazyGroups: Set<String> = emptySet(),
        includeLazyActivator: Boolean = false
    ): List<WireTool> {
        val enabled = settings.enabledTools
        val sorted = toolRegistry.all().filter { it.name in enabled }.map { tool ->
            WireTool(
                function = WireFunctionSpec(
                    name = tool.name,
                    description = tool.description,
                    parameters = normalizeToolSchema(tool.parametersSchema())
                )
            )
        }.sortedBy { it.function?.name ?: it.type }
        // 懒加载开关开启时，deep/demo 及低频内置组默认不注入固定段；预算计算与实际上发走同一口径。
        val visible = ToolSchemaGroups.filterByGroups(
            sorted,
            allowedGroups,
            lazyGroupsDefaultOff = settings.lazyPluginSchemas,
            activeLazyGroups = activeLazyGroups
        )
        if (!includeLazyActivator || !settings.lazyPluginSchemas) return visible
        val visibleNames = visible.mapNotNull { it.function?.name }.toSet()
        val hiddenTools = sorted.filter { it.function?.name !in visibleNames }
        if (hiddenTools.isEmpty()) return visible
        return visible + ToolSchemaGroups.buildActivatorTool(hiddenTools)
    }

    /**
     * 带读缓存与写失效的执行入口（串行/并行两条路径共用）。
     *
     * 重复读同一文件时不再下发第二份全文：历史里已经有一份，再塞一份只会挤掉更早的
     * 关键信息。写类调用会作废对应路径的读缓存，避免模型读到写之前的旧内容。
     *
     * 启用集校验也在这里做一次：模型偶尔会凭历史幻造出未启用的工具名
     * （子代理也可能试图再派子代理），没有这道校验就会绕过设置里的开关。
     */
    /**
     * 执行工具时挂上 [SubAgentOwner]：让子代理能反查到「自己被哪条消息派出去」。
     *
     * 只在工具真正执行的那一层生效（不含参数解析与读缓存判定），
     * 子代理内部再调工具不带 owner —— 一层限制下也不会有嵌套子代理。
     */
    private suspend fun <T> withSubAgentOwner(
        messageId: Long,
        runScope: RunScope,
        block: suspend () -> T
    ): T = withContext(SubAgentOwner(messageId) + RunScopeElement(runScope)) { block() }

    /**
     * 带执行期心跳的工具调用（1.23.115）。
     *
     * 只在工具真正执行（[invokeToolCached]）期间起一个定时协程，每 [heartbeatIntervalMs]
     * 调一次 [onToolHeartbeat]；工具返回即取消定时器。心跳不产生任何 AgentEvent，
     * 只让上层「这条 run 还活着」的判断不被长工具饿死（见 executeToolCalls 的
     * onToolHeartbeat 参数说明）。[heartbeatIntervalMs] ≤ 0 表示不启用（测试用）。
     */
    private suspend fun invokeToolWithHeartbeat(
        onToolHeartbeat: () -> Unit,
        settings: AppSettings,
        call: WireToolCall,
        readCache: ReadCache,
        onActivateLazyGroups: (Set<String>) -> Unit = {}
    ): ToolResult {
        if (heartbeatIntervalMs <= 0L) return invokeToolCached(settings, call, readCache, onActivateLazyGroups)
        return coroutineScope {
            val ticker = launch {
                while (true) {
                    delay(heartbeatIntervalMs)
                    runCatching { onToolHeartbeat() }
                }
            }
            try {
                invokeToolCached(settings, call, readCache, onActivateLazyGroups)
            } finally {
                ticker.cancel()
            }
        }
    }

    internal suspend fun invokeToolCached(
        settings: AppSettings,
        call: WireToolCall,
        readCache: ReadCache,
        onActivateLazyGroups: (Set<String>) -> Unit = {}
    ): ToolResult {
        if (call.function.name == ToolSchemaGroups.ACTIVATE_TOOLS_NAME) {
            return invokeActivateTools(settings, call.function.arguments, onActivateLazyGroups)
        }
        if (call.function.name !in settings.enabledTools) {
            return ToolResult.error("工具 ${call.function.name} 未启用，已拒绝执行（如需使用请先在设置中启用）")
        }
        val args = parseArgs(call.function.arguments).getOrElse { e ->
            return ToolResult.error(e.message ?: "参数 JSON 非法")
        }

        val repeated = readCache.alreadyDelivered(call.function.name, args)
        if (repeated && isReadCacheableTool(call.function.name)) {
            // 命中未失效的读缓存：直接短路返回占位，避免重复做磁盘 IO 或全文正则扫描。
            val target = (args["path"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?: (args["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?: ""
            return ToolResult.ok(repeatedReadNotice(call.function.name, target))
        }
        // 信任等级必须在 invoke 之前取：invoke 之后工具可能已被卸载（插件/MCP 热更新），
        // 那时再按名字查会回落成「可信」，围栏就漏了。
        val trust = toolRegistry.trust(call.function.name)
        val result = toolRegistry.invoke(call.function.name, args)

        if (!result.isError) {
            readCache.markDelivered(call.function.name, args)
            readCache.invalidateByWrite(call.function.name, args)
            // 覆盖导入同名技能后，技能正文本缓存必须作废：skill 键的第 [1] 段是技能名而非路径，
            // invalidatedByWrite 按路径前缀匹配认不出，只能整类清（技能正文小，重读代价可忽略）
            if (call.function.name == "install_skill" || call.function.name == "manage_skill") readCache.invalidateSkill()
        }
        // 不可信内容围栏（1.23.44）：在工具执行出口统一施加，随后由 recordTool 原样落库，
        // 因此本轮回灌与重启后按 DB 重建逐字一致（前缀缓存不失效）。
        // 只围成功结果：失败文本是宿主写的错因（「工具超时」「未注册」），围起来只会误导模型。
        return if (trust == ToolTrust.UNTRUSTED && !result.isError) {
            result.copy(text = ToolTrustFence.fence(call.function.name, result.text))
        } else {
            result
        }
    }

    /**
     * 参数 JSON 解析。非法 JSON 不再静默降级成空参——那样模型收到的是「缺少参数」，
     * 完全看不出是参数本身写错了；直接把解析错误作为工具结果回灌，模型能自己纠正。
     */
    private fun invokeActivateTools(
        settings: AppSettings,
        rawArgs: String,
        onActivateLazyGroups: (Set<String>) -> Unit
    ): ToolResult {
        val args = parseArgs(rawArgs).getOrElse { e ->
            return ToolResult.error(e.message ?: "参数 JSON 非法")
        }
        val requested = buildList {
            fun collect(key: String) {
                when (val elem = args[key]) {
                    is JsonArray -> elem.forEach { item ->
                        (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                    }
                    is JsonPrimitive -> elem.contentOrNull.orEmpty()
                        .split(',', '，', ' ', ';', '；')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .forEach(::add)
                    else -> Unit
                }
            }
            collect("tools")
            collect("groups")
            collect("tool")
            collect("name")
        }
        val registeredEnabled = toolRegistry.all().map { it.name }.filter { it in settings.enabledTools }.toSet()
        if (requested.isEmpty()) {
            val available = registeredEnabled.filter { ToolSchemaGroups.groupOf(it) in ToolSchemaGroups.LAZY_GROUPS }.sorted()
            return ToolResult.error(
                if (available.isEmpty()) "当前没有需要按需激活的已启用工具"
                else "请通过 tools 参数指定要激活的工具名或分组名。当前可激活工具：${available.joinToString(", ")}"
            )
        }
        val matchedGroups = ToolSchemaGroups.resolveGroupsToActivate(requested, registeredEnabled)
        if (matchedGroups.isEmpty()) {
            val available = registeredEnabled.filter { ToolSchemaGroups.groupOf(it) in ToolSchemaGroups.LAZY_GROUPS }.sorted()
            return ToolResult.error(
                if (available.isEmpty()) "当前没有可激活的已启用懒加载工具"
                else "未匹配到可激活的工具（${requested.joinToString(", ")}）。当前可激活工具：${available.joinToString(", ")}"
            )
        }
        onActivateLazyGroups(matchedGroups)
        val activatedTools = registeredEnabled
            .filter { ToolSchemaGroups.groupOf(it) in matchedGroups }
            .sorted()
        return ToolResult.ok(
            "已激活工具组：${matchedGroups.joinToString(", ")}；现已加载可调用工具：${activatedTools.joinToString(", ")}。请在下一轮直接调用所需工具。"
        )
    }

    internal fun parseArgs(raw: String): Result<JsonObject> =
        runCatching {
            if (raw.isBlank()) {
                JsonObject(emptyMap())
            } else {
                val element = json.parseToJsonElement(raw)
                if (element !is JsonObject) {
                    error("参数必须是 JSON 对象，实际是 ${element::class.simpleName}")
                } else {
                    element
                }
            }
        }.recoverCatching { e ->
            throw IllegalArgumentException(
                "参数 JSON 非法：${e.message ?: e::class.simpleName}（收到：${raw.take(200)}）",
                e
            )
        }

    /** 本轮每个 tool_call 的参数解析 + 参数级确认快照；并行/串行两分支共用。 */
    private class ParsedCallInfo(
        val args: JsonObject,
        val parseOk: Boolean,
        val needsConfirm: Boolean
    )

    private companion object {
        val json = WireJson.parsing

        /** 心跳间隔：远小于看门狗 120s 空闲窗口（15s 巡检），保证长工具不会被误杀。 */
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 30_000L
    }
}
