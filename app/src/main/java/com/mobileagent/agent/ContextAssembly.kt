package com.mobileagent.agent

import com.mobileagent.agent.sidecar.SidecarKind
import com.mobileagent.agent.sidecar.isSidecarEnabled
import com.mobileagent.data.db.SessionDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.replayReasoningFor
import com.mobileagent.net.NativeToolAdapters
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.WireTool
import com.mobileagent.net.requiresReasoningReplay
import com.mobileagent.net.resolveModelCapabilities
import com.mobileagent.util.AppLog
import com.mobileagent.util.parseHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 本轮上下文装配（1.23.50 从 [AgentRunner.run] 抽出）。
 *
 * `run()` 原本在请求循环之前连着做四件事：算系统段与工具 schema 的字符开销
 * → 经 [ContextBudgetManager] 定预算计划 → 必要时把早期历史压成摘要并落库
 * → 按预算裁剪并重建 wire 历史。四件事共用同一套字符口径，且都只发生一次，
 * 与循环内的「每轮请求」没有关系，因此整体搬到这里。
 *
 * 职责边界：只做上下文装配，不发请求、不产生 `AgentEvent`、不碰 assistant 消息。
 * 会写库的只有一处——摘要校验通过后 [AgentRunner] 原本就在写 `sessionDao.updateSummary`，
 * 这里原样保留（不写就等于每轮重压一次，成本更高）。
 */
internal class ContextAssembly(
    private val summaryManager: SummaryManager,
    private val sessionDao: SessionDao,
    private val outputPolicyForTool: (String?) -> ToolOutputPolicy,
    private val outputMetadataFor: (String?) -> ToolOutputMetadata,
    private val toolSchemas: (AppSettings) -> List<WireTool>,
    private val clientFactory: (baseUrl: String, apiKey: String, apiPath: String, headers: Map<String, String>) -> OpenAiClient,
    private val settingsClientFactory: ((AppSettings) -> OpenAiClient)?
) {

    /**
     * 装配结果，调用方只读。
     *
     * [wireHistory] 是可变的：循环内每轮会往里追加 assistant/tool/收尾提示，
     * 与抽出前那个 `MutableList` 是同一个对象，语义未变。
     * [contextSummary] / [summaryUpToId] 可能因本轮压缩而变，故一并回传。
     * [systemPromptChars] / [toolSchemaChars] 循环内还要用来估算每轮输入，不能只在本类内部消化。
     */
    data class Assembled(
        val wireHistory: MutableList<HistoryItem>,
        val client: OpenAiClient,
        val contextSummary: String?,
        val summaryUpToId: Long?,
        val replayReasoning: Boolean,
        val systemPromptChars: Int,
        val ledgerSystemChars: Int,
        val toolSchemaChars: Int,
        val toolSchemas: List<WireTool>,
        val budgetPlan: ContextBudgetManager.ContextBudgetPlan,
        /**
         * 本轮压缩失败（重试一次仍失败 / 摘要校验不过）。
         *
         * 调用方据此给用户一条可见提示：压缩失败意味着历史只增不减，
         * 长会话会被顶爆，而用户看不到任何征兆（1.24.9）。
         */
        val compressFailed: Boolean = false
    )

    /**
     * 装配一次。
     *
     * @param allHistory 已落库的历史（含本轮 user 消息，正文已还原本轮原文）。
     * @param sessionId 会话 id。
     * @param settings 模型与连接参数。
     * @param personaPrompt 人格提示词。
     * @param outputLanguageInstruction 输出语言指令。
     * @param memories 首轮召回的长期记忆。
     * @param contextSummary 会话已有的上下文摘要。
     * @param summaryUpToId 摘要覆盖到的消息 id。
     * @param runScope 会话绑定，压缩后要把新边界同步进去。
     */
    suspend fun assemble(
        allHistory: List<MessageEntity>,
        sessionId: Long,
        settings: AppSettings,
        personaPrompt: String?,
        outputLanguageInstruction: String?,
        memories: List<String>,
        contextSummary: String?,
        summaryUpToId: Long?,
        runScope: RunScope
    ): Assembled {
        // 1.23.118：超限降级的水位以注释块形式寄存在 contextSummary 里（与
        // NativeToolTraceArchive 同一套「不新增列、不迁移」的做法）。
        // 水位块是给程序读的：进系统提示词会污染正文并虚增估算，装配前先剥离；
        // 装配后再按水位裁剪 wire 历史，上一轮已丢弃的段不再重复送回模型。
        val historyWatermark = extractHistoryDegradeWatermark(contextSummary)
        var summary = stripHistoryDegradeWatermark(contextSummary).ifBlank { null }
        var summaryUpTo = summaryUpToId
        // 压缩失败标记：重试一次仍失败（或摘要校验不过）时置位，回传给调用方做用户可见提示。
        var compressFailed = false
        val outputPolicyForTool = this.outputPolicyForTool
        // 1.23.33 融合修订版（Batch 2.3）：工具输出剩余预算必须显式扣掉系统段与工具 schema。
        // 两者在这里算一次，回灌重建与本轮交付共用同一口径。
        val schemas = toolSchemas(settings)
        val toolSchemaCharsForBudget = toolSchemaChars(schemas)
        val systemPromptChars = estimateSystemPromptChars(
            settings = settings,
            personaPrompt = personaPrompt,
            outputLanguageInstruction = outputLanguageInstruction,
            memories = memories,
            contextSummary = summary
        )
        val staticSystemChars = estimateStaticSystemPromptChars(
            settings = settings,
            personaPrompt = personaPrompt,
            outputLanguageInstruction = outputLanguageInstruction
        )
        val archiveReplaySupportedInChain = requestModelSettings(settings).any { candidate ->
            NativeToolAdapters.find(candidate.providerId)?.let { adapter ->
                adapter.supportsEndpoint(candidate.baseUrl, candidate.apiPath) &&
                    adapter.declarations(candidate.model).isNotEmpty()
            } == true
        }
        // 归档协议轨迹不可由摘要模型改写；把它作为固定开销计入压缩触发条件。
        val archivedTraceCharsForCompression = if (archiveReplaySupportedInChain) {
            NativeToolTraceArchive.estimatedChars(summary, replayReasoning = true)
        } else 0
        // 1.23.34 合并修复：预算计划在历史裁剪/工具策略选择之前完成，原生轨迹固定开销
        // 一并计入（分项观测口径与压缩触发条件一致）。
        val budgetPlan = ContextBudgetManager.plan(
            settings,
            systemPromptChars = systemPromptChars,
            toolSchemaChars = toolSchemaCharsForBudget,
            nativeTraceChars = archivedTraceCharsForCompression,
            // 观测用估算（正文长度口径）；交付账本在 ToolExecutionEngine 里按 wire 口径精确计量。
            historyUsedChars = allHistory.sumOf { it.content.length.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        )
        val requestChainBudget = budgetPlan.chain
        val historyBudgetCharsForRun = requestChainBudget.historyChars
        val budgetContextWindowTokens = requestChainBudget.compressionWindowTokens
        // 预算可观测性（3.6）：每次运行一行计划摘要，只含数值与来源标签。
        AppLog.info("budget", "plan: ${budgetPlan.explain()}")
        // 1.23.33：从 DB 重建回灌历史时与本轮工具结果同口径渲染信封（摘要+引用），
        // 窗口取主/备模型最严值；引用为稳定 msg#id，恢复会话后续读能力不丢。
        val toolEnvelopeContext = ToolEnvelopeContext(
            windowTokens = budgetContextWindowTokens,
            metadataFor = { name -> outputMetadataFor(name) }
        )

        // 上下文过长时先把早期消息压缩成摘要（失败则跳过，不影响对话）
        if (settings.autoCompress) {
            val keepRecentChars = archivedTraceCharsForCompression + allHistory.takeLast(ContextCompressor.KEEP_RECENT)
                .sumOf { ContextCompressor.estimatedMessageChars(it, outputPolicyForTool(it.name)) + ContextCompressor.structuredCallText(it).length }
            val older = ContextCompressor.compressible(
                allHistory,
                summaryUpTo,
                thresholdChars = TokenBudget.compressThresholdChars(
                    budgetContextWindowTokens,
                    keepRecentChars,
                    (historyBudgetCharsForRun * COMPRESS_BUDGET_RATIO).toInt()
                ),
                thresholdTokens = TokenBudget.compressThresholdTokens(budgetContextWindowTokens),
                outputPolicyFor = outputPolicyForTool
            )
            if (older.isNotEmpty()) {
                // 开关接线（P2 第 2 步）：摘要旁路被关闭时整段跳过压缩，历史原样回灌——
                // 「宁可历史膨胀也不写坏摘要」的既有取向不变，fallback 逻辑也不改。
                if (!settings.isSidecarEnabled(SidecarKind.SUMMARY)) {
                    AppLog.info(
                        "compress",
                        "skip=sidecar-disabled reason=summary-switch-off session=$sessionId " +
                            "older=${older.size}"
                    )
                } else {
                    // 摘要校验 + 失败安全（RC2）：不合格的摘要不落库、不前移 summaryUpToId，
                    // 宁可本轮历史膨胀，也不接受「把目标摘要丢了的坏摘要」不可逆地写进会话。
                    val previousVisibleSummary = NativeToolTraceArchive.visibleSummary(summary)
                    val isCustomSummaryPrompt = settings.sidecarPrompts[SidecarKind.SUMMARY.key]?.isNotBlank() == true
                    // 分批切块：历史累积过多时只取能安全装进预算的前缀一批先压，避免滚雪球撑爆摘要模型。
                    var activeBatch = ContextCompressor.selectCompressBatch(
                        older = older,
                        previousSummaryChars = previousVisibleSummary.length,
                        outputPolicyFor = outputPolicyForTool
                    )
                    if (activeBatch.size < older.size) {
                        AppLog.info(
                            "compress",
                            "待压缩历史较长，分批压缩前 ${activeBatch.size}/${older.size} 条（session=$sessionId）"
                        )
                    }
                    var compressOutcome = summaryManager.compressContextOutcome(
                        settings = settings,
                        previousSummary = previousVisibleSummary,
                        messages = activeBatch,
                        outputPolicyFor = outputPolicyForTool
                    )
                    var rawCompressed = compressOutcome.text
                    // 受控缩批兜底：仅在可重试的空正文/超限/超时失败且批次较大时，对半缩批走单次流式重试，
                    // 打破长会话每轮卡死在同一大批次的死循环；401/403/404/429 等错误绝不缩批。
                    if (rawCompressed == null && compressOutcome.allowShrinkRetry && activeBatch.size > 4) {
                        val smallerBatch = ContextCompressor.selectCompressBatch(
                            older = activeBatch,
                            previousSummaryChars = previousVisibleSummary.length,
                            maxInputChars = ContextCompressor.MAX_COMPRESS_INPUT_CHARS / 2,
                            maxMessages = (activeBatch.size / 2).coerceAtLeast(2),
                            outputPolicyFor = outputPolicyForTool
                        )
                        if (smallerBatch.isNotEmpty() && smallerBatch.size < activeBatch.size) {
                            AppLog.warn(
                                "compress",
                                "批次(${activeBatch.size})压缩失败，自动缩批为 ${smallerBatch.size} 条走流式重试一次（session=$sessionId）"
                            )
                            activeBatch = smallerBatch
                            val shrinkMaxTokens = if (compressOutcome.exhaustedLength) {
                                SummaryManager.MAX_SUMMARY_TOKENS_RETRY
                            } else {
                                SummaryManager.MAX_SUMMARY_TOKENS
                            }
                            compressOutcome = summaryManager.compressContextOutcome(
                                settings = settings,
                                previousSummary = previousVisibleSummary,
                                messages = activeBatch,
                                outputPolicyFor = outputPolicyForTool,
                                retryOnFailure = false,
                                preferStream = true,
                                maxTokensOverride = shrinkMaxTokens,
                                forcePrimaryModel = compressOutcome.usedPrimaryFallback
                            )
                            rawCompressed = compressOutcome.text
                        }
                    }
                    var accepted = ContextCompressor.acceptSummary(rawCompressed, isCustomPrompt = isCustomSummaryPrompt)
                    if (rawCompressed != null && accepted == null) {
                        AppLog.info(
                            "compress",
                            "摘要首次校验未通过（len=${rawCompressed.length}），追加约束重试一次"
                        )
                        compressOutcome = summaryManager.compressContextOutcome(
                            settings = settings,
                            previousSummary = previousVisibleSummary,
                            messages = activeBatch,
                            strictHint = true,
                            outputPolicyFor = outputPolicyForTool,
                            retryOnFailure = false,
                            preferStream = compressOutcome.usedStream,
                            maxTokensOverride = compressOutcome.usedMaxTokens,
                            forcePrimaryModel = compressOutcome.usedPrimaryFallback
                        )
                        rawCompressed = compressOutcome.text
                        accepted = ContextCompressor.acceptSummary(rawCompressed, isCustomPrompt = isCustomSummaryPrompt)
                    }
                    if (accepted != null) {
                        // 摘要边界不能落在 assistant(tool_calls) 与其 tool 结果之间：
                        // 否则保留窗口会以“没有前导 tool_calls 的 tool 消息”开头，接口直接报 400。
                        // 因此把边界向后推到不再有孤儿 tool 消息的位置。
                        var cutId = activeBatch.last().id
                        val nextIndex = allHistory.indexOfFirst { it.id > cutId }
                        if (nextIndex >= 0) {
                            var i = nextIndex
                            while (i < allHistory.size && allHistory[i].role == ROLE_TOOL) {
                                cutId = allHistory[i].id
                                i++
                            }
                        }
                        // 模型生成的摘要可以改写自然语言，但不能改写/丢弃服务端原生工具签名。
                        // 将被压缩消息中的 server_tool_calls 原样归档，后续请求仍以协议字段回传。
                        summary = NativeToolTraceArchive.attach(
                            accepted,
                            summary,
                            older.filter { it.id <= cutId },
                            outputPolicyForTool
                        )
                        summaryUpTo = cutId
                        runScope.updateSummary(cutId)
                        sessionDao.updateSummary(sessionId, summary, cutId)
                    } else {
                        compressFailed = true
                        // 降级兜底：压缩失败后本轮仍会走下面的 ContextTrimCoordinator.trimHistory
                        // 按预算裁掉最老的整条消息（宁膨胀不丢失 → 裁到预算内），
                        // 但那是丢历史而非压摘要，用户需要知道本轮没能收缩上下文。
                        if (rawCompressed == null) {
                            val diag = compressOutcome.diagnostic?.let { " | $it" }.orEmpty()
                            AppLog.error("compress", "上游压缩请求失败或返回空内容，本轮跳过压缩（batch=${activeBatch.size}$diag）")
                        } else {
                            AppLog.error(
                                "compress",
                                "摘要校验未通过，本轮跳过压缩（len=${rawCompressed.length}, preview=${rawCompressed.take(120).replace('\n', ' ')}）"
                            )
                        }
                    }
                }
            }
        }

        // 历史里可能带图片附件：读图与 base64 转换不能放在主线程
        // 思考过程回传是「供应商级」开关：AppSettings 主表没有这个字段，
        // 取值口径与 availableModels 一致——先找当前供应商自己的条目。
        val initialCapabilities = resolveModelCapabilities(settings).capabilities
        val replayReasoning = replayReasoningFor(settings) ||
            requiresReasoningReplay(settings.baseUrl, settings.model, initialCapabilities)
        val archivedNativeTraceChars = if (archiveReplaySupportedInChain) {
            NativeToolTraceArchive.estimatedChars(summary, replayReasoning)
        } else 0
        val remainingHistoryBudget = (historyBudgetCharsForRun - archivedNativeTraceChars)
            .coerceAtLeast(24_000)
        val ledgerSystemChars = toolLedgerSystemChars(staticSystemChars, remainingHistoryBudget)
        val watermarkOutcome = withContext(Dispatchers.IO) {
            val items = replayHistoryItems(
                entities = ContextTrimCoordinator.trimHistory(
                    allHistory.filter { it.id > (summaryUpTo ?: 0L) },
                    replayReasoning = replayReasoning,
                    budgetChars = remainingHistoryBudget,
                    outputPolicyFor = outputPolicyForTool
                ),
                replayReasoning = replayReasoning,
                outputPolicyFor = outputPolicyForTool,
                envelope = toolEnvelopeContext,
                historyBudgetChars = remainingHistoryBudget,
                inputChars = requestChainBudget.inputChars,
                systemChars = ledgerSystemChars,
                toolSchemaChars = toolSchemaCharsForBudget
            )
            // 1.23.118：应用上一轮超限降级留下的水位——已被丢弃的旧段不再回灌，
            // 否则同一会话每轮都从完整历史重算、每轮都撞同一堵墙。
            resolveHistoryDegradeWatermark(repairToolPairing(items), historyWatermark)
        }
        val wireHistory = watermarkOutcome.items.toMutableList()
        if (historyWatermark != null && !watermarkOutcome.matched) {
            // 锚点已不在重建后的历史里（摘要推进或历史被裁）：清掉失效水位，避免永久挂着。
            // 写回的是剥离过水位块的干净摘要，语义与压缩路径一致。
            sessionDao.updateSummary(sessionId, summary, summaryUpTo)
        }
        val client = settingsClientFactory?.invoke(settings) ?: clientFactory(
            settings.baseUrl,
            settings.apiKey,
            settings.apiPath,
            parseHeaders(settings.extraHeaders)
        )
        return Assembled(
            wireHistory = wireHistory,
            client = client,
            contextSummary = summary,
            summaryUpToId = summaryUpTo,
            replayReasoning = replayReasoning,
            systemPromptChars = systemPromptChars,
            ledgerSystemChars = ledgerSystemChars,
            toolSchemaChars = toolSchemaCharsForBudget,
            toolSchemas = schemas,
            budgetPlan = budgetPlan,
            compressFailed = compressFailed
        )
    }
}
