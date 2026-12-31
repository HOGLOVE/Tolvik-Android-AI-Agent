package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.task.TaskSnapshot
import com.mobileagent.model.AppSettings
import com.mobileagent.model.decodeAttachments
import com.mobileagent.model.normalizeToolSchema
import com.mobileagent.model.encodeAttachments
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.STATUS_STREAMING
import com.mobileagent.model.replayReasoningFor
import com.mobileagent.model.runOverride
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.HttpClients
import com.mobileagent.net.ApiKeyPoolClient
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.StreamOptions
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireTool
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireUsage
import com.mobileagent.net.NativeToolAdapters
import com.mobileagent.net.ToolTransport
import com.mobileagent.net.ToolTransportDecision
import com.mobileagent.net.ToolTransportPolicy
import com.mobileagent.net.sanitizedSnapshot
import com.mobileagent.net.RequestTraceRecord
import com.mobileagent.net.RequestTracer
import com.mobileagent.net.classifyRequestError
import com.mobileagent.net.sanitizeEndpoint
import com.mobileagent.net.sanitizeTraceText
import com.mobileagent.util.AppLog
import com.mobileagent.util.runCatchingCancellable
import com.mobileagent.util.parseHeaders
import com.mobileagent.util.humanizeError
import com.mobileagent.net.reasoningEffortFor
import com.mobileagent.net.resolveReasoningEffort
import com.mobileagent.net.resolveModelCapabilities
import com.mobileagent.net.supportsImageInput
import com.mobileagent.net.ResolvedModelCapabilities
import com.mobileagent.net.requiresReasoningReplay
import com.mobileagent.net.shouldStripParams
import com.mobileagent.net.supportsTemperature
import com.mobileagent.net.decodeWireToolCalls
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
import com.mobileagent.model.ToolTransportPreference


/**
 * 单轮请求执行器（第 4 阶段从 [AgentRunner] 抽出的 RoundExecutor）。
 *
 * 职责边界：封装 requestRound 的完整一轮请求链路——模型候选链（主模型 + 备用模型）、
 * 通道选择、请求构建、预检超限降档/历史降级、重试退避与反应式去参、流式/非流式收集。
 *
 * 行为与抽取前逐行一致：调用方（[AgentRunner.run]）仍负责 catch 收尾与记账；
 * 本类只抛异常、不改消息终态（流式终态由 [writeStreamingTerminal] 兜底）。
 * 前缀缓存不变量不变：请求由 [PromptBuilder] 组装，observeHashes 仍在本轮请求构造后调用。
 */
/**
 * 单轮请求的可变进度：换备用模型后 [usedModel] 要跟着变，token 统计按它记账。
 *
 * [stripParams] 是反应式降级标记：服务端以 400 明确拒绝 temperature / reasoning_effort 后置位，
 * 此后本轮的请求体不再带这两个字段。置位即终态，用于保证只降级一次、不形成重发循环。
 */
internal class RequestProgress(
    var attempt: Int = 0,
    var modelIndex: Int = 0,
    var usedModel: String,
    var stripParams: Boolean = false
) {
    // ---- 预算闭环计量（1.23.34 最终修复，任务书 5）----
    /** 已真正发起传输的尝试次数（含失败/取消）；0 = 本轮尚未发送任何请求。 */
    var dispatchedAttempts: Int = 0
    /** 当前在途尝试的输入估算（tokens）；尝试结束（成功/失败入账/4xx 拒绝）即清零。 */
    var inflightPromptEstimate: Int = 0
    /** 已发送但失败且无可靠 usage 的尝试累计输入估算（重试独立计量，不清零）。 */
    var estimatedSpentPromptTokens: Int = 0
    /** 同上，输出侧估算（按已收到的流式正文，走 RequestBudget 统一口径）。 */
    var estimatedSpentCompletionTokens: Int = 0
    /** 当前尝试已收到的流式正文字符数（中途取消/失败时保守结算的依据）。 */
    var partialCompletionChars: Int = 0
    /** 当前尝试已收到的 reasoning 增量字符数（A2：有增量就不自动重试，避免重复输出）。 */
    var partialReasoningChars: Int = 0
    // ---- 团队预算观测（任务书 5）：本轮预留申请/批准/在途快照 ----
    var budgetRequestedTokens: Int? = null
    var budgetGrantedTokens: Int? = null
    var budgetInFlightTokens: Int? = null
}


internal class RoundExecutor(
    private val messageDao: MessageDao,
    private val clock: () -> Long,
    private val texts: AgentTexts,
    private val clientFactory: (baseUrl: String, apiKey: String, apiPath: String, headers: Map<String, String>) -> OpenAiClient,
    private val settingsClientFactory: ((AppSettings) -> OpenAiClient)?,
    /** 提示词装配（PromptBuilder）：buildMessages 与缓存前缀哈希观测。 */
    private val promptBuilder: PromptBuilder = PromptBuilder(),
    /** 瞬时断网（如 Broken pipe）重试前的连接池清理钩子；默认清空全局共享空闲连接池。 */
    private val onTransientNetworkDrop: () -> Unit = { HttpClients.evictIdleConnections() }
) {

    /**
     * 发起一轮对话请求，并在网络类异常时按退避重试、重试耗尽后换备用模型。
     *
     * 从 [run] 里抽出来只为拆行数：重试预算判定、正文清空时机、Delta 节流条件
     * 与原实现逐行一致。调用方仍负责 catch 收尾（取消/失败/记账），因此这里
     * 只抛异常、不做任何消息状态变更。
     */
    suspend fun execute(
        assistantMessageId: Long,
        requestStartedAt: Long,
        settings: AppSettings,
        wireHistory: List<HistoryItem>,
        personaPrompt: String?,
        memories: List<String>,
        contextSummary: String?,
        carryOverSnapshot: TaskSnapshot?,
        userText: String,
        toolSchemas: List<WireTool>,
        client: OpenAiClient,
        progress: RequestProgress,
        emitDelta: suspend (String) -> Unit,
        /** 事件出口：requestRound 是普通 suspend 函数，事件须经此回调转发给外层 Flow。 */
        emitEvent: suspend (AgentEvent) -> Unit,
        outputLanguageInstruction: String? = null,
        /** 任务状态块正文；null = 本轮不注入。run 每轮按裁剪后的历史重新计算。 */
        taskAnchorText: String? = null,
        /** 思考过程回传开关（run() 按 provider 与模型能力算好后传入；1.23.31 版本曾误用 run 局部变量导致编译失败）。 */
        replayReasoning: Boolean = false,
        /** 通用请求快照链 ID（1.23.32）：由 run 每轮生成，重试/换模型共享。 */
        traceRequestId: String = "",
        /**
         * 本轮输出硬上限（1.23.34 最终预算闭环修复，任务书 4）：由 run 按原子预留批准额度
         * 与成员剩余输出预算算出；这里再与当前模型的 maxOutputTokens（含用户覆盖）取小。
         * null = 主会话/不限预算旧行为（省略 max_tokens）。
         */
        maxOutputTokens: Int? = null,
        /** 本轮相关技能的注入文本（1.23.97）；null = 不注入。见 [run] 的同名参数说明。 */
        skillRelevantText: String? = null,
        /**
         * 超限降级的水位回调（1.23.118）：降级成功时把水位回写会话，
         * 使下一轮装配按水位丢弃同一段历史，不再重复撞墙。
         * 默认空实现 = 不持久化（子代理、单测直调），旧行为不变。
         */
        onHistoryWatermark: suspend (String) -> Unit = {},
        onHistoryDegraded: (List<HistoryItem>) -> Unit = {},
        /**
         * 超限判失败前把「本轮已自动降到哪一档」回写会话（1.23.118）。
         *
         * 调用点只在下面那个「降到底仍超限」的 else 分支：降档已经试过且确实降了
         * （[downgradedEffort] 非空），此时把结果写进会话的 `thinkingOverride`，
         * 用户按错误提示「再发一次」时下一轮直接以更低档位起算，不必重复撞墙。
         *
         * 默认空实现 = 不写库（子代理、单测直调），旧行为不变。
         */
        onPersistDowngradedEffort: suspend (String) -> Unit = {},
        sessionId: Long? = null,
        prefixCacheWatcher: PrefixCacheWatcher? = null,
        extraMemories: List<String> = emptyList(),
        insertAnchorAtTail: Boolean = false,
        deltaSkillText: String? = null
    ): RoundOutcome {
        // 主模型重试耗尽后，若配了备用模型则再试一轮。
        // 若本轮含图片，已明确声明不支持 image 输入的模型不进入候选链；未知模态仍兼容保留。
        val hasImageInput = wireHistory.any { it.images.isNotEmpty() }
        val requestedModelSettings = requestModelSettings(settings)
        val modelSettings = if (hasImageInput) requestedModelSettings.filter { candidate ->
            // 1.23.34：统一元数据解析（用户覆盖 > Provider > 目录 > 默认放行）。
            supportsImageInput(resolveModelCapabilities(candidate))
        } else requestedModelSettings
        if (modelSettings.isEmpty()) {
            throw IllegalArgumentException(
                "当前主模型和备用模型均未声明支持图片输入。请切换支持 image 输入的模型，或移除图片附件后重试。"
            )
        }
        val models = modelSettings.map { it.model }
        var result: RoundOutcome? = null
        // 网络类异常（连接中断/超时/重置）自动重试，带退避。
        // totalRequests 计入主模型重试与换备用模型后的全部请求，防止重试风暴打爆供应商。
        var totalRequests = 0
        while (result == null) {
            val activeSettings = modelSettings.getOrElse(progress.modelIndex) { settings }
            val model = activeSettings.model
            val activeClient = (if (progress.modelIndex == 0) client else
                settingsClientFactory?.invoke(activeSettings) ?: clientFactory(
                    activeSettings.baseUrl,
                    activeSettings.apiKey,
                    activeSettings.apiPath,
                    parseHeaders(activeSettings.extraHeaders)
                )).also { if (sessionId != null) (it as? ApiKeyPoolClient)?.bindSession(sessionId) }
            progress.usedModel = model
            // 预算判断统一交给 nextAttempt（catch 里），这里只计数，避免两处口径不一致
            totalRequests++
            // Provider-native tools are selected by adapter capabilities + transport policy.
            // The Agent loop does not encode provider names or protocol-specific exclusivity rules.
            val nativeAdapter = NativeToolAdapters.find(activeSettings.providerId)
            val replayNativeToolTraces = nativeAdapter?.let { adapter ->
                adapter.supportsEndpoint(activeSettings.baseUrl, activeSettings.apiPath) &&
                    adapter.declarations(model).isNotEmpty()
            } == true
            val nativeDeclarations = if (settings.searchEnabled && replayNativeToolTraces) {
                nativeAdapter?.declarations(model).orEmpty()
            } else emptyList()
            val nativeExclusive = nativeAdapter?.capabilities?.any { it.exclusiveWithFunctionTools } == true
            val transportPreference = if (settings.searchEnabled) {
                settings.toolTransportPreference
            } else {
                ToolTransportPreference.AUTO
            }
            val transportDecision = ToolTransportPolicy.select(
                functionToolCount = toolSchemas.size,
                nativeToolCount = nativeDeclarations.size,
                nativeExclusiveWithFunctions = nativeExclusive,
                preference = transportPreference
            )
            val selectedTransport = when (transportDecision) {
                is ToolTransportDecision.Selected -> transportDecision.transport
                is ToolTransportDecision.Rejected -> {
                    if (transportPreference == ToolTransportPreference.AUTO) {
                        AppLog.info("tools", "原生工具未选中，安全回退到本地函数工具：${transportDecision.reason}")
                        if (toolSchemas.isNotEmpty()) ToolTransport.LOCAL_FUNCTIONS else ToolTransport.NONE
                    } else {
                        throw IllegalStateException(transportDecision.reason)
                    }
                }
            }
            // 与 AnthropicMessageMapper 保持一致：确定性按工具名/类型排序，避免插件或 MCP 顺序波动撕裂 tools 前缀缓存。
            val selectedTools = when (selectedTransport) {
                ToolTransport.PROVIDER_NATIVE -> nativeDeclarations
                ToolTransport.LOCAL_FUNCTIONS -> toolSchemas
                ToolTransport.MIXED -> nativeDeclarations + toolSchemas
                ToolTransport.NONE -> emptyList()
            }.sortedBy { it.function?.name ?: it.type }
            AppLog.info(
                "tools",
                "工具传输通道=$selectedTransport preference=$transportPreference local=${toolSchemas.size} native=${nativeDeclarations.size}"
            )
            val activeResolved = resolveModelCapabilities(activeSettings)
            val activeModelCapabilities = activeResolved.capabilities
            if (wireHistory.any { it.images.isNotEmpty() } && !supportsImageInput(activeResolved)) {
                throw IllegalArgumentException(
                    "模型 $model 的能力目录未声明支持图片输入，已阻止发送图片内容。请切换支持 image 输入的模型，或移除图片附件。"
                )
            }
            val effectiveReasoningEffort = if (progress.stripParams) null else
                resolveReasoningEffort(
                    model, settings.thinkingLevel.wireValue, activeModelCapabilities
                )
            // 输出上限收敛（任务书 4.1/4.2）：本轮预算上限 ∩ 当前模型 maxOutputTokens。
            // 模型上限经统一元数据解析（用户覆盖 > Provider > 目录），用户输出限制即 USER 来源；
            // 备用模型切换后按备用模型能力重新取小。未知模型上限不额外放宽预算上限。
            // 字段映射沿用既有协议：OpenAI 兼容 max_tokens；Anthropic 适配器自行映射（含思考预算下限）。
            val modelMaxOutput = activeModelCapabilities?.maxOutputTokens?.takeIf { it > 0 }
            val effectiveMaxOutput = maxOutputTokens?.let { cap ->
                minOf(cap, modelMaxOutput ?: cap)
            }?.takeIf { it > 0 }
            // 1.23.36 修复（B）：请求构造抽成局部函数，预检超限时可换一份更短的历史重建，
            // 而不是把整轮对话判死（此前唯一出路是新建会话，用户历史仍在、再问一句仍超）。
            // buildMessages 是挂起函数（要读附件/图片），局部函数必须同为 suspend。
            suspend fun buildRequestFor(
                history: List<HistoryItem>,
                // 预检超限自动降档时传入降级后的档位；默认保持本轮解析结果不变。
                effort: String? = effectiveReasoningEffort
            ): ChatRequest = ChatRequest(
                model = model,
                messages = promptBuilder.buildMessages(
                    history,
                    personaPrompt,
                    settings.searchEnabled,
                    memories,
                    settings.deviceVision,
                    contextSummary,
                    carryOverSnapshot,
                    userText,
                    settings.verbosity,
                    outputLanguageInstruction,
                    settings.enabledTools.contains("run_shell") && selectedTransport != ToolTransport.PROVIDER_NATIVE,
                    taskAnchorText,
                    nativeToolsOnly = selectedTransport == ToolTransport.PROVIDER_NATIVE,
                    replayReasoning = replayReasoning,
                    replayNativeToolTraces = replayNativeToolTraces,
                    skillRelevantText = skillRelevantText,
                    extraMemories = extraMemories,
                    insertAnchorAtTail = insertAnchorAtTail,
                    readFileEnabled = settings.enabledTools.contains("read_file") && selectedTransport != ToolTransport.PROVIDER_NATIVE,
                    deltaSkillText = deltaSkillText
                ),
                // 推理模型锁参：kimi-k3 只收 temperature=1，发了 0.7 直接 400，省略字段让服务端用默认值。
                // progress.stripParams 是服务端 400 后的反应式降级：置位后本轮请求不再带这两个字段。
                temperature = if (!progress.stripParams && supportsTemperature(model)) settings.temperature else null,
                stream = settings.streamEnabled,
                tools = selectedTools.takeIf { it.isNotEmpty() },
                reasoningEffort = effort,
                // 预算闭环（任务书 4）：输出不仅事后收尾，请求侧也设硬上限，
                // 防止单轮/重试把子任务输出额度一次性打穿；null 时省略字段（旧行为）。
                maxTokens = effectiveMaxOutput,
                streamOptions = if (settings.streamEnabled) StreamOptions() else null,
                promptCacheKey = if (sessionId != null && isOfficialOpenAiHost(activeSettings.baseUrl)) {
                    "tolvik-s-$sessionId"
                } else {
                    null
                }
            )
            var request = buildRequestFor(wireHistory)
            // 1.23.34：窗口/输出上限与预算计划同源（统一元数据解析器），不再单独查缓存。
            val requestContextWindow = activeResolved.capabilities.contextWindowTokens?.takeIf { it > 0 } ?: 0
            fun estimateFor(req: ChatRequest): RequestBudgetEstimate? = if (requestContextWindow > 0) {
                RequestBudget.estimate(
                    req,
                    requestContextWindow,
                    // 输出预留按实际下发的 max_tokens 收敛（预检与请求同一口径，任务书 4）；
                    // 未设预算上限时沿用模型声明的 maxOutputTokens。
                    effectiveMaxOutput ?: activeModelCapabilities?.maxOutputTokens,
                    fallbackOutputReserve = RequestBudget.outputReserveFor(req.reasoningEffort)
                )
            } else null
            var budgetEstimate = estimateFor(request)
            // 预算超限自动降档（1.23.118）：超限时逐档下调思考档位重算——输出预留随档位下降
            // （high 32,768 → medium 16,384 → low 8,192），输入额度随之变大，能过就继续本轮；
            // 降到底仍超再走下面的历史降级。每次降一档都重新估算，不是一步跳到最低档：
            // 能停在较高档位就不牺牲思考深度。降档后的 effort 同时用于历史降级重建请求，
            // 避免两次重算口径不一致。
            var activeEffort = effectiveReasoningEffort
            var downgradedEffort: String? = null
            if (budgetEstimate?.exceeds == true) {
                var currentEffort = effectiveReasoningEffort
                while (budgetEstimate?.exceeds == true) {
                    val next = nextLowerReasoningEffort(currentEffort, model, activeModelCapabilities) ?: break
                    val lighter = buildRequestFor(wireHistory, next)
                    val lighterEstimate = estimateFor(lighter) ?: break
                    AppLog.info(
                        "request",
                        "budget: 超限自动降档——思考档位 ${currentEffort ?: "默认"}→$next，" +
                            "估算 ${lighterEstimate.estimatedInputTokens}/${lighterEstimate.allowedInputTokens} tokens " +
                            "(output reserve ${lighterEstimate.reservedOutputTokens}，" +
                            "serialized ${lighterEstimate.serializedChars} chars)" +
                            (if (lighterEstimate.exceeds) "，仍超限，继续降档" else "")
                    )
                    request = lighter
                    budgetEstimate = lighterEstimate
                    downgradedEffort = next
                    activeEffort = next
                    currentEffort = next
                }
            }
            // 1.23.36 修复（B）：预检超限先就地降级一次，仍超才判失败。
            // 此前直接抛 IllegalArgumentException，1.7% 的溢出就把整轮对话判死，
            // 而且历史仍在库里、下一句仍超，用户只能新建会话。
            if (budgetEstimate?.exceeds == true) {
                val overTokens = budgetEstimate.estimatedInputTokens - budgetEstimate.allowedInputTokens
                // 按时预检同一口径反算需要让出的字符数，额外留 256 字符缓冲。
                val needChars = RequestBudget.contentCharsForInputTokens(overTokens) + 256
                var degraded = degradeHistoryForBudget(wireHistory, needChars, replayReasoning)
                var retryEstimate = if (degraded.isEmpty()) {
                    null
                } else {
                    val shorter = buildRequestFor(degraded, activeEffort)
                    estimateFor(shorter)?.also { if (!it.exceeds) request = shorter }
                }
                // 第二档（1.23.118）：第一档要保留最近 6 条、且只丢到「刚好够」，
                // 长工具输出场景下这 6 条本身就超预算，第一档必然无解。
                // 此时再压一档到只保留最近 2 条（仍是配对完整的尾部），仍超才判失败。
                if (retryEstimate == null || retryEstimate.exceeds) {
                    val deeper = degradeHistoryForBudget(wireHistory, needChars, replayReasoning, minRecent = 2)
                    if (deeper.isNotEmpty() && deeper.size < (degraded.size.takeIf { it > 0 } ?: wireHistory.size)) {
                        val shorter = buildRequestFor(deeper, activeEffort)
                        val deeperEstimate = estimateFor(shorter)
                        if (deeperEstimate != null && (retryEstimate == null || deeperEstimate.estimatedInputTokens < retryEstimate.estimatedInputTokens)) {
                            AppLog.info(
                                "request",
                                "budget: 第二档降级——保留最近 2 条，丢弃 ${wireHistory.size - deeper.size} 条历史，" +
                                    "估算 ${deeperEstimate.estimatedInputTokens}/${deeperEstimate.allowedInputTokens} tokens"
                            )
                            degraded = deeper
                            retryEstimate = deeperEstimate
                            if (!deeperEstimate.exceeds) request = shorter
                        }
                    }
                }
                if (retryEstimate != null && !retryEstimate.exceeds) {
                    AppLog.info(
                        "request",
                        "budget: 超限降级——丢弃最老 ${wireHistory.size - degraded.size} 条历史，估算 " +
                            "${retryEstimate.estimatedInputTokens}/${retryEstimate.allowedInputTokens} tokens " +
                            "(serialized ${retryEstimate.serializedChars} chars)"
                    )
                    budgetEstimate = retryEstimate
                    // 1.23.118：把本次降级的水位回写会话，下一轮装配直接沿用——
                    // 否则下一轮从 DB 重读完整历史，同一批消息再次超限，永远失败。
                    val watermark = degradeHistoryWatermark(wireHistory, degraded)
                    onHistoryDegraded(degraded)
                    watermark?.let { onHistoryWatermark(it) }
                } else {
                    val shown = retryEstimate ?: budgetEstimate
                    val downgradeNote = if (downgradedEffort != null) {
                        "已尝试自动降档（思考档位 ${effectiveReasoningEffort ?: "默认"}→$downgradedEffort）" +
                            "并压缩最老历史仍不足"
                    } else {
                        "已压缩最老历史仍不足（当前思考档位无法再自动降档）"
                    }
                    // 1.23.118：降档确实发生过（降到底仍超）就把结果写进会话的 thinkingOverride，
                    // 用户按提示「再发一次」时下一轮直接以更低档位起算，不再重复撞同一堵墙。
                    // 只写「确实降过」的档位：没降过就写等于伪造一次用户没做过的设置变更。
                    if (downgradedEffort != null) {
                        try {
                            onPersistDowngradedEffort(downgradedEffort)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            AppLog.error("request", "budget: 回写降档档位失败（不影响本轮报错）", error)
                        }
                    }
                    throw IllegalArgumentException(
                        "本轮请求估算约 ${shown.estimatedInputTokens} tokens，超过模型输入预算 " +
                            "${shown.allowedInputTokens} tokens（上下文 ${shown.contextWindowTokens}，" +
                            "预留输出 ${shown.reservedOutputTokens}，安全余量 ${shown.safetyMarginTokens}）。" +
                            "$downgradeNote。" +
                            "可依次尝试：① 把思考档位调低一档后重发（本会话已自动记住，再发一次即生效）；" +
                            "② 停用部分插件（当前 ${selectedTools.size} 个工具约占 ${toolSchemaChars(selectedTools)} 字符）；" +
                            "③ 在设置里确认上下文窗口与最大输出 tokens；④ 新建会话。"
                    )
                }
            }
            promptBuilder.observeHashes(request, prefixCacheWatcher)
            val requestSnapshot = request.sanitizedSnapshot()
            AppLog.info("request", "snapshot: ${requestSnapshot.render()}")
            // 通用请求快照（1.23.32）：记录最终生效参数（区别于用户设置）。
            if (traceRequestId.isNotBlank()) {
                RequestTracer.recordBuilt(
                    RequestTraceRecord(
                        requestId = traceRequestId,
                        attempt = progress.attempt,
                        modelIndex = progress.modelIndex,
                        stage = "built",
                        provider = activeSettings.providerId,
                        endpoint = sanitizeEndpoint(activeSettings.apiPath),
                        model = model,
                        reasoningEffort = request.reasoningEffort,
                        thinking = request.reasoningEffort != null,
                        temperature = request.temperature,
                        maxTokens = request.maxTokens,
                        toolsPresent = !request.tools.isNullOrEmpty(),
                        toolCount = request.tools?.size ?: 0,
                        stream = request.stream,
                        inputEstimateChars = requestSnapshot.estimatedInputChars,
                        inputEstimateTokens = requestSnapshot.estimatedInputTokens,
                        contextWindowTokens = requestContextWindow.takeIf { it > 0 },
                        windowSource = activeResolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW).name.lowercase(),
                        outputReserveTokens = budgetEstimate?.reservedOutputTokens,
                        budgetRemainingTokens = budgetEstimate?.let {
                            (it.allowedInputTokens - it.estimatedInputTokens).coerceAtLeast(0)
                        },
                        inputBudgetTokens = budgetEstimate?.allowedInputTokens,
                        safetyMarginTokens = budgetEstimate?.safetyMarginTokens,
                        budgetSources = activeResolved.sourceSummary(),
                        budgetSummary = budgetEstimate?.let {
                            "window=${it.contextWindowTokens} reserve=${it.reservedOutputTokens} " +
                                "margin=${it.safetyMarginTokens} input_budget=${it.allowedInputTokens} " +
                                "estimated=${it.estimatedInputTokens} images=${it.estimatedImageTokens} " +
                                "remaining=${(it.allowedInputTokens - it.estimatedInputTokens).coerceAtLeast(0)} " +
                                "estimate=2.5chars/token+margin5%"
                        },
                        budgetRequestedTokens = progress.budgetRequestedTokens,
                        budgetGrantedTokens = progress.budgetGrantedTokens,
                        budgetInFlightTokens = progress.budgetInFlightTokens,
                        retryCount = progress.attempt,
                        userTemperature = settings.temperature,
                        userThinkingLevel = settings.thinkingLevel.name,
                        userStream = settings.streamEnabled
                    )
                )
            }
            if (budgetEstimate != null) {
                AppLog.info(
                    "request",
                    "budget: ${budgetEstimate.estimatedInputTokens}/${budgetEstimate.contextWindowTokens} tokens " +
                        "(output reserve ${budgetEstimate.reservedOutputTokens}, safety margin ${budgetEstimate.safetyMarginTokens}, " +
                        "serialized ${budgetEstimate.serializedChars} chars, " +
                        "window_source=${activeResolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW).name.lowercase()})"
                )
                // 超限判定与降级已在构造请求后立即处理（见上方「1.23.36 修复（B）」），
                // 此处只保留观测日志，不再重复抛错。
            }
            // 预算闭环计量（任务书 5）：发起传输前记录本尝试的输入估算，失败/取消时据此
            // 保守结算。优先用预检估算（真实序列化请求）；窗口未知时回退同口径字符估算。
            progress.inflightPromptEstimate = budgetEstimate?.estimatedInputTokens
                ?: estimateRoundInputTokens(
                    wireHistory,
                    estimateSystemPromptChars(settings, personaPrompt, outputLanguageInstruction, memories, contextSummary) +
                        (skillRelevantText?.length ?: 0) +
                        extraMemories.sumOf { it.length } +
                        (deltaSkillText?.length ?: 0) +
                        (taskAnchorText?.length ?: 0),
                    toolSchemaChars(toolSchemas)
                )
            progress.partialCompletionChars = 0
            progress.partialReasoningChars = 0
            progress.dispatchedAttempts++
            try {
                result = if (settings.streamEnabled) {
                    // 新一轮请求/重试开始时清除上一尝试残留的服务端工具进度。
                    if (nativeDeclarations.isNotEmpty() &&
                        selectedTransport in setOf(ToolTransport.PROVIDER_NATIVE, ToolTransport.MIXED)
                    ) {
                        emitEvent(AgentEvent.ProviderToolProgress(null))
                    }
                    // 重试/换模型前清空已写入的正文，避免重复累加。
                    // A1：同时把流式兜底写下的 STATUS_ERROR 复位回 STATUS_STREAMING，
                    // 否则重试成功后的终态写入会被「已写过终态」的保护挡掉。
                    if (progress.attempt > 0 || progress.modelIndex > 0) {
                        messageDao.findById(assistantMessageId)?.let {
                            messageDao.update(it.copy(content = "", status = STATUS_STREAMING))
                        }
                    }
                    // 慢速档下对 Delta 做时间节流：减少主线程持续重组（FAST 档不节流）。
                    // 落库节流（STREAM_PERSIST_INTERVAL_MS）本来就有，这里只管 emit 频率。
                    val throttle = PerfPolicy.deltaThrottleMsFor(settings.perfMode)
                    var lastDeltaAt = 0L
                    val pendingDelta = if (throttle > 0) StringBuilder() else null
                    val streamOutcome = activeClient.stream(request).collectStreaming(
                        assistantMessageId,
                        requestStartedAt,
                        onDelta = { text ->
                            val now = clock()
                            if (pendingDelta == null) {
                                lastDeltaAt = now
                                emitDelta(text)
                            } else {
                                pendingDelta.append(text)
                                if (now - lastDeltaAt >= throttle) {
                                    lastDeltaAt = now
                                    val chunk = pendingDelta.toString()
                                    pendingDelta.setLength(0)
                                    emitDelta(chunk)
                                }
                            }
                        },
                        // 思考内容不走正文节流：它是「草稿」展示，与 Delta 的落库节流
                        // （STREAM_PERSIST_INTERVAL_MS）无关；requestRound 里没有 emit，
                        // 事件统一经 emitEvent 出口转发给外层 Flow。
                        onReasoningDelta = { text ->
                            progress.partialReasoningChars += text.length
                            emitEvent(AgentEvent.ReasoningDelta(text))
                        },
                        onProviderToolEvent = { payload ->
                            if (nativeDeclarations.isNotEmpty() &&
                                selectedTransport in setOf(ToolTransport.PROVIDER_NATIVE, ToolTransport.MIXED)
                            ) {
                                nativeAdapter?.parseProgress(payload)?.let { progress ->
                                    emitEvent(AgentEvent.ProviderToolProgress(progress))
                                }
                            }
                        },
                        // 中途取消/失败时按已收到正文保守结算（任务书 5.1）。
                        onPartialChars = { progress.partialCompletionChars += it }
                    )
                    if (pendingDelta != null && pendingDelta.isNotEmpty()) {
                        emitDelta(pendingDelta.toString())
                        pendingDelta.setLength(0)
                    }
                    streamOutcome
                } else {
                    // 非流式请求同样使用可取消的 OkHttp Call，Stop 时必须释放底层 socket。
                    activeClient.chatCancellable(request).toOutcome(requestStartedAt)
                }
            } catch (e: CancellationException) {
                // 取消原样上抛，绝不进重试链。
                throw e
            } catch (e: Exception) {
                // A2：可重试的不止 IOException —— 插件桥（JsRuntime.callGlobal）抛的
                // 超时/脚本错误等非 IOException 也会把流打断；只有带「流式中断」通用特征
                // （HTTP 0 / stream was reset 等）的才进同一条 nextAttempt 重试链，
                // 其余本地异常（参数/预算错误）原样上抛。
                if (e !is IOException && !isRetryableStreamInterruption(e)) throw e
                // 本轮已收到任何增量（正文或 reasoning）就绝不自动重试：重试会重复输出。
                val hadPartialDelta =
                    progress.partialCompletionChars > 0 || progress.partialReasoningChars > 0
                // 预算闭环结算（任务书 5.1）：4xx = 服务端明确拒绝，未产生消耗，不记账；
                // 其余网络失败/5xx = 请求可能已被服务端处理，按本尝试输入估算 + 已收到
                // 输出保守入账。每次真正发送的尝试独立计量，重试不清空此前消耗。
                val rejectedByServer = e is ApiHttpException && e.statusCode in 400..499
                if (!rejectedByServer) {
                    progress.estimatedSpentPromptTokens += progress.inflightPromptEstimate
                    progress.estimatedSpentCompletionTokens +=
                        RequestBudget.estimateInputTokensFromChars(progress.partialCompletionChars.toLong(), 0)
                }
                progress.inflightPromptEstimate = 0
                progress.partialCompletionChars = 0
                progress.partialReasoningChars = 0
                // 反应式降级：服务端以 400 明确拒绝 temperature / reasoning_effort 时，去掉这两个字段
                // 立刻重发一次，而不是让用户看到报错。不消耗 nextAttempt 的重试预算（这是换参数、不是重试），
                // 且置位后不会再次命中，因此不会形成重发循环。
                if (!hadPartialDelta && !progress.stripParams && shouldStripParams(e.message)) {
                    progress.stripParams = true
                    if (traceRequestId.isNotBlank()) {
                        RequestTracer.recordFailed(traceRequestId, "param_rejected", sanitizeTraceText(e.message))
                    }
                    AppLog.error(
                        "agent",
                        "服务端拒绝了采样参数，本轮改为省略 temperature / reasoning_effort 重发：${e.message ?: ""}"
                    )
                    // 流式时可能已写入半截正文，重发前清空，否则内容会重复累加。
                    // A1：同重试路径，把兜底写下的 STATUS_ERROR 复位回 STATUS_STREAMING。
                    if (settings.streamEnabled) {
                        messageDao.findById(assistantMessageId)?.let {
                            messageDao.update(it.copy(content = "", status = STATUS_STREAMING))
                        }
                    }
                    continue
                }
                // A2：流式响应一旦已经收到任意增量（正文或 reasoning），任何中途异常都不再重发，
                // 直接落错，避免重试导致 UI 重复输出。
                if (hadPartialDelta) throw e
                val transientDrop = isTransientNetworkDrop(e)
                val effectiveMaxRetries = if (transientDrop) {
                    MAX_NETWORK_DROP_RETRIES
                } else {
                    MAX_REQUEST_RETRIES
                }
                val effectiveMaxTotalRequests = if (transientDrop) {
                    MAX_NETWORK_DROP_TOTAL_REQUESTS
                } else {
                    MAX_TOTAL_REQUESTS
                }
                when (val decision = nextAttempt(
                    attempt = progress.attempt,
                    modelIndex = progress.modelIndex,
                    modelCount = models.size,
                    totalRequests = totalRequests,
                    maxRetries = effectiveMaxRetries,
                    maxTotalRequests = effectiveMaxTotalRequests
                )) {
                    is RetryDecision.Retry -> {
                        progress.attempt = decision.attempt
                        if (transientDrop) {
                            onTransientNetworkDrop()
                        }
                        if (traceRequestId.isNotBlank()) {
                            RequestTracer.recordFailed(traceRequestId, classifyRequestError(e), sanitizeTraceText(e.message))
                        }
                        AppLog.error("agent", "请求失败，第 ${progress.attempt} 次重试：${e.message ?: e::class.simpleName}")
                        delay(retryDelayForErrorMs(progress.attempt, e))
                    }

                    is RetryDecision.SwitchModel -> {
                        progress.modelIndex = decision.modelIndex
                        progress.attempt = decision.attempt
                        if (transientDrop) {
                            onTransientNetworkDrop()
                        }
                        if (traceRequestId.isNotBlank()) {
                            RequestTracer.recordFailed(traceRequestId, classifyRequestError(e), sanitizeTraceText(e.message))
                        }
                        AppLog.error(
                            "agent",
                            "模型 $model 请求失败，改用备用模型 ${models.getOrNull(progress.modelIndex)}"
                        )
                    }

                    RetryDecision.BudgetExhausted -> throw IOException(
                        "本次请求已尝试 $totalRequests 次仍失败，已停止重试（请检查网络或改用备用模型）"
                    )

                    RetryDecision.GiveUp -> throw e
                }
            }
        }
        val completed = checkNotNull(result) { "重试循环结束但未得到结果（不应发生）" }
        // 成功尝试的用量由 run() 按真实/估算 usage 结算；清掉在途标记避免重复入账。
        progress.inflightPromptEstimate = 0
        progress.partialCompletionChars = 0
        AppLog.info(
            "request",
            "completed model=${progress.usedModel} finish_reason=${completed.finishReason ?: "<none>"} " +
                "prompt_tokens=${completed.usage?.promptTokens ?: "<unreported>"} " +
                "completion_tokens=${completed.usage?.completionTokens ?: "<unreported>"} " +
                "cached_tokens=${completed.usage?.cachedTokens ?: "<unreported>"} retries=${progress.attempt}"
        )
        // 通用请求快照：完成阶段（usage / finish_reason / 时延并入同一 requestId 的最近一次尝试）。
        if (traceRequestId.isNotBlank()) {
            RequestTracer.recordCompleted(traceRequestId, completed.usage, completed.finishReason, completed.durationMs ?: 0L)
        }
        return completed
    }

    private suspend fun Flow<StreamEvent>.collectStreaming(
        assistantMessageId: Long,
        startedAt: Long,
        onDelta: suspend (String) -> Unit,
        /**
         * reasoning 增量出口：只喂 UI 实时展示，不并入正文、不进上下文。
         * 默认空实现＝不关心思考流的调用点（如无 UI 的批处理）行为不变。
         */
        onReasoningDelta: suspend (String) -> Unit = {},
        onProviderToolEvent: suspend (kotlinx.serialization.json.JsonElement) -> Unit = {},
        /** 已收到正文字符数回调：预算闭环按它在中途取消/失败时保守结算（任务书 5.1）。 */
        onPartialChars: (Int) -> Unit = {}
    ): RoundOutcome {
        val contentBuilder = StringBuilder()
        var toolCalls = emptyList<WireToolCall>()
        var finishReason: String? = null
        var usage: WireUsage? = null
        var serverToolCallsJson: String? = null
        var annotationsJson: String? = null
        val reasoningBuilder = StringBuilder()
        var reasoningStartedAt: Long? = null
        var reasoningEndedAt: Long? = null
        var firstContentAt: Long? = null
        var lastPersistAt = 0L
        // A1：正常路径的期望终态，在 try 里设置、finally 里统一落库。
        // 仍是 null = collect 抛了异常/被取消/超时 → finally 兜底写 STATUS_ERROR。
        var terminalStatus: String? = null
        var terminalContent: String? = null

        suspend fun persist(text: String) {
            messageDao.findById(assistantMessageId)?.let {
                messageDao.update(it.copy(content = text))
            }
            lastPersistAt = clock()
        }

        try {
        collect { event ->
            when (event) {
                is StreamEvent.Content -> {
                    if (firstContentAt == null) firstContentAt = clock()
                    contentBuilder.append(event.text)
                    onPartialChars(event.text.length)
                    onDelta(event.text)
                    // 节流：不是每个 token 都落库，避免高频写库与整列表重组
                    if (clock() - lastPersistAt >= STREAM_PERSIST_INTERVAL_MS) {
                        persist(contentBuilder.toString())
                    }
                }
                is StreamEvent.Reasoning -> {
                    if (reasoningStartedAt == null) reasoningStartedAt = clock()
                    reasoningBuilder.append(event.text)
                    reasoningEndedAt = clock()
                    // 实时流式：reasoning 只推 UI 草稿，绝不写 content／不落库，
                    // 保持「思考时长」统计与末尾 reasoning 快照的原有语义。
                    onReasoningDelta(event.text)
                }
                is StreamEvent.ProviderToolEvent -> onProviderToolEvent(event.payload)
                is StreamEvent.Completed -> {
                    if (event.content.isNotBlank()) { contentBuilder.setLength(0); contentBuilder.append(event.content) }
                    toolCalls = event.toolCalls
                    finishReason = event.finishReason
                    usage = event.usage
                    serverToolCallsJson = event.serverToolCalls?.toString()
                    annotationsJson = event.annotations?.toString()
                }
            }
        }

        val durationMs = clock() - startedAt
        val firstTokenMs = firstContentAt?.let { it - startedAt }
        val content = contentBuilder.toString()
        val reasoning = reasoningBuilder.toString().takeIf { it.isNotBlank() }
        val reasoningMs = reasoning?.let {
            (firstContentAt ?: reasoningEndedAt ?: clock()) - (reasoningStartedAt ?: startedAt)
        }

        // 模型返回空内容：给出提示并标为错误，避免污染后续历史
        if (!content.hasVisibleContent() && toolCalls.isEmpty() && serverToolCallsJson.isNullOrBlank()) {
            val suffix = finishReason?.let { "，finish_reason=$it" }.orEmpty()
            val diag = texts.noContent(suffix)
            terminalStatus = STATUS_ERROR
            terminalContent = diag
            return RoundOutcome(diag, emptyList(), finishReason, usage, reasoning, reasoningMs, firstTokenMs, durationMs)
        }

        terminalStatus = STATUS_OK
        terminalContent = content
        return RoundOutcome(content, toolCalls, finishReason, usage, reasoning, reasoningMs, firstTokenMs, durationMs, serverToolCallsJson, annotationsJson)
        } finally {
            // A1 收尾唯一出口：正常 / onError / 取消 / 超时 四条路径都经过这里，
            // 保证一轮流式请求结束时不会残留 STATUS_STREAMING。
            // 取消（含 TimeoutCancellationException）时协程已 cancelling，
            // 必须 NonCancellable 才能把终态写进库。
            withContext(NonCancellable) {
                writeStreamingTerminal(
                    assistantMessageId = assistantMessageId,
                    content = terminalContent ?: contentBuilder.toString().takeIf { it.isNotEmpty() },
                    status = terminalStatus ?: STATUS_ERROR
                )
            }
        }
    }

    /**
     * 流式轮次的终态落库唯一出口（A1）。
     *
     * 只在库里仍是 STATUS_STREAMING 时才写：正常路径已经写过 STATUS_OK（或空内容的
     * STATUS_ERROR）的消息不会被后来的兜底调用覆盖，避免「成功被盖成失败」。
     */
    private suspend fun writeStreamingTerminal(
        assistantMessageId: Long,
        content: String?,
        status: String
    ) {
        val current = messageDao.findById(assistantMessageId) ?: return
        if (current.status != STATUS_STREAMING) return
        messageDao.update(
            if (content != null) current.copy(content = content, status = status)
            else current.copy(status = status)
        )
    }

    private fun NonStreamResponse.toOutcome(startedAt: Long): RoundOutcome {
        val choice = choices.firstOrNull()
        val message = choice?.message ?: WireMessage(role = ROLE_ASSISTANT)
        val content = message.content.asText()
        val reasoning = (message.reasoningContent ?: message.reasoning)?.takeIf { it.isNotBlank() }
        return RoundOutcome(
            content = content,
            toolCalls = message.toolCalls.orEmpty(),
            finishReason = choice?.finishReason,
            serverToolCallsJson = message.serverToolCalls?.toString(),
            annotationsJson = message.annotations?.toString(),
            usage = usage,
            reasoning = reasoning,
            durationMs = clock() - startedAt
        )
    }

    private companion object {
        const val STREAM_PERSIST_INTERVAL_MS = 120L
        const val MAX_REQUEST_RETRIES = 2
        const val MAX_NETWORK_DROP_RETRIES = 3
        const val MAX_TOTAL_REQUESTS = 4
        const val MAX_NETWORK_DROP_TOTAL_REQUESTS = 6
    }

    /**
     * 仅官方 OpenAI 域名才下发 prompt_cache_key（1.23.122 缓存优化）：
     * 第三方兼容网关未必识别该字段，甚至可能因未知字段报 400。
     */
    private fun isOfficialOpenAiHost(baseUrl: String): Boolean = runCatching {
        val host = java.net.URI(baseUrl.trim()).host?.lowercase() ?: return false
        host == "api.openai.com" || host.endsWith(".openai.com")
    }.getOrDefault(false)
}
