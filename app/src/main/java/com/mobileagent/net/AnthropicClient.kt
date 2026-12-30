package com.mobileagent.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException

/**
 * Native Anthropic Messages API transport, adapted to Tolvik's existing OpenAiClient contract.
 * The public AgentRunner/clientFactory contract remains unchanged.
 */
class AnthropicClient(
    baseUrl: String,
    apiKey: String,
    apiPath: String = "",
    extraHeaders: Map<String, String> = emptyMap(),
    private val anthropicHttp: OkHttpClient = OpenAiClient.shared,
    private val anthropicStreamingHttp: OkHttpClient = OpenAiClient.streaming,
    private val anthropicJson: Json = Json { ignoreUnknownKeys = true; explicitNulls = false }
) : OpenAiClient(
    baseUrl = baseUrl,
    apiKey = apiKey,
    apiPath = apiPath,
    extraHeaders = extraHeaders,
    http = anthropicHttp,
    streamingHttp = anthropicStreamingHttp
) {
    private val safeBaseUrl = sanitizeBaseUrl(baseUrl)
    private val safeApiKey = sanitizeApiKey(apiKey)
    private val safeApiPath = apiPath.trim()
    private val safeExtraHeaders = extraHeaders
    private val pendingRawAssistantBlocks = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, List<JsonObject>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<JsonObject>>?): Boolean =
                size > MAX_RAW_ASSISTANT_BLOCK_ENTRIES
        }
    )
    private val cacheControlDisabledModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val mergeTrailingContextModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun isCacheControlEnabledFor(model: String): Boolean =
        model.trim().lowercase() !in cacheControlDisabledModels

    private fun disableCacheControlFor(model: String) {
        cacheControlDisabledModels.add(model.trim().lowercase())
    }

    private fun shouldMergeTrailingContextFor(model: String): Boolean =
        model.trim().lowercase() in mergeTrailingContextModels

    private fun enableMergeTrailingContextFor(model: String) {
        mergeTrailingContextModels.add(model.trim().lowercase())
    }

    private fun snapshotRawAssistantBlocks(): Map<String, List<JsonObject>> =
        synchronized(pendingRawAssistantBlocks) { pendingRawAssistantBlocks.toMap() }

    private fun isCacheControlRejected(code: Int, body: String): Boolean =
        code == 400 && body.contains("cache_control", ignoreCase = true)

    private fun isUserAlternationRejected(code: Int, body: String): Boolean =
        code == 400 && (
            body.contains("alternate", ignoreCase = true) ||
                body.contains("consecutive", ignoreCase = true) ||
                body.contains("two user", ignoreCase = true)
            )

    private class CacheControlRejectedException : RuntimeException()

    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
        val modelKey = request.model.trim().lowercase()
        var useCache = isCacheControlEnabledFor(modelKey)
        var mergeTrailingContext = shouldMergeTrailingContextFor(modelKey)
        val rawBlocksSnapshot = snapshotRawAssistantBlocks()
        var payload = AnthropicMessageMapper.requestBody(
            request = request,
            stream = true,
            rawAssistantBlocks = rawBlocksSnapshot,
            enableCacheControl = useCache,
            mergeTrailingContextIntoUser = mergeTrailingContext
        )
        val activeCall = java.util.concurrent.atomic.AtomicReference(
            anthropicStreamingHttp.newCall(
                apiRequest("messages", payload.toString().toRequestBody(JSON_MEDIA))
            )
        )
        // 与 OpenAI 流式传输保持相同的取消语义：进入 Cancelling 即关闭 socket，
        // 用 AtomicReference 保证重试切换 Call 时的跨线程可见性。
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCancellation { activeCall.get().cancel() }

        try {
            var response = activeCall.get().execute()
            repeat(2) {
                if (response.isSuccessful) return@repeat
                val (errCode, errBody, errRetryAfter) = response.use { failed ->
                    Triple(failed.code, readBodyBounded(failed, ERROR_BODY_MAX_BYTES), parseRetryAfterMillis(failed.header("Retry-After")))
                }
                when {
                    useCache && isCacheControlRejected(errCode, errBody) -> {
                        disableCacheControlFor(modelKey)
                        useCache = false
                    }
                    !mergeTrailingContext && isUserAlternationRejected(errCode, errBody) -> {
                        enableMergeTrailingContextFor(modelKey)
                        mergeTrailingContext = true
                    }
                    else -> {
                        throw apiError("Claude Messages", errCode, errBody, errRetryAfter)
                    }
                }
                payload = AnthropicMessageMapper.requestBody(
                    request = request,
                    stream = true,
                    rawAssistantBlocks = rawBlocksSnapshot,
                    enableCacheControl = useCache,
                    mergeTrailingContextIntoUser = mergeTrailingContext
                )
                currentCoroutineContext().ensureActive()
                val nextCall = anthropicStreamingHttp.newCall(
                    apiRequest("messages", payload.toString().toRequestBody(JSON_MEDIA))
                )
                activeCall.set(nextCall)
                if (!currentCoroutineContext().isActive) {
                    nextCall.cancel()
                    currentCoroutineContext().ensureActive()
                }
                response = nextCall.execute()
            }
            response.use { res ->
                if (!res.isSuccessful) {
                    throw apiError("Claude Messages", res.code, readBodyBounded(res, ERROR_BODY_MAX_BYTES), parseRetryAfterMillis(res.header("Retry-After")))
                }
                val response = res
                val source = response.body?.source() ?: throw IOException("Claude API 返回空响应体")
                val accumulator = AnthropicStreamAccumulator(anthropicJson)
                var eventName: String? = null
                val data = StringBuilder()

                suspend fun flushEvent() {
                    if (data.isEmpty()) {
                        eventName = null
                        return
                    }
                    val events = accumulator.accept(eventName, data.toString())
                    data.setLength(0)
                    eventName = null
                    events.forEach { emit(it) }
                }

                while (!source.exhausted()) {
                    currentCoroutineContext().ensureActive()
                    // 带上限读行（1.23.15）：见 readUtf8LineCapped
                    val line = source.readUtf8LineCapped() ?: break
                    when {
                        line.isEmpty() -> {
                            flushEvent()
                            if (accumulator.isMessageStopped) break
                        }
                        line.startsWith(":") -> Unit // SSE comment / keep-alive
                        line.startsWith("event:") -> eventName = line.substringAfter(':').trim()
                        line.startsWith("data:") -> {
                            val chunk = line.substringAfter(':').trimStart()
                            if (data.length + chunk.length + 1 > MAX_SSE_EVENT_CHARS) {
                                throw IOException("Claude 流式单条 SSE 事件超过大小上限")
                            }
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(chunk)
                        }
                    }
                }
                flushEvent()

                val completed = accumulator.complete()
                if (completed.toolCalls.isNotEmpty()) {
                    val contentKey = completed.content.takeIf { it.isNotBlank() }?.let(::JsonPrimitive)
                    pendingRawAssistantBlocks[
                        AnthropicMessageMapper.assistantKey(contentKey, completed.toolCalls)
                    ] = completed.rawContentBlocks
                }
                emit(
                    StreamEvent.Completed(
                        content = completed.content,
                        toolCalls = completed.toolCalls,
                        finishReason = completed.finishReason,
                        usage = completed.usage
                    )
                )
            }
        } catch (e: IOException) {
            // 与 OpenAI 流式一致：取消时 socket 被主动关闭，阻塞中的 read 抛
            // SocketException("Socket closed")；协程已取消则静默结束流，不当作网络失败。
            if (!currentCoroutineContext().isActive) return@flow
            throw e
        } finally {
            cancelHandle?.dispose()
        }
    }.flowOn(Dispatchers.IO)

    override fun chat(request: ChatRequest): NonStreamResponse {
        val nonStreamRequest = request.copy(stream = false)
        val modelKey = nonStreamRequest.model.trim().lowercase()
        val rawBlocks = snapshotRawAssistantBlocks()
        var useCache = isCacheControlEnabledFor(modelKey)
        var mergeTrailingContext = shouldMergeTrailingContextFor(modelKey)
        val payload = AnthropicMessageMapper.requestBody(
            request = nonStreamRequest,
            stream = false,
            rawAssistantBlocks = rawBlocks,
            enableCacheControl = useCache,
            mergeTrailingContextIntoUser = mergeTrailingContext
        )
        var response = anthropicHttp.newCall(apiRequest("messages", payload.toString().toRequestBody(JSON_MEDIA))).execute()
        repeat(2) {
            if (response.isSuccessful) return@repeat
            val (errCode, errBody, errRetryAfter) = response.use { failed ->
                Triple(failed.code, readBodyBounded(failed, ERROR_BODY_MAX_BYTES), parseRetryAfterMillis(failed.header("Retry-After")))
            }
            when {
                useCache && isCacheControlRejected(errCode, errBody) -> {
                    disableCacheControlFor(modelKey)
                    useCache = false
                }
                !mergeTrailingContext && isUserAlternationRejected(errCode, errBody) -> {
                    enableMergeTrailingContextFor(modelKey)
                    mergeTrailingContext = true
                }
                else -> {
                    throw apiError("Claude Messages", errCode, errBody, errRetryAfter)
                }
            }
            val fallbackPayload = AnthropicMessageMapper.requestBody(
                request = nonStreamRequest,
                stream = false,
                rawAssistantBlocks = rawBlocks,
                enableCacheControl = useCache,
                mergeTrailingContextIntoUser = mergeTrailingContext
            )
            response = anthropicHttp.newCall(apiRequest("messages", fallbackPayload.toString().toRequestBody(JSON_MEDIA))).execute()
        }
        response.use { res ->
            if (!res.isSuccessful) {
                throw apiError("Claude Messages", res.code, readBodyBounded(res, ERROR_BODY_MAX_BYTES), parseRetryAfterMillis(res.header("Retry-After")))
            }
            val root = runCatching {
                (anthropicJson.parseToJsonElement(readBodyBounded(res, API_JSON_MAX_BYTES)) as? kotlinx.serialization.json.JsonObject ?: throw java.io.IOException("Claude API 返回了非 JSON 对象响应"))
            }
                .getOrElse { throw IOException("Claude API 响应 JSON 格式无效", it) }
            val mapped = mapNonStreamResponse(root)
            val message = mapped.choices.firstOrNull()?.message
            if (!message?.toolCalls.isNullOrEmpty()) {
                val key = AnthropicMessageMapper.assistantKey(message?.content, message?.toolCalls.orEmpty())
                pendingRawAssistantBlocks[key] = root.contentBlocks()
            }
            return mapped
        }
    }

    private class UserAlternationRejectedException : Exception()

    /** Claude 非流式请求也必须随协程取消关闭底层 HTTP Call。 */
    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse {
        val nonStreamRequest = request.copy(stream = false)
        val modelKey = nonStreamRequest.model.trim().lowercase()
        val rawBlocks = snapshotRawAssistantBlocks()
        suspend fun executeOnce(enableCache: Boolean, mergeTrailingContext: Boolean): NonStreamResponse {
            val payload = AnthropicMessageMapper.requestBody(
                request = nonStreamRequest,
                stream = false,
                rawAssistantBlocks = rawBlocks,
                enableCacheControl = enableCache,
                mergeTrailingContextIntoUser = mergeTrailingContext
            )
            return anthropicHttp.executeMappedCancellable(
                apiRequest("messages", payload.toString().toRequestBody(JSON_MEDIA))
            ) { response ->
                if (!response.isSuccessful) {
                    val errBody = readBodyBounded(response, ERROR_BODY_MAX_BYTES)
                    if (enableCache && isCacheControlRejected(response.code, errBody)) {
                        throw CacheControlRejectedException()
                    }
                    if (!mergeTrailingContext && isUserAlternationRejected(response.code, errBody)) {
                        throw UserAlternationRejectedException()
                    }
                    throw apiError("Claude Messages", response.code, errBody, parseRetryAfterMillis(response.header("Retry-After")))
                }
                val root = runCatching {
                    (anthropicJson.parseToJsonElement(readBodyBounded(response, API_JSON_MAX_BYTES)) as? kotlinx.serialization.json.JsonObject ?: throw java.io.IOException("Claude API 返回了非 JSON 对象响应"))
                }.getOrElse { throw IOException("Claude API 响应 JSON 格式无效", it) }
                val mapped = mapNonStreamResponse(root)
                val message = mapped.choices.firstOrNull()?.message
                if (!message?.toolCalls.isNullOrEmpty()) {
                    val key = AnthropicMessageMapper.assistantKey(message?.content, message?.toolCalls.orEmpty())
                    pendingRawAssistantBlocks[key] = root.contentBlocks()
                }
                mapped
            }
        }
        var useCache = isCacheControlEnabledFor(modelKey)
        var mergeTrailingContext = shouldMergeTrailingContextFor(modelKey)
        repeat(3) {
            try {
                return executeOnce(useCache, mergeTrailingContext)
            } catch (_: CacheControlRejectedException) {
                disableCacheControlFor(modelKey)
                useCache = false
            } catch (_: UserAlternationRejectedException) {
                enableMergeTrailingContextFor(modelKey)
                mergeTrailingContext = true
            }
        }
        return executeOnce(useCache, mergeTrailingContext)
    }

    override fun listModelInfo(): List<ModelInfo> = listModels().map { ModelInfo(id = it) }

    override fun listModels(): List<String> {
        val url = apiUrl("models").newBuilder().addQueryParameter("limit", "100").build()
        val request = apiBaseRequest(url).get().build()
        anthropicHttp.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw apiError("Claude 模型列表", response.code, readBodyBounded(response, ERROR_BODY_MAX_BYTES), parseRetryAfterMillis(response.header("Retry-After")))
            }
            val root = runCatching {
                (anthropicJson.parseToJsonElement(readBodyBounded(response, API_JSON_MAX_BYTES)) as? kotlinx.serialization.json.JsonObject ?: throw java.io.IOException("Claude API 返回了非 JSON 对象响应"))
            }
                .getOrElse { throw IOException("Claude 模型列表 JSON 格式无效", it) }
            return (root["data"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.string("id") }
                .filter { it.isNotBlank() }
                .distinct()
                .sorted()
        }
    }

    override fun transcribe(audio: File, model: String): String =
        throw IOException("Anthropic Messages API 不提供 OpenAI 兼容的 audio/transcriptions 接口")

    override fun embed(texts: List<String>, model: String): List<FloatArray> =
        throw IOException("Anthropic Claude API 不提供通用 embeddings 接口")

    override fun generateImage(prompt: String, model: String, size: String, path: String): ByteArray =
        throw IOException("Anthropic Claude API 不提供 images/generations 接口")

    override fun generateImageDetailed(
        prompt: String,
        model: String,
        size: String,
        path: String,
        options: ImageGenerationOptions
    ): GeneratedImageResult = throw IOException("Anthropic Claude API 不提供 images/generations 接口")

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
    ): ByteArray = throw IOException("Anthropic Claude API 不提供 videos/generations 接口")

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
    ): VideoSubmitResult = throw IOException("Anthropic Claude API 不提供 videos/generations 接口")

    override fun pollVideoTask(
        taskId: String,
        path: String,
        resultPath: String,
        maxWaitMs: Long,
        model: String
    ): VideoPollResult = throw IOException("Anthropic Claude API 不提供 videos/generations 接口")

    private fun mapNonStreamResponse(root: JsonObject): NonStreamResponse {
        val contentBlocks = root.contentBlocks()
        val text = contentBlocks.mapNotNull { it.string("text")?.takeIf { value -> it.string("type") == "text" } }
            .joinToString("")
        val thinking = contentBlocks.mapNotNull {
            if (it.string("type") == "thinking") it.string("thinking") else null
        }.joinToString("")
        val tools = contentBlocks.mapNotNull { block ->
            if (block.string("type") != "tool_use") return@mapNotNull null
            val id = block.string("id") ?: return@mapNotNull null
            val name = block.string("name") ?: return@mapNotNull null
            val input = block["input"] as? JsonObject ?: JsonObject(emptyMap())
            WireToolCall(id, function = WireFunctionCall(name, input.toString()))
        }
        val message = WireMessage(
            role = "assistant",
            content = text.takeIf { it.isNotBlank() }?.let(::JsonPrimitive),
            // For tool-use turns the full signed thinking blocks are replayed from the cache.
            // Do not let AgentRunner's OpenAI-style reasoning fallback rewrite an empty content
            // field into visible text, otherwise the raw-block cache key would no longer match.
            reasoningContent = thinking.takeIf { it.isNotBlank() && tools.isEmpty() },
            toolCalls = tools.takeIf { it.isNotEmpty() }
        )
        val usageRoot = root["usage"] as? JsonObject ?: JsonObject(emptyMap())
        val cacheCreationTokens = usageRoot.int("cache_creation_input_tokens") ?: 0
        val cacheReadTokens = usageRoot.int("cache_read_input_tokens") ?: 0
        val usage = WireUsage(
            // Tolvik's usage contract includes cache creation/read tokens in total prompt tokens.
            promptTokens = (usageRoot.int("input_tokens") ?: 0) + cacheCreationTokens + cacheReadTokens,
            completionTokens = usageRoot.int("output_tokens") ?: 0,
            promptCacheHitTokens = cacheReadTokens,
            cacheCreationTokens = cacheCreationTokens
        )
        val finish = root.string("stop_reason")?.let { if (it == "tool_use") "tool_calls" else it }
        return NonStreamResponse(
            choices = listOf(NonStreamChoice(message = message, finishReason = finish)),
            usage = usage
        )
    }

    private fun apiRequest(path: String, body: okhttp3.RequestBody): Request =
        apiBaseRequest(apiUrl(path))
            .post(body)
            .build()

    private fun apiBaseRequest(url: HttpUrl): Request.Builder {
        if (safeApiKey.isNotEmpty()) {
            findInvalidApiKeyChar(safeApiKey)?.let { bad ->
                throw IOException(
                    "API Key 包含非法字符（U+${bad.code.toString(16).uppercase().padStart(4, '0')}）：请检查是否混入了中文、全角标点或说明文字，在 设置 → 模型 里重新粘贴纯密钥后重试。"
                )
            }
        }
        val builder = Request.Builder()
            .url(url)
            .header("x-api-key", safeApiKey)
            .header("anthropic-version", API_VERSION)
            .header("Content-Type", "application/json")
        safeExtraHeaders.forEach { (key, value) -> builder.header(key, value) }
        return builder
    }

    private fun apiUrl(defaultPath: String): HttpUrl {
        val base = safeBaseUrl.toHttpUrlOrNull()
            ?: throw IOException("Anthropic Base URL 无效：请使用 http:// 或 https:// 地址")
        val configuredMessagesPath = safeApiPath.takeIf { path ->
            path.isNotBlank() &&
                (path.trim().equals("messages", ignoreCase = true) || path.trimEnd('/').endsWith("/messages", ignoreCase = true))
        }?.trim()?.trimStart('/').orEmpty()
        val rawPath = when {
            defaultPath == "messages" && configuredMessagesPath.isNotBlank() -> configuredMessagesPath
            defaultPath == "models" && configuredMessagesPath.isNotBlank() ->
                configuredMessagesPath.substringBeforeLast("/messages", missingDelimiterValue = "")
                    .let { prefix -> if (prefix.isBlank()) "models" else "$prefix/models" }
            defaultPath == "messages" -> if (safeBaseUrl.endsWith("/v1")) "messages" else "v1/messages"
            defaultPath == "models" -> if (safeBaseUrl.endsWith("/v1")) "models" else "v1/models"
            else -> defaultPath.trim().trimStart('/')
        }
        val normalizedPath = if (base.encodedPath.trimEnd('/').endsWith("/v1") && rawPath.startsWith("v1/")) {
            rawPath.removePrefix("v1/")
        } else rawPath
        val finalPath = base.encodedPath.trimEnd('/') + "/" + normalizedPath
        return base.newBuilder().encodedPath(finalPath).build()
    }

    private fun apiError(what: String, code: Int, body: String, retryAfterMs: Long? = null): ApiHttpException {
        val rawDetail = runCatching {
            val root = anthropicJson.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject ?: throw java.io.IOException("Claude API 返回了非 JSON 对象响应")
            (root["error"] as? JsonObject)?.string("message")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: body.take(400).ifBlank { "服务端未提供错误详情" }
        val detail = com.mobileagent.util.redact(rawDetail)
        return ApiHttpException(
            statusCode = code,
            retryAfterMs = retryAfterMs,
            message = "$what 失败 HTTP $code：$detail"
        )
    }

    private fun JsonObject.contentBlocks(): List<JsonObject> =
        (this["content"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(name: String): Int? =
        (this[name] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    companion object {
        private const val MAX_SSE_EVENT_CHARS = 2 * 1024 * 1024
        private const val MAX_RAW_ASSISTANT_BLOCK_ENTRIES = 64
        const val API_VERSION = "2026-10-21"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}

/** Protocol dispatch is based on the actual endpoint, so no AgentRunner signature change is needed. */
internal fun createProviderClient(
    baseUrl: String,
    apiKey: String,
    apiPath: String,
    headers: Map<String, String>
): OpenAiClient {
    val host = sanitizeBaseUrl(baseUrl).toHttpUrlOrNull()?.host.orEmpty()
    val anthropicHeader = headers.keys.any { it.equals("anthropic-version", ignoreCase = true) }
    val anthropicMessagesPath = apiPath.trim().lowercase().let { path ->
        path.endsWith("/messages") || path == "messages"
    }
    return if (host == "api.anthropic.com" || host.endsWith(".anthropic.com") || anthropicHeader || anthropicMessagesPath) {
        AnthropicClient(baseUrl, apiKey, apiPath, headers)
    } else {
        OpenAiClient(baseUrl, apiKey, apiPath, headers)
    }
}
