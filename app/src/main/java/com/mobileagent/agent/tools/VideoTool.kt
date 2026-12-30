package com.mobileagent.agent.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.currentForRun
import com.mobileagent.agent.currentRunSessionId
import com.mobileagent.agent.stringArg
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.ToolResult
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.AGNES_DEFAULT_RESULT_PATH
import com.mobileagent.net.DASHSCOPE_DEFAULT_RESULT_PATH
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.VideoPollResult
import com.mobileagent.net.VideoProtocol
import com.mobileagent.net.VideoSubmitResult
import com.mobileagent.net.detectVideoProtocol
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.Locale

/**
 * 文生视频 / 图生视频：调用供应商的 /videos/generations 或 DashScope /video-synthesis
 * （支持同步直返、异步提交与 `task_id` 续查），结果存到工作区 videos/ 目录并作为视频附件挂到当前会话。
 *
 * 与 [ImageTool] 共享同一套双基准并发隔离机制（模型名取 run 生效设置，供应商槽取启动全局快照，
 * 本轮内经 `settings` 工具改配置后会自动热同步）。
 */
class VideoTool(
    private val settingsProvider: suspend () -> AppSettings,
    private val workspaceProvider: WorkspaceProvider,
    private val clientFactory: (AppSettings) -> OpenAiClient,
    private val globalSettingsProvider: suspend () -> AppSettings = settingsProvider,
    private val attachmentsDir: File? = null,
    private val imageCompressor: (ByteArray, String) -> Pair<ByteArray, String> = ::compressVideoReferenceImageIfNeeded
) : AgentTool {

    override val name = "generate_video"
    override val description =
        "根据文字描述（可选首帧图、尾帧图、多参考图、负面提示词、原生音频、随机种子等）生成视频，保存到工作区 videos/ 目录并直接附到会话中播放；" +
            "需先在 设置 → 默认模型 → 视频模型 里指定模型（支持 OpenAI/智谱 与阿里云 DashScope 原生协议）。" +
            "若供应商拒绝 size/duration 可留空；支持 wait=false 异步提交返回 task_id，或传 task_id 续查已提交任务。"

    override val requiredArgs = emptyList<String>()

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("prompt") {
            put("type", "string")
            put("description", "视频画面的文字描述（提交新任务时必填；续查 task_id 时可省略）")
        }
        putJsonObject("size") {
            put("type", "string")
            put("description", "分辨率或比例，如 720x1280、1280x720、720P；Wan3.0/Wan2.7 会自动拆分为 resolution 档位与 ratio 画幅；若供应商拒绝可留空用默认")
        }
        putJsonObject("resolution") {
            put("type", "string")
            put("description", "可选清晰度档位（DashScope Wan3.0/Wan2.7/I2V 适用）：480P、720P、1080P")
        }
        putJsonObject("ratio") {
            put("type", "string")
            put("description", "可选画幅比例（DashScope Wan3.0/Wan2.7 适用）：9:16、16:9、3:4、4:3、1:1、21:9、adaptive")
        }
        putJsonObject("duration") {
            put("type", "integer")
            put("description", "视频时长（秒），可选；若供应商拒绝可留空用默认")
        }
        putJsonObject("image_url") {
            put("type", "string")
            put("description", "可选首帧参考图（图生视频/首尾帧）：支持 http(s) 图片链接或工作区相对路径（png/jpeg/jpg/webp，不超过 5MB，超 1MB 将自动压缩）")
        }
        putJsonObject("last_image_url") {
            put("type", "string")
            put("description", "可选尾帧参考图（首尾帧视频生成，支持 Agnes/DashScope Wan3.0/Wan2.7/KF2V 等）：支持 http(s) 图片链接或工作区相对路径（png/jpeg/jpg/webp，不超过 5MB，超 1MB 将自动压缩）")
        }
        putJsonObject("negative_prompt") {
            put("type", "string")
            put("description", "可选负面提示词（不希望出现的画面元素，如模糊、变形、水印；DashScope 与通用协议支持，不支持的供应商会自动忽略或降级）")
        }
        putJsonObject("reference_images") {
            put("type", "array")
            put("description", "可选多参考图列表（最多 5 张，用于角色/主体/画风一致性参考视频，如 Agnes reference 模式或 DashScope R2V）：支持 http(s) 链接或工作区相对路径")
            putJsonObject("items") {
                put("type", "string")
            }
        }
        putJsonObject("audio") {
            put("type", "boolean")
            put("description", "可选是否生成原生伴音/音效（DashScope Wan3.0/2.6 等音画同步模型支持）")
        }
        putJsonObject("prompt_extend") {
            put("type", "boolean")
            put("description", "可选是否开启供应商自动扩写提示词（DashScope 默认 true，需严格按分镜描述生成时设为 false）")
        }
        putJsonObject("seed") {
            put("type", "integer")
            put("description", "可选随机种子（用于复现或微调镜头运动）")
        }
        putJsonObject("watermark") {
            put("type", "boolean")
            put("description", "可选是否添加供应商水印（设为 false 可尝试去水印）")
        }
        putJsonObject("task_id") {
            put("type", "string")
            put("description", "可选：已有异步视频任务的 task_id；传入时跳过提交，直接续查该任务并下载保存")
        }
        putJsonObject("wait") {
            put("type", "boolean")
            put("description", "可选（默认 true）：设为 false 时提交后立即返回 task_id，不阻塞等待出片，后续可传 task_id 续查")
        }
        putJsonObject("name") {
            put("type", "string")
            put("description", "可选输出文件名（不含目录，如 opening_shot.mp4）；留空按提示词摘要与时间戳自动命名")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val resumeTaskId = args.stringArg("task_id").trim()
        val prompt = args.stringArg("prompt").trim()
        if (resumeTaskId.isEmpty() && prompt.isBlank()) {
            return@withContext ToolResult.error("generate_video 需要 prompt（或传 task_id 续查已有任务）")
        }
        val size = args.stringArg("size").trim()
        val resolution = args.stringArg("resolution").trim()
        val ratio = args.stringArg("ratio").trim()
        val duration = (args["duration"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
        val rawImageUrl = args.stringArg("image_url").trim()
        val rawLastImageUrl = args.stringArg("last_image_url").trim()
        val negativePrompt = args.stringArg("negative_prompt").trim()
        val rawReferenceImages = when (val arr = args["reference_images"]) {
            is JsonArray -> arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
            is JsonPrimitive -> listOfNotNull(arr.contentOrNull?.trim()?.takeIf { it.isNotEmpty() })
            else -> emptyList()
        }.distinct().take(5)
        val audio = (args["audio"] as? JsonPrimitive)?.booleanOrNull
        val promptExtend = (args["prompt_extend"] as? JsonPrimitive)?.booleanOrNull
        val seed = (args["seed"] as? JsonPrimitive)?.longOrNull
        val watermark = (args["watermark"] as? JsonPrimitive)?.booleanOrNull
        val wait = (args["wait"] as? JsonPrimitive)?.booleanOrNull ?: true
        val customName = args.stringArg("name").trim()

        val workspace = workspaceProvider.currentForRun()
        val resolvedImageUrl = if (resumeTaskId.isNotEmpty()) {
            ""
        } else {
            resolveVideoImageUrl(
                rawImageUrl = rawImageUrl,
                readWorkspaceBytes = { relPath ->
                    workspace.localPath(relPath)?.let { lp ->
                        val f = File(lp)
                        if (f.isFile && f.length() > VIDEO_IMAGE_MAX_BYTES) {
                            val mb = String.format(Locale.ROOT, "%.2f", f.length() / (1024.0 * 1024.0))
                            return@resolveVideoImageUrl Result.failure(
                                IllegalArgumentException("参考图过大（${mb} MB），不能超过 5 MB")
                            )
                        }
                    }
                    workspace.readBytesCapped(relPath, VIDEO_IMAGE_MAX_BYTES.toLong())
                },
                compressImage = imageCompressor
            ).getOrElse { e ->
                return@withContext ToolResult.error("读取视频首帧参考图失败：${e.message}")
            }
        }
        val resolvedLastImageUrl = if (resumeTaskId.isNotEmpty() || rawLastImageUrl.isBlank()) {
            ""
        } else {
            resolveVideoImageUrl(
                rawImageUrl = rawLastImageUrl,
                readWorkspaceBytes = { relPath ->
                    workspace.localPath(relPath)?.let { lp ->
                        val f = File(lp)
                        if (f.isFile && f.length() > VIDEO_IMAGE_MAX_BYTES) {
                            val mb = String.format(Locale.ROOT, "%.2f", f.length() / (1024.0 * 1024.0))
                            return@resolveVideoImageUrl Result.failure(
                                IllegalArgumentException("尾帧参考图过大（${mb} MB），不能超过 5 MB")
                            )
                        }
                    }
                    workspace.readBytesCapped(relPath, VIDEO_IMAGE_MAX_BYTES.toLong())
                },
                compressImage = imageCompressor
            ).getOrElse { e ->
                return@withContext ToolResult.error("读取视频尾帧参考图失败：${e.message}")
            }
        }
        val resolvedReferenceImages = if (resumeTaskId.isNotEmpty() || rawReferenceImages.isEmpty()) {
            emptyList()
        } else {
            val resolvedList = mutableListOf<String>()
            for (rawRef in rawReferenceImages) {
                val resolved = resolveVideoImageUrl(
                    rawImageUrl = rawRef,
                    readWorkspaceBytes = { relPath ->
                        workspace.localPath(relPath)?.let { lp ->
                            val f = File(lp)
                            if (f.isFile && f.length() > VIDEO_IMAGE_MAX_BYTES) {
                                val mb = String.format(Locale.ROOT, "%.2f", f.length() / (1024.0 * 1024.0))
                                return@resolveVideoImageUrl Result.failure(
                                    IllegalArgumentException("参考图过大（${mb} MB），不能超过 5 MB")
                                )
                            }
                        }
                        workspace.readBytesCapped(relPath, VIDEO_IMAGE_MAX_BYTES.toLong())
                    },
                    compressImage = imageCompressor
                ).getOrElse { e ->
                    return@withContext ToolResult.error("读取视频参考图失败（$rawRef）：${e.message}")
                }
                if (resolved.isNotBlank()) resolvedList += resolved
            }
            resolvedList
        }

        val runSettings = settingsProvider()
        val base = globalSettingsProvider()
        val choice = chooseVideoModelSettings(runSettings, base)
        if (choice is RoleModelChoice.Invalid) return@withContext ToolResult.error(choice.message)
        val ok = choice as RoleModelChoice.Ok
        if (needsSwitchLog(ok.ref, base.providerId)) {
            AppLog.info(
                "video",
                "video model explicit provider switch base=${base.providerId} -> target=${ok.ref!!.providerId}, model=${ok.ref.model}"
            )
        }
        val targetCfg = ok.settings.providerConfigs.firstOrNull { it.providerId == ok.settings.providerId }
        val videoSettings = targetCfg?.videoBaseUrl?.takeIf { it.isNotBlank() }?.let { overrideUrl ->
            ok.settings.copy(baseUrl = overrideUrl)
        } ?: ok.settings
        val videoPath = targetCfg?.videoApiPath?.takeIf { it.isNotBlank() } ?: "/videos/generations"
        val videoResultPath = resolveVideoResultPathTemplate(
            configuredPath = targetCfg?.videoResultPath,
            providerId = ok.settings.providerId,
            videoBaseUrl = targetCfg?.videoBaseUrl.orEmpty(),
            videoApiPath = videoPath,
            model = videoSettings.model
        )
        val model = videoSettings.model
        val client = clientFactory(videoSettings)

        val pollOutcome = runCatching {
            runInterruptible {
                if (resumeTaskId.isNotEmpty()) {
                    return@runInterruptible client.pollVideoTask(
                        taskId = resumeTaskId,
                        path = videoPath,
                        resultPath = videoResultPath,
                        model = model
                    )
                }
                val submitted = submitWithParamFallback(
                    client = client,
                    prompt = prompt,
                    model = model,
                    size = size,
                    duration = duration,
                    videoPath = videoPath,
                    resolvedImageUrl = resolvedImageUrl,
                    resolution = resolution,
                    ratio = ratio,
                    resolvedLastImageUrl = resolvedLastImageUrl,
                    negativePrompt = negativePrompt,
                    referenceImages = resolvedReferenceImages,
                    audio = audio,
                    promptExtend = promptExtend,
                    seed = seed,
                    watermark = watermark
                )
                when (submitted) {
                    is VideoSubmitResult.Immediate -> VideoPollResult.Completed(submitted.bytes)
                    is VideoSubmitResult.Pending -> {
                        if (!wait) {
                            VideoPollResult.StillRunning(submitted.taskId, "submitted")
                        } else {
                            client.pollVideoTask(
                                taskId = submitted.taskId,
                                path = videoPath,
                                resultPath = videoResultPath,
                                model = model
                            )
                        }
                    }
                }
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            if (!currentCoroutineContext().isActive) throw CancellationException("视频生成已取消", e)
            return@withContext ToolResult.error(
                "生成视频失败：${e.message}（请检查 设置 → 模型 里的生视频 API 路径 / 结果查询路径，或确认模型名正确）"
            )
        }

        when (pollOutcome) {
            is VideoPollResult.StillRunning -> {
                val statusLabel = pollOutcome.lastStatus.ifBlank { "pending" }
                val hint = if (!wait) {
                    "已提交异步视频任务（task_id=${pollOutcome.taskId}，状态=$statusLabel）。请稍后调用 generate_video(task_id=\"${pollOutcome.taskId}\") 获取成片。"
                } else {
                    "视频任务仍在生成中（task_id=${pollOutcome.taskId}，当前状态=$statusLabel，未丢单）。请稍后调用 generate_video(task_id=\"${pollOutcome.taskId}\") 续查结果，不要重复提交。"
                }
                ToolResult.ok(hint)
            }
            is VideoPollResult.Completed -> {
                val bytes = pollOutcome.bytes
                val name = videoArtifactPath(
                    prompt = prompt,
                    customName = customName
                )
                val saved = workspace.writeBytes(name, bytes)
                if (saved.isFailure) {
                    return@withContext ToolResult.error("保存视频失败：${saved.exceptionOrNull()?.message}")
                }

                val local = resolveChatMediaAttachmentPath(workspace, name, bytes, attachmentsDir)
                ToolResult.ok(
                    text = "已生成视频并保存到 $name（${bytes.size / 1024} KB）",
                    attachments = local?.let {
                        listOf(
                            Attachment(
                                path = it,
                                name = name.substringAfterLast('/'),
                                mime = "video/mp4",
                                kind = Attachment.KIND_VIDEO
                            )
                        )
                    }.orEmpty()
                )
            }
        }
    }
}

/**
 * 两级参数降级重试：
 * 1) 首次失败若传了 `size` 且命中参数拒绝（4xx + size/1214 等），先剥离 `size` 重试；
 * 2) 若仍失败（或首次未传 `size`）且传了 `duration` 且命中参数拒绝（4xx + duration/时长/1214 等），
 *    同时剥离 `size` 与 `duration` 再试一次。
 */
internal fun submitWithParamFallback(
    client: OpenAiClient,
    prompt: String,
    model: String,
    size: String,
    duration: Int?,
    videoPath: String,
    resolvedImageUrl: String,
    resolution: String = "",
    ratio: String = "",
    resolvedLastImageUrl: String = "",
    negativePrompt: String = "",
    referenceImages: List<String> = emptyList(),
    audio: Boolean? = null,
    promptExtend: Boolean? = null,
    seed: Long? = null,
    watermark: Boolean? = null
): VideoSubmitResult {
    val hasVisualSpec = size.isNotBlank() || resolution.isNotBlank() || ratio.isNotBlank()
    val hasExtendedOptional = audio != null || promptExtend != null || seed != null || watermark != null
    fun call(
        s: String = size,
        d: Int? = duration,
        res: String = resolution,
        rat: String = ratio,
        neg: String = negativePrompt,
        aud: Boolean? = audio,
        ext: Boolean? = promptExtend,
        sd: Long? = seed,
        wm: Boolean? = watermark
    ): VideoSubmitResult = client.submitVideoTask(
        prompt = prompt,
        model = model,
        size = s,
        durationSeconds = d,
        path = videoPath,
        imageUrl = resolvedImageUrl,
        resolution = res,
        ratio = rat,
        lastImageUrl = resolvedLastImageUrl,
        negativePrompt = neg,
        referenceImages = referenceImages,
        audio = aud,
        promptExtend = ext,
        seed = sd,
        watermark = wm
    )

    try {
        return call()
    } catch (e: Throwable) {
        if (hasVisualSpec && (isVideoSizeRejectedError(e) || isVideoParamRejectedError(e))) {
            AppLog.info("video", "分辨率/画幅参数(size=$size, resolution=$resolution, ratio=$ratio)被供应商拒绝，去掉后重试一次：${e.message}")
            try {
                return call(s = "", res = "", rat = "")
            } catch (e2: Throwable) {
                if (duration != null && isVideoParamRejectedError(e2)) {
                    AppLog.info("video", "duration=$duration 仍被供应商拒绝，同时去掉分辨率与 duration 重试：${e2.message}")
                    return call(s = "", d = null, res = "", rat = "")
                }
                if ((negativePrompt.isNotBlank() || hasExtendedOptional) && isVideoParamRejectedError(e2)) {
                    AppLog.info("video", "扩展参数仍被供应商拒绝，剥离扩展参数后重试：${e2.message}")
                    return call(s = "", res = "", rat = "", neg = "", aud = null, ext = null, sd = null, wm = null)
                }
                throw e2
            }
        }
        if (duration != null && isVideoParamRejectedError(e)) {
            AppLog.info("video", "duration=$duration 被供应商拒绝，去掉 duration 重试一次：${e.message}")
            return call(d = null)
        }
        if ((negativePrompt.isNotBlank() || hasExtendedOptional) && isVideoParamRejectedError(e)) {
            AppLog.info("video", "扩展参数(negative_prompt/audio/prompt_extend/seed/watermark)被供应商拒绝，去掉后重试一次：${e.message}")
            return call(neg = "", aud = null, ext = null, sd = null, wm = null)
        }
        throw e
    }
}

internal suspend fun videoArtifactPath(
    now: Long = System.currentTimeMillis(),
    prompt: String = "",
    customName: String = ""
): String {
    val cleanedCustom = sanitizeVideoFileName(customName)
    if (cleanedCustom.isNotEmpty()) {
        val withExt = if (cleanedCustom.endsWith(".mp4", ignoreCase = true)) cleanedCustom else "$cleanedCustom.mp4"
        return "videos/$withExt"
    }
    val slug = buildPromptSlug(prompt)
    return if (slug.isNotEmpty()) {
        "videos/$slug-$now.mp4"
    } else {
        "videos/${currentRunSessionId() ?: 0L}-$now.mp4"
    }
}

private fun sanitizeVideoFileName(raw: String): String {
    val base = raw.trim().substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("\\.{2,}"), "_")
        .replace(Regex("[^\\p{L}\\p{N}._-]"), "_")
        .replace(Regex("_+"), "_")
        .trim('_', '.')
    return base.take(48)
}

private fun buildPromptSlug(prompt: String): String {
    val cleaned = prompt.trim()
        .replace(Regex("[\\r\\n\\t]+"), " ")
        .replace(Regex("[^\\p{L}\\p{N}_-]+"), "_")
        .replace(Regex("_+"), "_")
        .trim('_')
    return cleaned.take(24)
}

internal const val VIDEO_MODEL_NOT_CONFIGURED =
    "未配置视频模型：请在 设置 → 默认模型 → 视频模型 里指定"

internal const val VIDEO_IMAGE_MAX_BYTES = 5 * 1024 * 1024
internal const val VIDEO_IMAGE_COMPRESS_THRESHOLD_BYTES = 1024 * 1024
internal const val VIDEO_IMAGE_MAX_EDGE = 1280

internal fun chooseVideoModelSettings(run: AppSettings, base: AppSettings): RoleModelChoice {
    val modelRaw = run.videoModel.ifBlank { base.videoModel }.trim()
    if (modelRaw.isBlank()) return RoleModelChoice.Invalid(VIDEO_MODEL_NOT_CONFIGURED)
    return when (val choice = chooseRoleModelSettings(run, base, modelRaw)) {
        is RoleModelChoice.Invalid -> RoleModelChoice.Invalid("视频模型${choice.message}")
        is RoleModelChoice.Ok -> choice
    }
}

/**
 * 解析供应商的生视频异步结果查询路径模板：
 * 1) 优先取供应商条目里显式配置的值；
 * 2) 留空时若 `videoApiPath` 属于 DashScope 原生路径（含 `video-synthesis` / `image2video`），
 *    自动推断 `/api/v1/tasks/{task_id}`；
 * 3) 否则若未覆写 `videoBaseUrl`，回退到内置预设默认值（例如 zhipu 的 `/async-result/{id}`）。
 */
internal fun resolveVideoResultPathTemplate(
    configuredPath: String?,
    providerId: String,
    videoBaseUrl: String = "",
    videoApiPath: String = "",
    model: String = ""
): String =
    configuredPath?.trim()?.takeIf { it.isNotBlank() }
        ?: when (detectVideoProtocol(videoApiPath, model)) {
            VideoProtocol.DASHSCOPE_NATIVE -> DASHSCOPE_DEFAULT_RESULT_PATH
            VideoProtocol.AGNES_VIDEO -> AGNES_DEFAULT_RESULT_PATH
            VideoProtocol.OPENAI_COMPAT -> if (videoBaseUrl.isNotBlank()) "" else ProviderPreset.byId(providerId).videoResultPath
        }

/**
 * 判定异常是否属于「供应商拒绝当前 size 参数」的 4xx 报错。
 */
internal fun isVideoSizeRejectedError(error: Throwable): Boolean {
    val httpErr = error as? ApiHttpException ?: return false
    if (httpErr.statusCode !in 400..499) return false
    val msg = httpErr.message.orEmpty()
    return msg.contains("size", ignoreCase = true) ||
        msg.contains("resolution", ignoreCase = true) ||
        msg.contains("ratio", ignoreCase = true) ||
        msg.contains("尺寸") ||
        msg.contains("分辨率")
}

/**
 * 判定异常是否属于「供应商拒绝 size / duration 等参数」的 4xx 报错（含智谱 code 1214 等）。
 */
internal fun isVideoParamRejectedError(error: Throwable): Boolean {
    if (isVideoSizeRejectedError(error)) return true
    val httpErr = error as? ApiHttpException ?: return false
    if (httpErr.statusCode !in 400..499) return false
    val msg = httpErr.message.orEmpty()
    return msg.contains("duration", ignoreCase = true) ||
        msg.contains("时长") ||
        msg.contains("秒数") ||
        msg.contains("1214") ||
        msg.contains("InvalidParameter", ignoreCase = true) ||
        msg.contains("negative_prompt", ignoreCase = true) ||
        msg.contains("prompt_extend", ignoreCase = true) ||
        msg.contains("watermark", ignoreCase = true) ||
        msg.contains("audio", ignoreCase = true) ||
        msg.contains("seed", ignoreCase = true) ||
        msg.contains("unknown field", ignoreCase = true) ||
        msg.contains("unrecognized", ignoreCase = true)
}

/**
 * 当本地参考图大于 1MB（或长边 > 1024px）时，用 Android BitmapFactory 下采样并转 JPEG 压缩至 ≤ 1MB，
 * 避免 3MB PNG 经 base64 膨胀至 4MB+ 被上游网关拒收；纯 JVM 单测环境下优雅回退原字节。
 */
internal fun compressVideoReferenceImageIfNeeded(
    bytes: ByteArray,
    mime: String
): Pair<ByteArray, String> {
    if (bytes.size <= VIDEO_IMAGE_COMPRESS_THRESHOLD_BYTES) return bytes to mime
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching bytes to mime

        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / sample > VIDEO_IMAGE_MAX_EDGE * 2) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            ?: return@runCatching bytes to mime
        val scaled = try {
            val curLong = maxOf(decoded.width, decoded.height)
            if (curLong > VIDEO_IMAGE_MAX_EDGE) {
                val ratio = VIDEO_IMAGE_MAX_EDGE.toFloat() / curLong.toFloat()
                val w = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val h = (decoded.height * ratio).toInt().coerceAtLeast(1)
                val next = Bitmap.createScaledBitmap(decoded, w, h, true)
                if (next !== decoded) decoded.recycle()
                next
            } else {
                decoded
            }
        } catch (e: Throwable) {
            decoded.recycle()
            throw e
        }

        try {
            var best: ByteArray? = null
            for (quality in intArrayOf(85, 70, 55)) {
                val out = ByteArrayOutputStream()
                if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    val candidate = out.toByteArray()
                    best = candidate
                    if (candidate.size <= VIDEO_IMAGE_COMPRESS_THRESHOLD_BYTES) break
                }
            }
            val compressed = best?.takeIf { it.isNotEmpty() && it.size < bytes.size } ?: return@runCatching bytes to mime
            AppLog.info(
                "video",
                "视频参考图自动压缩：${bytes.size / 1024} KB ($mime) → ${compressed.size / 1024} KB (image/jpeg, ${scaled.width}x${scaled.height})"
            )
            compressed to "image/jpeg"
        } finally {
            scaled.recycle()
        }
    }.getOrElse { bytes to mime }
}

/**
 * 解析图生视频参考图参数：
 * - 留空：返回空串；
 * - http(s) 链接或 data:image/ URI：原样透传；
 * - 工作区相对路径：读取字节、校验扩展名与 5MB 上限，超 1MB 时经 [compressImage] 压缩后再编成 data URI。
 */
internal fun resolveVideoImageUrl(
    rawImageUrl: String,
    compressImage: (ByteArray, String) -> Pair<ByteArray, String> = ::compressVideoReferenceImageIfNeeded,
    readWorkspaceBytes: (String) -> Result<ByteArray>
): Result<String> {
    val trimmed = rawImageUrl.trim()
    if (trimmed.isEmpty()) return Result.success("")
    if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return Result.success(trimmed)
    }
    if (trimmed.startsWith("data:image/", ignoreCase = true)) {
        val commaIdx = trimmed.indexOf(',')
        if (commaIdx <= 0 || commaIdx >= trimmed.length - 1) {
            return Result.failure(IllegalArgumentException("无效的 data:image URI（缺少数据载荷）"))
        }
        if (trimmed.substring(0, commaIdx).contains(";base64", ignoreCase = true)) {
            val payload = trimmed.substring(commaIdx + 1).filterNot { it.isWhitespace() }
            val padding = when {
                payload.endsWith("==") -> 2
                payload.endsWith("=") -> 1
                else -> 0
            }
            val estimatedBytes = ((payload.length.toLong() * 3L) / 4L - padding).coerceAtLeast(0L)
            if (estimatedBytes > VIDEO_IMAGE_MAX_BYTES) {
                val mb = String.format(Locale.ROOT, "%.2f", estimatedBytes / (1024.0 * 1024.0))
                return Result.failure(IllegalArgumentException("参考图过大（约 ${mb} MB），不能超过 5 MB"))
            }
        } else if (trimmed.length > VIDEO_IMAGE_MAX_BYTES) {
            return Result.failure(IllegalArgumentException("参考图 data URI 过大，不能超过 5 MB"))
        }
        return Result.success(trimmed)
    }
    val fileName = trimmed.substringAfterLast('/').substringAfterLast('\\')
    val ext = if ('.' in fileName) fileName.substringAfterLast('.').lowercase(Locale.ROOT) else ""
    val mime = when (ext) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> {
            val label = if (ext.isEmpty()) "缺少扩展名" else ".$ext"
            return Result.failure(
                IllegalArgumentException("不支持的参考图格式（$label），仅支持 png/jpeg/jpg/webp")
            )
        }
    }
    val bytes = readWorkspaceBytes(trimmed).getOrElse { e ->
        return Result.failure(IllegalArgumentException("无法读取工作区图片 $trimmed：${e.message}"))
    }
    if (bytes.isEmpty()) {
        return Result.failure(IllegalArgumentException("工作区图片 $trimmed 内容为空"))
    }
    if (bytes.size > VIDEO_IMAGE_MAX_BYTES) {
        val mb = String.format(Locale.ROOT, "%.2f", bytes.size / (1024.0 * 1024.0))
        return Result.failure(IllegalArgumentException("参考图过大（${mb} MB），不能超过 5 MB"))
    }
    val (finalBytes, finalMime) = compressImage(bytes, mime)
    val encoded = Base64.getEncoder().encodeToString(finalBytes)
    return Result.success("data:$finalMime;base64,$encoded")
}
