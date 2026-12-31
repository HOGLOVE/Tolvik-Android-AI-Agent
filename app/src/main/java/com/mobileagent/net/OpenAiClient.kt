package com.mobileagent.net

import java.util.Base64
import com.mobileagent.agent.tools.UrlCheck
import com.mobileagent.agent.tools.checkOutboundHost
import com.mobileagent.agent.tools.cleartextGuardInterceptor
import com.mobileagent.agent.tools.ssrfGuardInterceptor
import com.mobileagent.agent.web.SafeDns
import com.mobileagent.util.AppLog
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit


/** /models 的宽容解析：可选能力字段不兼容时保留模型 ID，而不是丢弃整个目录。 */
internal fun parseModelInfoList(parser: Json, payload: String): List<ModelInfo> {
    val root = runCatching { parser.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return emptyList()
    val data = root["data"] as? JsonArray ?: return emptyList()
    return data.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = (item["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        // 代理端点可能把可选能力字段写成未知类型；单条 metadata 解码失败时，保留模型 ID。
        runCatching { parser.decodeFromJsonElement(ModelInfo.serializer(), item) }
            .getOrElse { ModelInfo(id = id) }
    }
}

sealed interface StreamEvent {
    data class Content(val text: String) : StreamEvent

    /** 思考过程（reasoning）增量，与正文分开，便于统计思考耗时。 */
    data class Reasoning(val text: String) : StreamEvent

    /** Raw provider-side tool event; adapter normalizes it before reaching the UI. */
    data class ProviderToolEvent(val payload: kotlinx.serialization.json.JsonElement) : StreamEvent

    data class Completed(
        val content: String,
        val toolCalls: List<WireToolCall>,
        val finishReason: String?,
        val usage: WireUsage? = null,
        val serverToolCalls: kotlinx.serialization.json.JsonElement? = null,
        val annotations: kotlinx.serialization.json.JsonElement? = null
    ) : StreamEvent
}

open class OpenAiClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val apiPath: String = "",
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val http: OkHttpClient = shared,
    private val streamingHttp: OkHttpClient = streaming,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        // 不发送 null 字段（如 reasoning_content / tools / reasoning_effort 为空时不写进请求）
        explicitNulls = false
    }
) {
    /**
     * 去掉首尾空白后的 Base URL / API Key。
     * 用户从网页或聊天里复制 Key 常带上换行或空格，拼进请求头就是
     * `Authorization: Bearer sk-xxx `——服务端一律判 401，而用户看着 Key 是对的，
     * 表现成「Key 没错但用不了」。Base URL 同理，带空格会让 URL 解析或路由出错。
     */
    private val safeBaseUrl: String = sanitizeBaseUrl(baseUrl)
    private val safeApiKey: String = sanitizeApiKey(apiKey)

    /**
     * 流式请求：边收边发 Content 增量，流结束后发一次 Completed
     * （含完整文本与按 index 拼回的工具调用）。部分服务端不发 [DONE]，
     * 因此以流自然结束作为完成信号。
     */
    open fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
        val payload = json.encodeToString(ChatRequest.serializer(), request)
        val httpRequest = buildRequest(payload.toRequestBody(JSON_MEDIA))

        // 流式走专用的 streamingHttp（更宽的 read/call 超时），非流式走 http。
        val call = streamingHttp.newCall(httpRequest)
        // 必须在 Job 进入 Cancelling 时取消 socket，而不是等 Job 完全完成。
        // 流式 readUtf8Line 可能阻塞数分钟；普通 invokeOnCompletion 要等它返回才触发，
        // 会形成「等流结束才取消请求、等取消请求才让流结束」的循环等待。
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCancellation { call.cancel() }

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    failRequest("对话请求", response)
                }
                val source = response.body?.source() ?: throw IOException("空响应体")

                val text = StringBuilder()
                val reasoning = StringBuilder()
                val toolAccumulator = StreamAccumulator()
                var finishReason: String? = null
                var usage: WireUsage? = null
                var serverToolCalls: kotlinx.serialization.json.JsonElement? = null
                var annotations: kotlinx.serialization.json.JsonElement? = null

                var sawDone = false
                val sseBuf = StringBuilder()
                suspend fun nextEventPayload(): String? {
                    while (true) {
                        if (source.exhausted()) {
                            return if (sseBuf.isNotEmpty()) sseBuf.toString().also { sseBuf.setLength(0) } else null
                        }
                        currentCoroutineContext().ensureActive()
                        // 带上限读行：服务端吐不带换行的超长数据时抛 IOException，而不是缓冲到 OOM（1.23.15）
                        val line = source.readUtf8LineCapped()
                        if (line == null) {
                            return if (sseBuf.isNotEmpty()) sseBuf.toString().also { sseBuf.setLength(0) } else null
                        }
                        if (line.isEmpty()) {
                            if (sseBuf.isNotEmpty()) {
                                return sseBuf.toString().also { sseBuf.setLength(0) }
                            }
                            continue
                        }
                        val part = ssePayload(line) ?: continue
                        if (sseBuf.isEmpty()) {
                            if (part == "[DONE]" || (part.startsWith("{") && part.endsWith("}"))) {
                                return part
                            }
                        } else {
                            sseBuf.append('\n')
                        }
                        if (sseBuf.length + part.length > 4 * 1024 * 1024) {
                            throw IOException("SSE 单帧体积超过安全上限")
                        }
                        sseBuf.append(part)
                    }
                }
                while (true) {
                    val data = nextEventPayload() ?: break
                    if (data == "[DONE]") { sawDone = true; break }

                    val chunk = runCatching {
                        json.decodeFromString(StreamResponse.serializer(), data)
                    }.getOrElse {
                        if (data.contains("\"error\"")) streamFailureDetail(data, json)?.let { detail ->
                            val code = finishReason?.takeIf { it.isNotBlank() }?.let { "（finish_reason=$it）" }.orEmpty()
                            throw IOException("服务端流式返回错误: $detail$code")
                        }
                        // 1.24.10：坏 chunk 不能静默跳过，否则模型看到的是「空回复」
                        AppLog.warn("OpenAiClient", "流式 chunk 解析失败已跳过：${it.message}；data=${data.take(200)}")
                        null
                    } ?: continue

                    // 仅当 choices 为空且报文含 "error" 时检查顶层错误帧，避免正文提到 "error" 时每帧二次解析 JSON。
                    if (chunk.choices.isEmpty() && data.contains("\"error\"")) streamFailureDetail(data, json)?.let { detail ->
                        val code = finishReason?.takeIf { it.isNotBlank() }?.let { "（finish_reason=$it）" }.orEmpty()
                        throw IOException("服务端流式返回错误: $detail$code")
                    }

                    chunk.choices.firstOrNull()?.let { choice ->
                        choice.delta.content?.takeIf { it.isNotEmpty() }?.let {
                            if (text.length + it.length > MAX_STREAM_TEXT_CHARS) {
                                throw IOException("流式响应正文体积超过安全上限")
                            }
                            text.append(it)
                            emit(StreamEvent.Content(it))
                        }
                        val reasoningChunk = choice.delta.reasoningContent?.takeIf { it.isNotEmpty() }
                            ?: choice.delta.reasoning?.takeIf { it.isNotEmpty() }
                        if (reasoningChunk != null) {
                            if (reasoning.length + reasoningChunk.length > MAX_STREAM_TEXT_CHARS) {
                                throw IOException("流式响应思考内容体积超过安全上限")
                            }
                            reasoning.append(reasoningChunk)
                            emit(StreamEvent.Reasoning(reasoningChunk))
                        }
                        choice.delta.toolCalls?.takeIf { it.isNotEmpty() }?.let {
                            toolAccumulator.onDelta(choice.delta)
                        }
                        choice.delta.serverToolCalls?.let { serverToolCalls = it }
                        choice.delta.annotations?.let { annotations = it }
                        choice.finishReason?.let { finishReason = it }
                        choice.serverToolEvent?.let {
                            emit(StreamEvent.ProviderToolEvent(it))
                        }
                    }
                    // 用量在最后一块里（choices 为空）
                    chunk.usage?.let { usage = it }
                }

                // 干净断流检测（1.20.0）：中转站/弱网下连接可能被提前 FIN —— okio 不抛异常，
                // 循环自然退出，半截回复会被当成完整回复落库（截断的 tool_calls 还会拼出
                // 残缺 JSON，下一轮报「参数 JSON 非法」）。OpenAI 兼容服务一定会发
                // finish_reason（不发 [DONE] 的也发），两者双缺失即判截断；抛 IOException
                // 走既有重试/换模型/人话报错链路，与 RST 断流同待遇。
                if (isStreamTruncated(sawDone, finishReason)) {
                    throw IOException("流式响应在结束标记前被中断，回复可能不完整（服务端提前断开），已按网络类失败重试")
                }

                val builtToolCalls = toolAccumulator.build()
                emit(
                    StreamEvent.Completed(
                        // 部分推理模型把答案放在 reasoning_content，content 为空时回退。
                        // 但仅在没有工具调用时才回退：只有工具调用、正文为空是正常情形
                        // （模型先说要调用什么），把思考内容当正文写进历史会污染上下文。
                        content = text.toString().ifBlank {
                            if (builtToolCalls.isEmpty()) reasoning.toString() else ""
                        },
                        toolCalls = builtToolCalls,
                        finishReason = finishReason,
                        usage = usage,
                        serverToolCalls = serverToolCalls,
                        annotations = annotations
                    )
                )
            }
        } catch (e: IOException) {
            // 取消时 socket 被主动关闭，阻塞中的 read 会抛 SocketException("Socket closed")。
            // 这不是网络失败：协程已取消，直接结束流，避免把取消上报成「请求失败」
            // 而触发重试 / 换模型 / 用户可见报错。
            if (!currentCoroutineContext().isActive) return@flow
            throw e
        } finally {
            cancelHandle?.dispose()
        }
    }.flowOn(Dispatchers.IO)

    open fun chat(request: ChatRequest): NonStreamResponse {
        val payload = json.encodeToString(ChatRequest.serializer(), request)
        http.newCall(buildRequest(payload.toRequestBody(JSON_MEDIA))).execute().use { response ->
            if (!response.isSuccessful) failRequest("对话请求", response)
            val text = readBodyBounded(response, API_JSON_MAX_BYTES)
            return json.decodeFromString(NonStreamResponse.serializer(), text)
        }
    }

    /**
     * 协程任务专用的非流式请求。与同步 [chat] 保持相同协议和错误处理，
     * 但通过 OkHttp enqueue + Call.cancel 响应协程取消，不能用 withContext(IO) 包 execute() 代替。
     */
    open suspend fun chatCancellable(request: ChatRequest): NonStreamResponse {
        val payload = json.encodeToString(ChatRequest.serializer(), request)
        return http.executeMappedCancellable(buildRequest(payload.toRequestBody(JSON_MEDIA))) { response ->
            if (!response.isSuccessful) failRequest("对话请求", response)
            json.decodeFromString(NonStreamResponse.serializer(), readBodyBounded(response, API_JSON_MAX_BYTES))
        }
    }

    /** 语音转写：把音频文件传给 /audio/transcriptions，返回识别文本。 */
    open fun transcribe(audio: File, model: String): String {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", audio.name, audio.asRequestBody(AUDIO_MEDIA))
            .addFormDataPart("model", model)
            .build()
        val request = authorizedRequest(urlFor("/audio/transcriptions"))
            .post(body)
            .build()

        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) failRequest("语音转写", response)
            val text = readBodyBounded(response, API_JSON_MAX_BYTES)
            return json.decodeFromString(TranscriptionResponse.serializer(), text).text
        }
    }

    /**
     * 向量嵌入（POST /embeddings）：把若干段文本编码成向量，供记忆的语义检索通道使用。
     *
     * 与 [transcribe] 同构：复用同一套 Base URL / API Key / 附加头，失败统一抛 IOException。
     * 请求体 `{"model":"...","input":["文本1","文本2"]}`，响应取 `data[i].embedding`。
     *
     * 路径上的 `/v1` 做了兼容：Base URL 已以 `/v1` 结尾时不再重复拼，否则补上——
     * 与 [transcribe] 约定一致（Base URL 自带版本前缀），但不同供应商给的 Base URL
     * 有的带 `/v1` 有的不带，两种都得能走通。
     */
    open fun embed(texts: List<String>, model: String): List<FloatArray> {
        if (texts.isEmpty()) return emptyList()
        val payload = buildJsonObject {
            put("model", model)
            put("input", JsonArray(texts.map { JsonPrimitive(it) }))
        }
        val request = authorizedRequest(urlFor(embeddingPath()))
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) failRequest("向量嵌入", response)
            val text = readBodyBounded(response, API_JSON_MAX_BYTES)
            val parsed = json.decodeFromString(EmbeddingResponse.serializer(), text)
            return parsed.data.sortedBy { item -> item.index }.map { item -> item.embedding.toFloatArray() }
        }
    }

    /** 拉取模型列表（GET /models）；保留服务端提供的可选能力字段。 */
    open fun listModelInfo(): List<ModelInfo> {
        val request = authorizedRequest(urlFor("/models")).get().build()
        val call = http.newCall(request)
        // 模型元数据仅用于优化预算；不应让不支持 /models 或网络缓慢的端点卡住正常聊天。
        call.timeout().timeout(4, TimeUnit.SECONDS)
        call.execute().use { response ->
            if (!response.isSuccessful) failRequest("拉取模型列表", response)
            val text = readBodyBounded(response, API_JSON_MAX_BYTES)
            return parseModelInfoList(json, text)
        }
    }

    open fun listModels(): List<String> =
        listModelInfo().mapNotNull { it.id }.filter { it.isNotBlank() }.distinct().sorted()

    /** 图像生成（兼容旧签名，仅返回字节）。 */
    open fun generateImage(prompt: String, model: String, size: String, path: String = "/images/generations"): ByteArray =
        generateImageDetailed(prompt, model, size, path).bytes

    /**
     * 图像生成（完整版）：支持 OpenAI 兼容、Agnes Image（extra_body + 400 回退）与阿里云 DashScope 原生
     * （含同步 multimodal-generation 与异步 image-synthesis 轮询），同时保留上游远程链接 sourceUrl。
     */
    open fun generateImageDetailed(
        prompt: String,
        model: String,
        size: String = "",
        path: String = "/images/generations",
        options: ImageGenerationOptions = ImageGenerationOptions()
    ): GeneratedImageResult {
        val resolvedPath = path.trim().ifBlank { "/images/generations" }
        val protocol = detectImageProtocol(resolvedPath, model)
        val isDashScopeAsync = protocol == ImageProtocol.DASHSCOPE_NATIVE &&
            !resolvedPath.lowercase(java.util.Locale.ROOT).contains("multimodal-generation")
        val submitHeaders = if (isDashScopeAsync) {
            mapOf(DASHSCOPE_ASYNC_HEADER to "enable")
        } else {
            emptyMap()
        }

        fun buildRequest(useAgnesTopLevelImage: Boolean): Request {
            val payload = buildImageSubmitPayload(
                protocol = protocol,
                prompt = prompt,
                model = model,
                size = size,
                options = options,
                path = resolvedPath,
                useAgnesTopLevelImage = useAgnesTopLevelImage
            )
            return authorizedRequest(
                url = imageUrlFor(resolvedPath),
                extraRequestHeaders = submitHeaders,
                includeAsyncHeader = isDashScopeAsync
            )
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
        }

        val initialObj: JsonObject = http.newCall(buildRequest(useAgnesTopLevelImage = false)).execute().use { response ->
            if (!response.isSuccessful) {
                val shouldRetryAgnesTopLevel = protocol == ImageProtocol.AGNES_IMAGE &&
                    options.imageUrls.isNotEmpty() &&
                    response.code == 400
                if (!shouldRetryAgnesTopLevel) {
                    failRequest("图像生成", response)
                }
                AppLog.info("image", "Agnes 生图 extra_body.image 返回 HTTP 400，改用顶层 image 字段重试一次")
                null
            } else {
                val text = readBodyBounded(response, IMAGE_JSON_MAX_BYTES)
                runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                    ?: throw IOException("图像生成响应格式无效")
            }
        } ?: http.newCall(buildRequest(useAgnesTopLevelImage = true)).execute().use { retryRes ->
            if (!retryRes.isSuccessful) failRequest("图像生成", retryRes)
            val text = readBodyBounded(retryRes, IMAGE_JSON_MAX_BYTES)
            runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                ?: throw IOException("图像生成响应格式无效")
        }

        val initialStatus = extractVideoTaskStatus(initialObj)
        if (initialStatus in VIDEO_FAILURE_STATUSES) {
            throw IOException("生图任务失败：${extractVideoFailureMessage(initialObj, initialStatus)}")
        }
        val extracted = extractImagePayloadFields(initialObj)
        materializeImagePayload(extracted)?.let { return it }

        val taskId = extracted.taskId
        if (taskId != null && protocol == ImageProtocol.DASHSCOPE_NATIVE) {
            return pollDashScopeImageTask(taskId, resolvedPath)
        }
        val upstreamErr = extractVideoFailureMessage(initialObj, "").takeIf { it.isNotBlank() }
        throw IOException(upstreamErr?.let { "图像生成失败：$it" } ?: "响应中没有图片数据")
    }

    private fun materializeImagePayload(item: ExtractedImagePayload): GeneratedImageResult? {
        item.b64Json?.takeIf { it.isNotBlank() }?.substringAfter("base64,")?.let {
            val decoded = runCatching { Base64.getMimeDecoder().decode(it) }.getOrNull()
            if (decoded != null && decoded.isNotEmpty()) {
                return GeneratedImageResult(bytes = decoded, sourceUrl = item.url?.takeIf { u -> u.isNotBlank() && !u.startsWith("data:", ignoreCase = true) })
            }
        }
        val url = item.url?.takeIf { it.isNotBlank() } ?: return null
        if (url.startsWith("data:image/", ignoreCase = true) && url.contains("base64,", ignoreCase = true)) {
            val decoded = runCatching { Base64.getMimeDecoder().decode(url.substringAfter("base64,")) }.getOrNull()
            if (decoded != null && decoded.isNotEmpty()) {
                return GeneratedImageResult(bytes = decoded, sourceUrl = null)
            }
            throw IOException("响应中的 data:image Base64 数据无效")
        }
        val resolvedUrl = resolveMediaDownloadUrl(url, safeBaseUrl)
        mediaDownloadClient(resolvedUrl).newCall(Request.Builder().url(resolvedUrl).get().build()).execute().use { download ->
            if (!download.isSuccessful) failRequest("下载生成图片", download, allowKeyRotation = false)
            val contentType = download.header("Content-Type").orEmpty().lowercase(java.util.Locale.ROOT)
            if (contentType.startsWith("application/json") || contentType.startsWith("text/html")) {
                throw IOException("图片下载链接返回了非图片内容（$contentType）")
            }
            val bytes = readBytesBounded(download, IMAGE_MEDIA_MAX_BYTES)
            if (bytes.isEmpty()) throw IOException("下载生成图片失败")
            return GeneratedImageResult(bytes = bytes, sourceUrl = resolvedUrl)
        }
    }

    private fun pollDashScopeImageTask(taskId: String, resolvedPath: String, maxWaitMs: Long = 180_000L): GeneratedImageResult {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs.coerceAtLeast(1L))
        var consecutivePollErrors = 0
        var firstPoll = true
        while (firstPoll || System.nanoTime() - deadlineNs < 0L) {
            if (Thread.currentThread().isInterrupted) throw IOException("图像生成已取消")
            if (!firstPoll) {
                try {
                    Thread.sleep(videoPollIntervalMs.coerceAtLeast(1L))
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("图像生成已取消", e)
                }
            }
            firstPoll = false
            val pollPath = resolveVideoPollPath(resolvedPath, DASHSCOPE_DEFAULT_RESULT_PATH, taskId)
            val pollReq = authorizedRequest(imageUrlFor(pollPath), includeAsyncHeader = false).get().build()
            val (rawText, pollObj) = try {
                http.newCall(pollReq).execute().use { response ->
                    if (!response.isSuccessful) failRequest("查询生图任务", response, allowKeyRotation = false)
                    val text = readBodyBounded(response, IMAGE_JSON_MAX_BYTES)
                    val parsed = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                        ?: throw IOException("生图任务轮询响应格式无效")
                    text to parsed
                }
            } catch (e: ApiHttpException) {
                if (e.statusCode in 500..599 && ++consecutivePollErrors <= VIDEO_POLL_MAX_TRANSIENT_ERRORS) continue
                throw e
            } catch (e: IOException) {
                if (!Thread.currentThread().isInterrupted && ++consecutivePollErrors <= VIDEO_POLL_MAX_TRANSIENT_ERRORS) continue
                throw e
            }
            consecutivePollErrors = 0

            val status = extractVideoTaskStatus(pollObj)
            if (status !in VIDEO_PENDING_STATUSES && status !in VIDEO_FAILURE_STATUSES) {
                materializeImagePayload(extractImagePayloadFields(pollObj))?.let { return it }
            }
            if (status in VIDEO_FAILURE_STATUSES) {
                val errMsg = extractVideoFailureMessage(pollObj, status)
                throw IOException("生图任务失败：$errMsg")
            }
            if (status in VIDEO_SUCCESS_STATUSES) {
                throw IOException("生图任务已完成，但响应中未找到图片地址（${summarizeVideoResponse(rawText)}）")
            }
        }
        throw IOException("生图任务轮询超时（taskId=$taskId）")
    }

    /** 异步视频任务轮询间隔（毫秒）；单测可调小避免空等。 */
    internal var videoPollIntervalMs: Long = 3_000L

    /**
     * 视频生成（POST /videos/generations 或 DashScope /video-synthesis）。
     * 同时兼容同步直返与异步任务轮询（含 OpenAI/智谱 顶层字段与 DashScope `output.*` 嵌套字段）。
     */
    open fun generateVideo(
        prompt: String,
        model: String,
        size: String = "",
        durationSeconds: Int? = null,
        path: String = "/videos/generations",
        resultPath: String = "",
        imageUrl: String = "",
        resolution: String = "",
        ratio: String = "",
        lastImageUrl: String = "",
        negativePrompt: String = "",
        referenceImages: List<String> = emptyList(),
        audio: Boolean? = null,
        promptExtend: Boolean? = null,
        seed: Long? = null,
        watermark: Boolean? = null
    ): ByteArray {
        return when (
            val submitted = submitVideoTask(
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
        ) {
            is VideoSubmitResult.Immediate -> submitted.bytes
            is VideoSubmitResult.Pending -> {
                when (val polled = pollVideoTask(submitted.taskId, path, resultPath, VIDEO_DEFAULT_POLL_TIMEOUT_MS, model)) {
                    is VideoPollResult.Completed -> polled.bytes
                    is VideoPollResult.StillRunning ->
                        throw IOException("视频生成超时（超过 5 分钟，taskId=${polled.taskId}，最后状态=${polled.lastStatus.ifBlank { "pending" }}）")
                }
            }
        }
    }

    /** 提交视频生成任务：同步直返视频字节，或返回异步 taskId（支持 OpenAI/智谱、Agnes 与 DashScope 原生协议）。 */
    open fun submitVideoTask(
        prompt: String,
        model: String,
        size: String = "",
        durationSeconds: Int? = null,
        path: String = "/videos/generations",
        imageUrl: String = "",
        resolution: String = "",
        ratio: String = "",
        lastImageUrl: String = "",
        negativePrompt: String = "",
        referenceImages: List<String> = emptyList(),
        audio: Boolean? = null,
        promptExtend: Boolean? = null,
        seed: Long? = null,
        watermark: Boolean? = null
    ): VideoSubmitResult {
        val resolvedPath = path.trim().trimEnd('/').ifBlank { "/videos/generations" }
        val protocol = detectVideoProtocol(resolvedPath, model)
        val payload = buildVideoSubmitPayload(
            protocol = protocol,
            prompt = prompt,
            model = model,
            size = size,
            durationSeconds = durationSeconds,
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
        val submitHeaders = if (protocol == VideoProtocol.DASHSCOPE_NATIVE) {
            mapOf(DASHSCOPE_ASYNC_HEADER to "enable")
        } else {
            emptyMap()
        }
        val request = authorizedRequest(
            url = videoUrlFor(resolvedPath),
            extraRequestHeaders = submitHeaders,
            includeAsyncHeader = true
        )
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val (rawText, initialObj) = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) failRequest("视频生成", response)
            val text = readBodyBounded(response, VIDEO_JSON_MAX_BYTES)
            val parsed = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                ?: throw IOException("视频生成响应格式无效（${summarizeVideoResponse(text)}）")
            text to parsed
        }

        extractVideoBytesOrUrl(initialObj)?.let { return VideoSubmitResult.Immediate(it) }

        val taskId = extractVideoTaskId(initialObj)
        if (taskId != null) return VideoSubmitResult.Pending(taskId)

        val snippet = summarizeVideoResponse(rawText)
        AppLog.info("video", "视频提交响应未解析到视频数据或任务 ID（path=$resolvedPath）：$snippet")
        throw IOException("响应中没有视频数据或任务 ID（原始响应片段：$snippet）")
    }

    /** 轮询已提交的异步视频任务（绝不携带 X-DashScope-Async 请求头）；超时仍在进行时返回 [VideoPollResult.StillRunning] 供续查。 */
    open fun pollVideoTask(
        taskId: String,
        path: String = "/videos/generations",
        resultPath: String = "",
        maxWaitMs: Long = VIDEO_DEFAULT_POLL_TIMEOUT_MS,
        model: String = ""
    ): VideoPollResult {
        val resolvedPath = path.trim().trimEnd('/').ifBlank { "/videos/generations" }
        val effectiveResultPath = resultPath.trim().ifBlank {
            when (detectVideoProtocol(resolvedPath, model)) {
                VideoProtocol.DASHSCOPE_NATIVE -> DASHSCOPE_DEFAULT_RESULT_PATH
                VideoProtocol.AGNES_VIDEO -> AGNES_DEFAULT_RESULT_PATH
                VideoProtocol.OPENAI_COMPAT -> ""
            }
        }
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs.coerceAtLeast(1L))
        var consecutivePollErrors = 0
        var lastStatus = ""
        var firstPoll = true
        while (firstPoll || System.nanoTime() - deadlineNs < 0L) {
            if (Thread.currentThread().isInterrupted) {
                throw IOException("视频生成已取消")
            }
            if (!firstPoll) {
                try {
                    Thread.sleep(videoPollIntervalMs.coerceAtLeast(1L))
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("视频生成已取消", e)
                }
            }
            firstPoll = false
            val pollPath = resolveVideoPollPath(resolvedPath, effectiveResultPath, taskId, model)
            val pollReq = authorizedRequest(videoUrlFor(pollPath), includeAsyncHeader = false).get().build()
            val (rawText, pollObj) = try {
                http.newCall(pollReq).execute().use { response ->
                    if (!response.isSuccessful) {
                        if (response.code == 404) {
                            val body = failBody(response)
                            AppLog.error("http", "查询视频任务 失败 HTTP 404 (pollPath=$pollPath): ${body.take(300)}")
                            throw ApiHttpException(
                                statusCode = 404,
                                retryAfterMs = null,
                                allowKeyRotation = false,
                                message = "HTTP 404 (轮询路径 $pollPath 未找到，请检查 video_result_path 模板): $body"
                            )
                        }
                        failRequest("查询视频任务", response, allowKeyRotation = false)
                    }
                    val text = readBodyBounded(response, VIDEO_JSON_MAX_BYTES)
                    val parsed = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                        ?: throw IOException("视频任务轮询响应格式无效（${summarizeVideoResponse(text)}）")
                    text to parsed
                }
            } catch (e: ApiHttpException) {
                // 仅对 5xx 瞬时故障做有限重试；4xx（401/403/404 等）立刻失败。
                if (e.statusCode in 500..599 && ++consecutivePollErrors <= VIDEO_POLL_MAX_TRANSIENT_ERRORS) {
                    continue
                }
                throw e
            } catch (e: IOException) {
                if (!Thread.currentThread().isInterrupted &&
                    ++consecutivePollErrors <= VIDEO_POLL_MAX_TRANSIENT_ERRORS
                ) {
                    continue
                }
                throw e
            }
            consecutivePollErrors = 0

            extractVideoBytesOrUrl(pollObj)?.let { return VideoPollResult.Completed(it) }
            val status = extractVideoTaskStatus(pollObj)
            if (status.isNotBlank()) lastStatus = status
            if (status in VIDEO_FAILURE_STATUSES) {
                val errMsg = extractVideoFailureMessage(pollObj, status)
                AppLog.info("video", "视频任务失败 taskId=$taskId status=$status: ${summarizeVideoResponse(rawText)}")
                throw IOException("视频生成任务失败：$errMsg")
            }
            if (status in VIDEO_SUCCESS_STATUSES) {
                val snippet = summarizeVideoResponse(rawText)
                AppLog.info("video", "视频任务已完成但未找到地址 taskId=$taskId: $snippet")
                throw IOException("视频生成任务已完成，但响应中未找到视频地址（原始响应片段：$snippet）")
            }
        }
        return VideoPollResult.StillRunning(taskId = taskId, lastStatus = lastStatus)
    }

    private fun extractVideoBytesOrUrl(root: JsonObject): ByteArray? {
        val status = extractVideoTaskStatus(root)
        val outputObj = root["output"] as? JsonObject
        val outputResultObj = (outputObj?.get("results") as? JsonArray)?.firstOrNull() as? JsonObject
        val videoResultObj = when (val vr = root["video_result"]) {
            is JsonArray -> vr.firstOrNull() as? JsonObject
            is JsonObject -> vr
            else -> null
        }
        val metadataObj = (root["metadata"] as? JsonObject)?.takeIf {
            status !in VIDEO_PENDING_STATUSES && status !in VIDEO_FAILURE_STATUSES &&
                (it["video_url"] is JsonPrimitive || it["url"] is JsonPrimitive || it["b64_json"] is JsonPrimitive)
        }
        val resultObj = (root["result"] as? JsonObject)?.takeIf {
            status !in VIDEO_PENDING_STATUSES && status !in VIDEO_FAILURE_STATUSES &&
                (it["video_url"] is JsonPrimitive || it["url"] is JsonPrimitive || it["b64_json"] is JsonPrimitive)
        }
        val nested = videoResultObj
            ?: (root["data"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: outputResultObj
            ?: outputObj?.takeIf {
                it["video_url"] is JsonPrimitive || it["url"] is JsonPrimitive || it["b64_json"] is JsonPrimitive
            }
            ?: metadataObj
            ?: resultObj
        // 任务尚在进行中或已失败时，禁止从顶层 root["url"] 兜底下载，避免把任务查询链接当 MP4。
        val first = nested ?: if (status in VIDEO_PENDING_STATUSES || status in VIDEO_FAILURE_STATUSES) {
            return null
        } else {
            root
        }
        val b64 = (first["b64_json"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        if (b64 != null) {
            val decoded = runCatching { Base64.getMimeDecoder().decode(b64) }.getOrNull()
            if (decoded != null && decoded.isNotEmpty()) return decoded
        }
        val rawUrl = (first["video_url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (first["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return null
        val url = resolveMediaDownloadUrl(rawUrl, safeBaseUrl)
        mediaDownloadClient(url).newCall(Request.Builder().url(url).get().build()).execute().use { download ->
            if (!download.isSuccessful) failRequest("下载生成视频", download, allowKeyRotation = false)
            val contentType = download.header("Content-Type").orEmpty().lowercase(java.util.Locale.ROOT)
            if (contentType.startsWith("application/json") || contentType.startsWith("text/html")) {
                throw IOException("视频下载链接返回了非视频内容（$contentType）")
            }
            val bytes = readBytesBounded(download, VIDEO_MEDIA_MAX_BYTES)
            if (bytes.isEmpty()) throw IOException("下载生成视频失败：响应体为空")
            return bytes
        }
    }

    /**
     * 媒体下载客户端：
     * - 与当前配置的 [safeBaseUrl] 同源（同 scheme/host/port）时沿用 [http]，兼容用户自建本地服务与本地测试；
     * - 跨源 URL 必须经过 SSRF、明文拦截与 SafeDns，防止恶意中转站诱导访问内网/环回地址。
     */
    private fun mediaDownloadClient(rawUrl: String): OkHttpClient {
        val target = rawUrl.toHttpUrlOrNull() ?: throw IOException("非法的媒体下载链接（${com.mobileagent.util.redact(rawUrl.trim().take(120))}）")
        val base = safeBaseUrl.toHttpUrlOrNull()
        val sameOrigin = base != null &&
            target.scheme.equals(base.scheme, ignoreCase = true) &&
            target.host.equals(base.host, ignoreCase = true) &&
            target.port == base.port
        if (sameOrigin) return sameOriginMediaHttp
        (checkOutboundHost(rawUrl) as? UrlCheck.Blocked)?.let { blocked ->
            throw IOException("拒绝下载不安全的媒体链接：${blocked.reason}")
        }
        return guardedMediaHttp
    }

    /** 同源下载禁用重定向跟随，防止恶意中转站用同源 302 跳转到 169.254.169.254 / 环回内网绕过 SSRF。 */
    private val sameOriginMediaHttp: OkHttpClient by lazy {
        http.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val guardedMediaHttp: OkHttpClient by lazy {
        http.newBuilder()
            .addNetworkInterceptor(ssrfGuardInterceptor)
            .addNetworkInterceptor(cleartextGuardInterceptor { emptyList() })
            .dns(SafeDns(allowCgnat = true))
            .build()
    }

    /** 失败统一记日志（响应体已脱敏），再抛给上层。 */
    private fun failRequest(
        what: String,
        response: okhttp3.Response,
        allowKeyRotation: Boolean = true
    ): Nothing {
        val body = failBody(response)
        AppLog.error("http", "$what 失败 HTTP ${response.code}: ${body.take(300)}")
        throw ApiHttpException(
            statusCode = response.code,
            retryAfterMs = parseRetryAfterMillis(response.header("Retry-After")),
            allowKeyRotation = allowKeyRotation,
            message = "HTTP ${response.code}: $body"
        )
    }

    private fun failBody(response: okhttp3.Response): String =
        runCatching { com.mobileagent.util.redact(response.peekBody(400).string()) }.getOrNull().orEmpty()

    /**
     * 所有发往供应商 API 的请求都必须带相同的鉴权与自定义请求头。图片 CDN 下载不走这里。
     * 默认过滤 `X-DashScope-Async` 异步头，避免其泄漏到聊天 POST、模型列表 GET 或视频轮询 GET；
     * 仅视频提交 POST 显式开启 [includeAsyncHeader] 并按需追加 [extraRequestHeaders]。
     */
    private fun authorizedRequest(
        url: HttpUrl,
        extraRequestHeaders: Map<String, String> = emptyMap(),
        includeAsyncHeader: Boolean = false
    ): Request.Builder {
        if (safeApiKey.isNotEmpty()) {
            findInvalidApiKeyChar(safeApiKey)?.let { bad ->
                throw IOException(
                    "API Key 包含非法字符（U+${bad.code.toString(16).uppercase().padStart(4, '0')}）：请检查是否混入了中文、全角标点或说明文字，在 设置 → 模型 里重新粘贴纯密钥后重试。"
                )
            }
        }
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $safeApiKey")
        extraHeaders.forEach { (key, value) ->
            if (!includeAsyncHeader && key.equals(DASHSCOPE_ASYNC_HEADER, ignoreCase = true)) {
                return@forEach
            }
            builder.header(key, value)
        }
        extraRequestHeaders.forEach { (key, value) -> builder.header(key, value) }
        return builder
    }

    private fun buildRequest(body: okhttp3.RequestBody): Request {
        val path = apiPath.trim().ifBlank { "/chat/completions" }
        return authorizedRequest(urlFor(path))
            .header("Content-Type", "application/json")
            .post(body)
            .build()
    }

    /**
     * 拼出完整请求 URL，并在解析失败时抛可操作的报错。
     * 之前直接把字符串交给 OkHttp，`Invalid URL host: "api-inference.modelscope. cn"`
     * 这类底层文案会原样弹给用户，看不出该改什么。宿主已由 [sanitizeBaseUrl] 清洗，
     * 走到这里仍失败说明缺 scheme 或路径非法，报错直接指向「设置 → 模型」。
     */
    private fun urlFor(path: String): HttpUrl {
        val raw = safeBaseUrl + "/" + path.trim().trimStart('/')
        return raw.toHttpUrlOrNull() ?: throw IOException(
            "Base URL 格式无效：请检查是否以 http:// 或 https:// 开头、主机名中是否有空格。请在 设置 → 模型 里修正后重试。"
        )
    }

    private fun videoUrlFor(path: String): HttpUrl {
        val raw = resolveVideoUrl(safeBaseUrl, path)
        val target = raw.toHttpUrlOrNull() ?: throw IOException(
            "生视频接口地址格式无效（$raw）：请检查 Base URL 与生视频 API 路径配置。"
        )
        val base = safeBaseUrl.toHttpUrlOrNull()
        if (base != null) {
            if (!target.host.equals(base.host, ignoreCase = true)) {
                throw IOException(
                    "生视频路径不允许跨主机指向 ${target.host}（避免鉴权头外泄）；如需独立视频域名，请配置 video_base_url。"
                )
            }
            if (base.scheme.equals("https", ignoreCase = true) && !target.scheme.equals("https", ignoreCase = true)) {
                throw IOException("生视频路径不允许从 HTTPS 降级为明文 HTTP（避免鉴权头外泄）。")
            }
            if (target.port != base.port) {
                throw IOException(
                    "生视频路径不允许跨端口指向 ${target.host}:${target.port}（避免鉴权头外泄）；如需独立视频端点，请配置 video_base_url。"
                )
            }
        }
        return target
    }

    private fun imageUrlFor(path: String): HttpUrl {
        val raw = resolveVideoUrl(safeBaseUrl, path)
        val target = raw.toHttpUrlOrNull() ?: throw IOException(
            "生图接口地址格式无效（$raw）：请检查 Base URL 与生图 API 路径配置。"
        )
        val base = safeBaseUrl.toHttpUrlOrNull()
        if (base != null) {
            if (!target.host.equals(base.host, ignoreCase = true)) {
                throw IOException(
                    "生图路径不允许跨主机指向 ${target.host}（避免鉴权头外泄）；如需独立生图域名，请配置 image_base_url。"
                )
            }
            if (base.scheme.equals("https", ignoreCase = true) && !target.scheme.equals("https", ignoreCase = true)) {
                throw IOException("生图路径不允许从 HTTPS 降级为明文 HTTP（避免鉴权头外泄）。")
            }
            if (target.port != base.port) {
                throw IOException(
                    "生图路径不允许跨端口指向 ${target.host}:${target.port}（避免鉴权头外泄）；如需独立生图端点，请配置 image_base_url。"
                )
            }
        }
        return target
    }

    /**
     * 嵌入接口的路径。
     *
     * Base URL 惯例上自带 `/v1`（[transcribe] 的 `/audio/transcriptions` 就挂在它后面），
     * 这种情况下直接用 `/embeddings`；用户若把 Base URL 写成不含版本前缀的裸域名，
     * 则补 `/v1`，避免服务端按 `/embeddings` 404。
     */
    private fun embeddingPath(): String =
        if (safeBaseUrl.endsWith("/v1")) "/embeddings" else "/v1/embeddings"

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val AUDIO_MEDIA = "audio/mp4".toMediaType()

        /**
         * 进程级共享的默认 client。连接池/线程池复用是全局收益：每轮对话都新建 client
         * 会让 TLS 握手和连接池白做一遍（慢网络上尤其明显）。
         * OkHttpClient 自身线程安全，share 无副作用；调用方需要不同超时/拦截器时仍可自建。
         */
        val shared: OkHttpClient by lazy { defaultClient() }

        /**
         * 流式专用 client（进程级共享）。与 [shared] 的差别只在超时：
         * - readTimeout 给到 600s：推理模型出首 token 前可以长时间安静思考，
         *   非流式的 300s 在极端长思考上仍可能被杀。
         * - callTimeout 放宽到 1800s（30 分钟）：单轮流式对话的墙钟硬上限，
         *   兼顾「服务端持续吐心跳导致 readTimeout 被架空成永挂」与长任务（B2①）。
         * 非流式仍用 [shared] 的 600s 上限，避免一个卡死的普通请求占住十分钟。
         */
        val streaming: OkHttpClient by lazy {
            HttpClients.newBuilder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(600, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .callTimeout(1800, TimeUnit.SECONDS)
                .build()
        }

        /**
         * 超时的语义分工：
         * - readTimeout 管「两个数据块之间的间隔」。流式推理模型在出第一个 token 前可以安静
         *   思考很久，间隔上限给到 300s，120s 会在长思考上被误杀（B4）。
         * - callTimeout 管「整个请求的总时长」，防止服务端持续吐心跳把 readTimeout 架空成永挂。
         *   600s 对单轮对话（每轮一次请求）足够宽松，同时仍是硬上限（B2①）。
         */
        fun defaultClient(): OkHttpClient = HttpClients.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(600, TimeUnit.SECONDS)
            .build()
    }
}

private const val MAX_STREAM_TEXT_CHARS = 8 * 1024 * 1024
