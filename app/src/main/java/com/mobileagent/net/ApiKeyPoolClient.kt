package com.mobileagent.net

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow

/**
 * OpenAiClient 兼容代理：对话与所有旁路 API 共用同一套 Key 池租约、健康状态和 Retry-After 冷却。
 * 同一客户端实例内固定 Key，明确的 401/403/429 拒绝且请求尚未产生副作用时才换 Key。
 */
internal class ApiKeyPoolClient(
    private val providerId: String,
    private val baseUrl: String,
    private val fallbackApiKey: String,
    private val apiPath: String,
    private val headers: Map<String, String>,
    private val poolManager: ApiKeyPoolManager,
    private val delegateFactory: (String) -> OpenAiClient = { key ->
        createProviderClient(baseUrl, key, apiPath, headers)
    },
    private val delayMs: (Long) -> Unit = { Thread.sleep(it) },
    private val waitRandom: () -> Double = { kotlin.random.Random.nextDouble() },
    private val delaySuspendMs: suspend (Long) -> Unit = { delay(it) }
) : OpenAiClient(baseUrl, fallbackApiKey, apiPath, headers) {

    // 一个 Agent run 内固定同一 Key。Claude 原生协议会在客户端保留 tool_use 原始块，
    // 若工具调用前后轮换 Key，会丢失这些状态；不同 run 仍由池策略分配不同 Key。
    @Volatile private var pinnedKeyId: String? = null
    @Volatile private var cachedDelegate: Pair<String, OpenAiClient>? = null
    @Volatile private var stickySessionId: Long? = null

    /** 绑定当前会话 ID，供 KeyPoolStrategy.SESSION_STICKY 跨轮次路由到同一把 Key。 */
    internal fun bindSession(sessionId: Long) {
        stickySessionId = sessionId
    }

    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
        // ④ 单 Key 池首次 401 时允许穿透冷却强制重试一次；一次调用最多一次，避免死循环。
        var forcedRetryUsed = false
        var allowForcedRepeat = false
        val triedKeyIds = mutableSetOf<String>()
        var lastError: Throwable? = null
        while (true) {
            val lease = acquireLeaseSuspend(allowCooldownOverride = forcedRetryUsed)
            if (lease.keyId.isNotEmpty() && !triedKeyIds.add(lease.keyId)) {
                if (allowForcedRepeat) {
                    allowForcedRepeat = false
                } else {
                    poolManager.release(lease)
                    throw lastError ?: IllegalStateException("API Key 池中所有可用密钥均已尝试失败")
                }
            }
            val delegate = try {
                delegateFor(lease)
            } catch (error: Throwable) {
                poolManager.release(lease)
                throw error
            }
            var emittedAny = false
            var downstreamError: Throwable? = null
            try {
                delegate.stream(request).collect { event ->
                    emittedAny = true
                    try {
                        emit(event)
                    } catch (e: Throwable) {
                        downstreamError = e
                        throw e
                    }
                }
                if (!currentCoroutineContext().isActive) {
                    poolManager.release(lease)
                    throw CancellationException("stream cancelled")
                }
                poolManager.reportSuccess(lease)
                break
            } catch (error: Throwable) {
                if (error is CancellationException || error === downstreamError) {
                    poolManager.release(lease)
                    throw error
                }
                val http = error as? ApiHttpException
                val statusCode = http?.statusCode ?: httpCode(error)
                if (emittedAny && statusCode == null) {
                    // 已成功吐出部分流式内容后的网络断开/FIN 不属于 Key 鉴权或限流故障，避免误冷却健康 Key
                    poolManager.release(lease)
                } else {
                    poolManager.reportFailure(
                        lease,
                        statusCode,
                        http?.retryAfterMs,
                        ApiKeyPoolManager.FailureScope.PRIMARY
                    )
                }
                // 仅对服务端明确拒绝且尚未输出任何事件的 OpenAI 兼容请求自动换 Key。
                // 不对网络中断/5xx 重试（可能已计费），也不对 Claude 原生协议换 Key。
                val code = http?.statusCode ?: httpCode(error)
                val safeToRotate = !emittedAny && delegate !is AnthropicClient &&
                    http?.allowKeyRotation != false && (code == 401 || code == 403 || code == 429)
                if (!safeToRotate) throw error
                if (!poolManager.hasConfiguredPool(providerId)) throw error
                val hasAlternative = poolManager.availableCountExcluding(providerId, lease.keyId) > 0
                // 池内已无其它可用 Key（典型：只有一把 Key）：穿透刚写入的短冷却，用同一把立即再试一次。
                if (!hasAlternative && code == 401 && !forcedRetryUsed) {
                    forcedRetryUsed = true
                    allowForcedRepeat = true
                    lastError = error
                    clearPinnedKey(lease.keyId)
                    continue
                }
                if (!hasAlternative) throw error
                lastError = error
                clearPinnedKey(lease.keyId)
            }
        }
    }

    override fun chat(request: ChatRequest): NonStreamResponse {
        var forcedRetryUsed = false
        var allowForcedRepeat = false
        val triedKeyIds = mutableSetOf<String>()
        var lastError: Throwable? = null
        while (true) {
            val lease = acquireLease(allowCooldownOverride = forcedRetryUsed)
            if (lease.keyId.isNotEmpty() && !triedKeyIds.add(lease.keyId)) {
                if (allowForcedRepeat) {
                    allowForcedRepeat = false
                } else {
                    poolManager.release(lease)
                    throw lastError ?: IllegalStateException("API Key 池中所有可用密钥均已尝试失败")
                }
            }
            val delegate = try {
                delegateFor(lease)
            } catch (error: Throwable) {
                poolManager.release(lease)
                throw error
            }
            try {
                return delegate.chat(request).also { poolManager.reportSuccess(lease) }
            } catch (error: Throwable) {
                if (error is CancellationException) {
                    poolManager.release(lease)
                    throw error
                }
                val http = error as? ApiHttpException
                poolManager.reportFailure(
                    lease,
                    http?.statusCode ?: httpCode(error),
                    http?.retryAfterMs,
                    ApiKeyPoolManager.FailureScope.PRIMARY
                )
                // 非流式请求只有收到明确 401/403/429 拒绝时才换 Key，网络/5xx 不自动重放。
                val code = http?.statusCode ?: httpCode(error)
                val safeToRotate = delegate !is AnthropicClient && http?.allowKeyRotation != false &&
                    (code == 401 || code == 403 || code == 429)
                if (!safeToRotate) throw error
                if (!poolManager.hasConfiguredPool(providerId)) throw error
                val hasAlternative = poolManager.availableCountExcluding(providerId, lease.keyId) > 0
                if (!hasAlternative && code == 401 && !forcedRetryUsed) {
                    forcedRetryUsed = true
                    allowForcedRepeat = true
                    lastError = error
                    clearPinnedKey(lease.keyId)
                    continue
                }
                if (!hasAlternative) throw error
                lastError = error
                clearPinnedKey(lease.keyId)
            }
        }
    }

    /** 与同步 chat 使用相同的 Key 租约/轮换策略，但在协程取消时释放租约并关闭 delegate Call。 */
    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse {
        var forcedRetryUsed = false
        var allowForcedRepeat = false
        val triedKeyIds = mutableSetOf<String>()
        var lastError: Throwable? = null
        while (true) {
            val lease = acquireLeaseSuspend(allowCooldownOverride = forcedRetryUsed)
            if (lease.keyId.isNotEmpty() && !triedKeyIds.add(lease.keyId)) {
                if (allowForcedRepeat) {
                    allowForcedRepeat = false
                } else {
                    poolManager.release(lease)
                    throw lastError ?: IllegalStateException("API Key 池中所有可用密钥均已尝试失败")
                }
            }
            val delegate = try {
                delegateFor(lease)
            } catch (error: Throwable) {
                poolManager.release(lease)
                throw error
            }
            try {
                return delegate.chatCancellable(request).also { poolManager.reportSuccess(lease) }
            } catch (error: Throwable) {
                if (error is CancellationException) {
                    poolManager.release(lease)
                    throw error
                }
                val http = error as? ApiHttpException
                poolManager.reportFailure(
                    lease,
                    http?.statusCode ?: httpCode(error),
                    http?.retryAfterMs,
                    ApiKeyPoolManager.FailureScope.PRIMARY
                )
                val code = http?.statusCode ?: httpCode(error)
                val safeToRotate = delegate !is AnthropicClient && http?.allowKeyRotation != false &&
                    (code == 401 || code == 403 || code == 429)
                if (!safeToRotate) throw error
                if (!poolManager.hasConfiguredPool(providerId)) throw error
                val hasAlternative = poolManager.availableCountExcluding(providerId, lease.keyId) > 0
                if (!hasAlternative && code == 401 && !forcedRetryUsed) {
                    forcedRetryUsed = true
                    allowForcedRepeat = true
                    lastError = error
                    clearPinnedKey(lease.keyId)
                    continue
                }
                if (!hasAlternative) throw error
                lastError = error
                clearPinnedKey(lease.keyId)
            }
        }
    }

    /** 语音转写、Embedding、模型列表与图片生成均走池；每个调用独立报告成功/失败。 */
    override fun transcribe(audio: java.io.File, model: String): String = withKeyLease { it.transcribe(audio, model) }

    override fun embed(texts: List<String>, model: String): List<FloatArray> =
        withKeyLease { it.embed(texts, model) }

    override fun listModels(): List<String> = withKeyLease { it.listModels() }
    override fun listModelInfo(): List<ModelInfo> = withKeyLease { it.listModelInfo() }

    override fun generateImage(prompt: String, model: String, size: String, path: String): ByteArray =
        withKeyLease { it.generateImage(prompt, model, size, path) }

    override fun generateImageDetailed(
        prompt: String,
        model: String,
        size: String,
        path: String,
        options: ImageGenerationOptions
    ): GeneratedImageResult = withKeyLease {
        it.generateImageDetailed(prompt, model, size, path, options)
    }

    override fun generateVideo(
        prompt: String,
        model: String,
        size: String,
        durationSeconds: Int?,
        path: String,
        resultPath: String,
        imageUrl: String,
        resolution: String,
        ratio: String,
        lastImageUrl: String,
        negativePrompt: String,
        referenceImages: List<String>,
        audio: Boolean?,
        promptExtend: Boolean?,
        seed: Long?,
        watermark: Boolean?
    ): ByteArray = withKeyLease {
        it.generateVideo(
            prompt = prompt,
            model = model,
            size = size,
            durationSeconds = durationSeconds,
            path = path,
            resultPath = resultPath,
            imageUrl = imageUrl,
            resolution = resolution,
            ratio = ratio,
            lastImageUrl = lastImageUrl,
            negativePrompt = negativePrompt,
            referenceImages = referenceImages,
            audio = audio,
            promptExtend = promptExtend,
            seed = seed,
            watermark = watermark
        )
    }

    override fun submitVideoTask(
        prompt: String,
        model: String,
        size: String,
        durationSeconds: Int?,
        path: String,
        imageUrl: String,
        resolution: String,
        ratio: String,
        lastImageUrl: String,
        negativePrompt: String,
        referenceImages: List<String>,
        audio: Boolean?,
        promptExtend: Boolean?,
        seed: Long?,
        watermark: Boolean?
    ): VideoSubmitResult = withKeyLease {
        it.submitVideoTask(
            prompt = prompt,
            model = model,
            size = size,
            durationSeconds = durationSeconds,
            path = path,
            imageUrl = imageUrl,
            resolution = resolution,
            ratio = ratio,
            lastImageUrl = lastImageUrl,
            negativePrompt = negativePrompt,
            referenceImages = referenceImages,
            audio = audio,
            promptExtend = promptExtend,
            seed = seed,
            watermark = watermark
        )
    }

    override fun pollVideoTask(
        taskId: String,
        path: String,
        resultPath: String,
        maxWaitMs: Long,
        model: String
    ): VideoPollResult = withKeyLease {
        it.pollVideoTask(taskId, path, resultPath, maxWaitMs, model)
    }

    /**
     * 同步旁路调用统一租 Key。仅对结构化 HTTP 401/403/429 拒绝换 Key；
     * 网络错误、5xx、图片下载错误不自动重放，避免重复计费或重复生成。
     * 失败一律按 [ApiKeyPoolManager.FailureScope.AUXILIARY] 上报：这些接口的 403 通常是
     * 「该模型/端点未开通」，不能因此把整把 Key 判成冷却或鉴权失败、拖垮主对话。
     */
    private fun <T> withKeyLease(block: (OpenAiClient) -> T): T {
        val triedKeyIds = mutableSetOf<String>()
        var lastError: Throwable? = null
        while (true) {
            val lease = acquireLease()
            if (lease.keyId.isNotEmpty() && !triedKeyIds.add(lease.keyId)) {
                poolManager.release(lease)
                throw lastError ?: IllegalStateException("API Key 池中所有可用密钥均已尝试失败")
            }
            val delegate = try {
                delegateFor(lease)
            } catch (error: Throwable) {
                poolManager.release(lease)
                throw error
            }
            try {
                return block(delegate).also { poolManager.reportSuccess(lease) }
            } catch (error: Throwable) {
                if (error is CancellationException) {
                    poolManager.release(lease)
                    throw error
                }
                val http = error as? ApiHttpException
                val code = http?.statusCode ?: httpCode(error)
                if (http?.allowKeyRotation == false || (delegate is AnthropicClient && code == null)) {
                    // Anthropic 不提供转写/Embedding/图像生成接口；这类本地能力缺失不是 Key 故障。
                    poolManager.release(lease)
                } else {
                    poolManager.reportFailure(
                        lease,
                        code,
                        http?.retryAfterMs,
                        ApiKeyPoolManager.FailureScope.AUXILIARY
                    )
                }
                val safeToRotate = delegate !is AnthropicClient && http?.allowKeyRotation != false &&
                    (code == 401 || code == 403 || code == 429)
                if (!safeToRotate || !poolManager.hasConfiguredPool(providerId) ||
                    poolManager.availableCountExcluding(providerId, lease.keyId) == 0
                ) {
                    throw error
                }
                lastError = error
                clearPinnedKey(lease.keyId)
            }
        }
    }

    /**
     * 同一 run 优先固定 Key；但固定 Key 可能被同一供应商的其它并发 run 标记为失效/冷却。
     * 这种情况下，OpenAI 兼容协议可以在当前请求边界安全切换到池内另一把可用 Key，
     * 否则一个团队成员的 401 会让其它仍有健康 Key 的成员也误报“无可用密钥”。
     * Anthropic 原生协议的消息块状态不能跨 Key，因此保持原来的固定 Key 约束。
     */
    /**
     * 协程非阻塞版租约获取：锁内仅做状态判断与租约签发，短冷却等待放在锁外经 [delaySuspendMs] 挂起，
     * 既不占用线程池线程，也能立即响应协程取消。
     */
    private suspend fun acquireLeaseSuspend(allowCooldownOverride: Boolean = false): ApiKeyPoolManager.Lease {
        val (lease, waitMs) = tryAcquireLeaseOrWaitMs(allowCooldownOverride)
        if (lease != null) return lease
        if (waitMs != null) {
            delaySuspendMs(waitMs)
        }
        return finishAcquireLeaseAfterWait(allowCooldownOverride)
    }

    @Synchronized
    private fun tryAcquireLeaseOrWaitMs(allowCooldownOverride: Boolean = false): Pair<ApiKeyPoolManager.Lease?, Long?> {
        if (!poolManager.hasConfiguredPool(providerId)) {
            return poolManager.acquireFallback(providerId, fallbackApiKey) to null
        }
        val pinned = pinnedKeyId
        if (pinned != null) {
            poolManager.acquireSpecific(providerId, pinned)?.let { return it to null }
            if (cachedDelegate?.second is AnthropicClient) {
                throw IOException("供应商 $providerId 当前运行绑定的 Key 已不可用；为避免 Claude 会话状态串 Key，本轮已停止，请重试新一轮")
            }
            pinnedKeyId = null
            cachedDelegate = null
        }
        poolManager.acquire(providerId, stickySessionId)?.also { pinnedKeyId = it.keyId }?.let { return it to null }
        if (allowCooldownOverride) {
            poolManager.acquireIgnoringCooldown(providerId)?.also { pinnedKeyId = it.keyId }?.let { return it to null }
        }
        val minRemaining = poolManager.getMinCooldownRemainingMs(providerId)
        if (minRemaining in 1L..5_000L) {
            val jitter = 0.8 + waitRandom() * 0.4
            return null to (minRemaining * jitter).toLong().coerceIn(1L, 5_000L)
        }
        return null to null
    }

    @Synchronized
    private fun finishAcquireLeaseAfterWait(allowCooldownOverride: Boolean): ApiKeyPoolManager.Lease {
        pinnedKeyId?.let { pinned ->
            poolManager.acquireSpecific(providerId, pinned)?.let { return it }
            if (cachedDelegate?.second is AnthropicClient) {
                throw IOException("供应商 $providerId 当前运行绑定的 Key 已不可用；为避免 Claude 会话状态串 Key，本轮已停止，请重试新一轮")
            }
            pinnedKeyId = null
            cachedDelegate = null
        }
        poolManager.acquire(providerId, stickySessionId)?.also { pinnedKeyId = it.keyId }?.let { return it }
        if (allowCooldownOverride) {
            poolManager.acquireIgnoringCooldown(providerId)?.also { pinnedKeyId = it.keyId }?.let { return it }
        }
        val status = poolManager.availabilityBreakdown(providerId)
        val waitSeconds = (poolManager.getMinCooldownRemainingMs(providerId) + 999L) / 1_000L
        throw IOException(
            "供应商 $providerId 的 Key 池当前没有可用密钥（共 ${status.total} 把：可用 ${status.available}、未启用 ${status.disabled}、未配置/无法解密 ${status.missingSecret}、冷却中 ${status.coolingDown}、最近 401 鉴权失败 ${status.invalid}）；" +
                if (waitSeconds > 0L) "最快约 ${waitSeconds} 秒后可用，可在 Key 池页点「重置状态」立即恢复或稍后重试" else "可在 Key 池页点「重置状态」或稍后重试"
        )
    }

    private fun acquireLease(allowCooldownOverride: Boolean = false): ApiKeyPoolManager.Lease {
        // 与 acquireLeaseSuspend 保持同一锁粒度：仅临界区持锁，避免在监视器锁内 sleep 阻塞同实例并发请求。
        val (lease, waitMs) = tryAcquireLeaseOrWaitMs(allowCooldownOverride)
        if (lease != null) return lease
        if (waitMs != null) {
            delayMs(waitMs)
        }
        return finishAcquireLeaseAfterWait(allowCooldownOverride)
    }

    @Synchronized
    private fun clearPinnedKey(failedKeyId: String) {
        // 同一客户端若有并行请求，旧 Key 的失败不能清掉另一个线程刚建立的新 pin。
        if (pinnedKeyId != failedKeyId) return
        pinnedKeyId = null
        cachedDelegate = null
    }

    @Synchronized
    private fun delegateFor(lease: ApiKeyPoolManager.Lease): OpenAiClient {
        val cached = cachedDelegate
        if (cached != null && cached.first == lease.secret) return cached.second
        return delegateFactory(lease.secret).also { cachedDelegate = lease.secret to it }
    }

    private fun httpCode(error: Throwable): Int? = (error as? ApiHttpException)?.statusCode ?:
        HTTP_CODE_REGEX.find(error.message.orEmpty())?.groupValues?.getOrNull(1)?.toIntOrNull()

    private companion object {
        val HTTP_CODE_REGEX = Regex("\\bHTTP\\s*(?:status\\s*)?(\\d{3})\\b", RegexOption.IGNORE_CASE)
    }
}
