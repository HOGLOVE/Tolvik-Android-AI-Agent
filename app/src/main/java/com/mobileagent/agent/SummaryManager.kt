package com.mobileagent.agent

import com.mobileagent.agent.sidecar.effectiveSidecarPrompts
import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ModelTask
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.roleModelFor
import com.mobileagent.model.withRoleModel
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireMessage
import com.mobileagent.net.reasoningEffortFor
import com.mobileagent.net.shouldStripParams
import com.mobileagent.net.supportsTemperature
import com.mobileagent.util.AppLog
import com.mobileagent.util.parseHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 从 [AgentRunner] 拆出的摘要协作者（P2-3 第二批）：用便宜模型把早期消息压成摘要。
 *
 * 持有的唯一状态是构造参数 [clientFactory]；不写数据库、不碰 AgentRunner 内部状态，
 * 无 android 依赖，无可变实例状态（多会话并发安全），失败安全（失败返回 null，不阻断对话）。
 */
internal open class SummaryManager(
    private val clientFactory: (baseUrl: String, apiKey: String, apiPath: String, headers: Map<String, String>) -> OpenAiClient,
    private val settingsClientFactory: ((AppSettings) -> OpenAiClient)? = null
) {
    companion object {
        /**
         * 压缩请求的 system 段。
         *
         * 与 [com.mobileagent.agent.sidecar.MemorySidecar.MEMORY_SYSTEM_PROMPT] 同一职责：
         * 满足上游「首条消息必须是 system」的校验（否则 400 code=11128）。
         * 摘要的**格式要求与素材**仍在 user 段（见 [ContextCompressor.buildPrompt]），
         * 放到 system 会让用户在设置里覆盖的 `sidecarPrompts[summary]` 失效。
         */
        internal const val SUMMARY_SYSTEM_PROMPT: String =
            "你是对话压缩器。严格按用户消息中给出的格式与规则输出，不要输出任何额外解释。"

        /**
         * 摘要输出 token 上限：推理模型的 max_tokens 同时包含思考与正文，
         * 1536 很容易在思考阶段耗尽额度导致正文为空或写到一半截断；放宽到 4096，
         * 非推理模型写完自然停不会多花额度。
         */
        internal const val MAX_SUMMARY_TOKENS: Int = 4096

        /**
         * 仅在服务端明确返回 `finishReason == "length"` 耗尽额度时启用扩容重试，
         * 避免对 4096 上限的老模型无故下发 8192 触发 400。
         */
        internal const val MAX_SUMMARY_TOKENS_RETRY: Int = 8192

        private val HTTP_STATUS_CODE_PATTERN =
            Regex("""(?i)(?:http\s*[/ ]\s*|status(?:\s*code)?\s*[:=]\s*|状态码\s*[:：]?\s*)(400|401|403|404|429|5\d{2})\b""")

        private val CONTEXT_LIMIT_KEYWORDS = listOf("context", "token", "length", "too long", "maximum")
        private val REASONING_BLOCK_TYPES = setOf("thinking", "reasoning")
        private val TEXT_BLOCK_TYPES = setOf("text", "output_text")
    }

    internal data class CompressOutcome(
        val text: String?,
        val diagnostic: String? = null,
        val allowShrinkRetry: Boolean = false,
        val usedStream: Boolean = false,
        val usedMaxTokens: Int = MAX_SUMMARY_TOKENS,
        val exhaustedLength: Boolean = false,
        val usedPrimaryFallback: Boolean = false
    )

    private data class AttemptResult(
        val text: String?,
        val hadTransportError: Boolean = false,
        val exhaustedLength: Boolean = false,
        val allowStreamRetry: Boolean = true,
        val allowShrinkRetry: Boolean = false,
        val diagnostic: String? = null
    )

    /** 用便宜模型把早期消息压成摘要；失败返回 null（不阻断对话）。 */
    suspend open fun compressContext(
        settings: AppSettings,
        previousSummary: String?,
        messages: List<MessageEntity>,
        /** true = 上次校验失败，追加强约束措辞重试一次。 */
        strictHint: Boolean = false,
        outputPolicyFor: (String?) -> ToolOutputPolicy = { ToolOutputPolicy.DEFAULT },
        retryOnFailure: Boolean = true
    ): String? = runCompress(
        settings = settings,
        previousSummary = previousSummary,
        messages = messages,
        strictHint = strictHint,
        outputPolicyFor = outputPolicyFor,
        retryOnFailure = retryOnFailure
    ).text

    /**
     * 无状态结构化压缩入口：返回摘要正文、最后一次失败诊断与通道/降级上下文，
     * 供 [ContextAssembly] 决定是否缩批以及沿用已打通的通道。
     */
    suspend fun compressContextOutcome(
        settings: AppSettings,
        previousSummary: String?,
        messages: List<MessageEntity>,
        strictHint: Boolean = false,
        outputPolicyFor: (String?) -> ToolOutputPolicy = { ToolOutputPolicy.DEFAULT },
        retryOnFailure: Boolean = true,
        preferStream: Boolean = false,
        maxTokensOverride: Int? = null,
        forcePrimaryModel: Boolean = false
    ): CompressOutcome {
        // 测试替身只覆写了 compressContext：子类走 compressContext 委托，避免绕过 mock。
        if (javaClass != SummaryManager::class.java) {
            val text = compressContext(
                settings = settings,
                previousSummary = previousSummary,
                messages = messages,
                strictHint = strictHint,
                outputPolicyFor = outputPolicyFor,
                retryOnFailure = retryOnFailure
            )
            return CompressOutcome(
                text = text,
                allowShrinkRetry = (text == null),
                usedStream = preferStream,
                usedMaxTokens = maxTokensOverride ?: MAX_SUMMARY_TOKENS,
                usedPrimaryFallback = forcePrimaryModel
            )
        }
        return runCompress(
            settings = settings,
            previousSummary = previousSummary,
            messages = messages,
            strictHint = strictHint,
            outputPolicyFor = outputPolicyFor,
            retryOnFailure = retryOnFailure,
            preferStream = preferStream,
            maxTokensOverride = maxTokensOverride,
            forcePrimaryModel = forcePrimaryModel
        )
    }

    private suspend fun runCompress(
        settings: AppSettings,
        previousSummary: String?,
        messages: List<MessageEntity>,
        strictHint: Boolean,
        outputPolicyFor: (String?) -> ToolOutputPolicy,
        retryOnFailure: Boolean,
        preferStream: Boolean = false,
        maxTokensOverride: Int? = null,
        forcePrimaryModel: Boolean = false
    ): CompressOutcome {
        val initialMaxTokens = maxTokensOverride ?: MAX_SUMMARY_TOKENS
        val targetSettings = if (forcePrimaryModel) {
            settings
        } else {
            settings.withRoleModel(settings.roleModelFor(ModelTask.SUMMARY))
        }

        val first = attemptCompress(
            modelSettings = targetSettings,
            previousSummary = previousSummary,
            messages = messages,
            strictHint = strictHint,
            outputPolicyFor = outputPolicyFor,
            useStream = preferStream,
            maxTokens = initialMaxTokens
        )
        if (first.text != null) {
            return CompressOutcome(
                text = first.text,
                usedStream = preferStream,
                usedMaxTokens = initialMaxTokens,
                usedPrimaryFallback = forcePrimaryModel
            )
        }
        if (!retryOnFailure) {
            return CompressOutcome(
                text = null,
                diagnostic = first.diagnostic,
                allowShrinkRetry = first.allowShrinkRetry,
                usedStream = preferStream,
                usedMaxTokens = initialMaxTokens,
                exhaustedLength = first.exhaustedLength,
                usedPrimaryFallback = forcePrimaryModel
            )
        }

        var last = first
        var anyExhaustedLength = first.exhaustedLength
        var lastUsedPrimary = forcePrimaryModel

        // 首次非流式失败（无论是传输错误还是空正文），只要不是 401/403/404，
        // 重试统一切换流式保活（与主对话一致）；若因 length 耗尽则同步扩容 max_tokens。
        if (first.allowStreamRetry) {
            val retryMaxTokens = if (first.exhaustedLength) {
                maxOf(initialMaxTokens, MAX_SUMMARY_TOKENS_RETRY)
            } else {
                initialMaxTokens
            }
            AppLog.info(
                "compress",
                "上下文压缩首次失败，重试一次（mode=stream maxTokens=$retryMaxTokens）"
            )
            val second = attemptCompress(
                modelSettings = targetSettings,
                previousSummary = previousSummary,
                messages = messages,
                strictHint = strictHint,
                outputPolicyFor = outputPolicyFor,
                useStream = true,
                maxTokens = retryMaxTokens
            )
            if (second.text != null) {
                return CompressOutcome(
                    text = second.text,
                    usedStream = true,
                    usedMaxTokens = retryMaxTokens,
                    usedPrimaryFallback = forcePrimaryModel
                )
            }
            last = second
            anyExhaustedLength = anyExhaustedLength || second.exhaustedLength
        }

        // 若单独配了摘要模型且与主对话模型不同，降级回主对话模型兜底，避免失效的压缩模型拖垮整场会话
        val hasDistinctPrimary = !forcePrimaryModel && (
            targetSettings.providerId != settings.providerId ||
                targetSettings.model != settings.model
            )
        if (hasDistinctPrimary && settings.model.isNotBlank()) {
            lastUsedPrimary = true
            AppLog.warn(
                "compress",
                "摘要模型(${targetSettings.model})压缩失败，降级使用主对话模型(${settings.model})兜底一次"
            )
            val primaryFirst = attemptCompress(
                modelSettings = settings,
                previousSummary = previousSummary,
                messages = messages,
                strictHint = strictHint,
                outputPolicyFor = outputPolicyFor,
                useStream = false,
                maxTokens = initialMaxTokens
            )
            if (primaryFirst.text != null) {
                return CompressOutcome(
                    text = primaryFirst.text,
                    usedStream = false,
                    usedMaxTokens = initialMaxTokens,
                    usedPrimaryFallback = true
                )
            }
            last = primaryFirst
            anyExhaustedLength = anyExhaustedLength || primaryFirst.exhaustedLength

            if (primaryFirst.allowStreamRetry) {
                val primaryStreamTokens = if (primaryFirst.exhaustedLength) {
                    maxOf(initialMaxTokens, MAX_SUMMARY_TOKENS_RETRY)
                } else {
                    initialMaxTokens
                }
                val primarySecond = attemptCompress(
                    modelSettings = settings,
                    previousSummary = previousSummary,
                    messages = messages,
                    strictHint = strictHint,
                    outputPolicyFor = outputPolicyFor,
                    useStream = true,
                    maxTokens = primaryStreamTokens
                )
                if (primarySecond.text != null) {
                    return CompressOutcome(
                        text = primarySecond.text,
                        usedStream = true,
                        usedMaxTokens = primaryStreamTokens,
                        usedPrimaryFallback = true
                    )
                }
                last = primarySecond
                anyExhaustedLength = anyExhaustedLength || primarySecond.exhaustedLength
            }
        }

        return CompressOutcome(
            text = null,
            diagnostic = last.diagnostic,
            allowShrinkRetry = last.allowShrinkRetry,
            exhaustedLength = anyExhaustedLength,
            usedPrimaryFallback = lastUsedPrimary
        )
    }

    /** 单次压缩尝试；取消原样抛出，其余失败记详细诊断日志后返回带诊断的失败结果。 */
    private suspend fun attemptCompress(
        modelSettings: AppSettings,
        previousSummary: String?,
        messages: List<MessageEntity>,
        strictHint: Boolean,
        outputPolicyFor: (String?) -> ToolOutputPolicy,
        useStream: Boolean,
        maxTokens: Int = MAX_SUMMARY_TOKENS
    ): AttemptResult {
        val model = modelSettings.model
        val modeLabel = if (useStream) "stream" else "non-stream"
        val client = settingsClientFactory?.invoke(modelSettings) ?: clientFactory(
            modelSettings.baseUrl,
            modelSettings.apiKey,
            modelSettings.apiPath,
            parseHeaders(modelSettings.extraHeaders)
        )
        val prompt = withContext(Dispatchers.IO) {
            // 覆盖后的提示词与 strict 重试措辞一起交给 buildPrompt：strict 措辞由
            // prompts.summary 在末尾统一追加一次，这里不再自己拼，否则会追加两次。
            ContextCompressor.buildPrompt(
                previousSummary,
                messages,
                outputPolicyFor,
                prompts = modelSettings.effectiveSidecarPrompts(),
                strictHint = strictHint
            )
        }
        val baseRequest = ChatRequest(
            model = model,
            // 首条必须是 system（与 MemorySidecar 同一判据）：部分上游对
            // messages[0].role != "system" 直接回 400 code=11128，压缩因此恒失败。
            messages = listOf(
                WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(SUMMARY_SYSTEM_PROMPT)),
                WireMessage(role = ROLE_USER, content = JsonPrimitive(prompt))
            ),
            // 锁参模型（如 kimi-k3）省略 temperature，避免主对话正常但压缩必报 400
            temperature = if (supportsTemperature(model)) 0.3 else null,
            // 对支持显式关闭思考的模型（如 DeepSeek Flash）下发 none，避免思考吃光 max_tokens
            reasoningEffort = reasoningEffortFor(model, "none"),
            stream = useStream,
            maxTokens = maxTokens
        )
        return try {
            executeSummaryRequest(client, baseRequest, useStream, messages.size, prompt.length)
        } catch (error: CancellationException) {
            // 取消不是“压缩失败”：原样抛出，否则用户停止生成后本流程还会继续跑
            throw error
        } catch (error: Exception) {
            // 反应式降级：服务端以 400 明确拒绝 temperature / reasoning_effort 时，剥参立刻重发一次
            if ((baseRequest.temperature != null || baseRequest.reasoningEffort != null) &&
                shouldStripParams(error.message)
            ) {
                AppLog.warn(
                    "compress",
                    "摘要请求采样参数被 400 拒绝，省略 temperature/reasoning_effort 重发（model=$model）"
                )
                return try {
                    val stripped = baseRequest.copy(temperature = null, reasoningEffort = null)
                    executeSummaryRequest(client, stripped, useStream, messages.size, prompt.length)
                } catch (retryError: CancellationException) {
                    throw retryError
                } catch (retryError: Exception) {
                    val code = extractHttpStatusCode(retryError)
                    val errSummary = (retryError.message ?: retryError::class.simpleName ?: "unknown").take(160)
                    AppLog.error(
                        "compress",
                        "上下文压缩失败（剥参重试仍失败 model=$model msgs=${messages.size} promptChars=${prompt.length}）：" +
                            "${retryError.message ?: retryError::class.simpleName}"
                    )
                    AttemptResult(
                        text = null,
                        hadTransportError = true,
                        allowStreamRetry = !isAuthOrNotFoundStatus(code),
                        allowShrinkRetry = isShrinkRetryableError(retryError, code),
                        diagnostic = "error model=$model mode=$modeLabel msgs=${messages.size} promptChars=${prompt.length} msg=$errSummary"
                    )
                }
            }
            val code = extractHttpStatusCode(error)
            val errSummary = (error.message ?: error::class.simpleName ?: "unknown").take(160)
            AppLog.error(
                "compress",
                "上下文压缩失败（model=$model mode=$modeLabel " +
                    "msgs=${messages.size} promptChars=${prompt.length}）：${error.message ?: error::class.simpleName}"
            )
            AttemptResult(
                text = null,
                hadTransportError = true,
                allowStreamRetry = !isAuthOrNotFoundStatus(code),
                allowShrinkRetry = isShrinkRetryableError(error, code),
                diagnostic = "error model=$model mode=$modeLabel msgs=${messages.size} promptChars=${prompt.length} msg=$errSummary"
            )
        }
    }

    private suspend fun executeSummaryRequest(
        client: OpenAiClient,
        request: ChatRequest,
        useStream: Boolean,
        messageCount: Int,
        promptChars: Int
    ): AttemptResult {
        if (useStream) {
            val contentBuf = StringBuilder()
            var sawReasoning = false
            var completedContent = ""
            var finishReason: String? = null
            client.stream(request.copy(stream = true)).collect { event ->
                when (event) {
                    is StreamEvent.Content -> contentBuf.append(event.text)
                    is StreamEvent.Reasoning -> sawReasoning = true
                    is StreamEvent.Completed -> {
                        completedContent = event.content
                        finishReason = event.finishReason
                    }
                    else -> Unit
                }
            }
            // 仅在没有收到 reasoning 时才回退 Completed.content，防止把纯思考过程当成摘要
            val text = contentBuf.toString().ifBlank { if (!sawReasoning) completedContent else "" }
            if (text.isBlank()) {
                AppLog.warn(
                    "compress",
                    "上下文压缩流式返回空正文（model=${request.model} msgs=$messageCount " +
                        "promptChars=$promptChars finishReason=$finishReason sawReasoning=$sawReasoning）"
                )
                return AttemptResult(
                    text = null,
                    hadTransportError = false,
                    exhaustedLength = (finishReason == "length"),
                    allowStreamRetry = (finishReason == "length"),
                    allowShrinkRetry = true,
                    diagnostic = "empty-content model=${request.model} mode=stream msgs=$messageCount promptChars=$promptChars finishReason=$finishReason sawReasoning=$sawReasoning"
                )
            }
            return AttemptResult(text = text, hadTransportError = false)
        }

        val response = client.chatCancellable(request.copy(stream = false))
        val choice = response.choices.firstOrNull()
        val finishReason = choice?.finishReason
        val message = choice?.message
        val sawReasoning = hasReasoningContent(message)
        val text = extractMessageText(message?.content)
        if (text.isBlank()) {
            val reasonHint = if (finishReason == "length") "（可能被推理思考耗尽 max_tokens）" else ""
            AppLog.warn(
                "compress",
                "上下文压缩返回空正文$reasonHint（model=${request.model} msgs=$messageCount " +
                    "promptChars=$promptChars finishReason=$finishReason sawReasoning=$sawReasoning）"
            )
            return AttemptResult(
                text = null,
                hadTransportError = false,
                exhaustedLength = (finishReason == "length"),
                allowStreamRetry = true,
                allowShrinkRetry = true,
                diagnostic = "empty-content model=${request.model} mode=non-stream msgs=$messageCount promptChars=$promptChars finishReason=$finishReason sawReasoning=$sawReasoning"
            )
        }
        return AttemptResult(text = text, hadTransportError = false)
    }

    private fun extractMessageText(content: JsonElement?): String = when (content) {
        is JsonPrimitive -> content.contentOrNull.orEmpty()
        is JsonArray -> buildString {
            for (part in content) {
                val obj = part as? JsonObject ?: continue
                val type = (obj["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                if (type != null && type in REASONING_BLOCK_TYPES) continue
                if (type == null || type in TEXT_BLOCK_TYPES) {
                    val piece = (obj["text"] as? JsonPrimitive)?.contentOrNull
                    if (!piece.isNullOrEmpty()) append(piece)
                }
            }
        }
        else -> ""
    }

    private fun hasReasoningContent(message: WireMessage?): Boolean {
        if (message == null) return false
        if (!message.reasoningContent.isNullOrBlank() || !message.reasoning.isNullOrBlank()) return true
        val arr = message.content as? JsonArray ?: return false
        return arr.any { part ->
            val type = (part as? JsonObject)?.get("type")
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }
            type != null && type in REASONING_BLOCK_TYPES
        }
    }

    private fun extractHttpStatusCode(error: Throwable): Int? {
        if (error is ApiHttpException) return error.statusCode
        val msg = error.message ?: return null
        return HTTP_STATUS_CODE_PATTERN.find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun isAuthOrNotFoundStatus(statusCode: Int?): Boolean =
        statusCode in setOf(401, 403, 404)

    private fun isShrinkRetryableError(error: Throwable, statusCode: Int?): Boolean {
        if (statusCode in setOf(401, 403, 404, 429)) return false
        if (statusCode == 400) {
            val lower = error.message?.lowercase().orEmpty()
            return CONTEXT_LIMIT_KEYWORDS.any { lower.contains(it) }
        }
        return true
    }
}
