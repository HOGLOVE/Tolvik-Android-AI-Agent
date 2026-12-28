package com.mobileagent.agent.tools

import com.mobileagent.agent.currentForRun

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.currentRunSessionId
import com.mobileagent.agent.stringArg
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.ToolResult
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.OpenAiClient
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.Base64

/**
 * 文生视频 / 图生视频：调用供应商的 /videos/generations（支持同步直返与异步轮询），
 * 结果存到工作区 videos/ 目录。
 *
 * 与 [ImageTool] 共享同一套双基准并发隔离机制（模型名取 run 生效设置，供应商槽取启动全局快照）。
 */
class VideoTool(
    private val settingsProvider: suspend () -> AppSettings,
    private val workspaceProvider: WorkspaceProvider,
    private val clientFactory: (AppSettings) -> OpenAiClient,
    private val globalSettingsProvider: suspend () -> AppSettings = settingsProvider,
    private val attachmentsDir: File? = null
) : AgentTool {

    override val name = "generate_video"
    override val description =
        "根据文字描述（可选参考图）生成视频，保存到工作区 videos/ 目录并返回路径；" +
            "需先在 设置 → 默认模型 → 视频模型 里指定模型，且供应商需支持 /videos/generations。"

    override val requiredArgs = listOf("prompt")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("prompt") {
            put("type", "string")
            put("description", "视频画面的文字描述（越具体越好）")
        }
        putJsonObject("size") {
            put("type", "string")
            put("description", "分辨率或比例，如 1280x720、16:9；留空用供应商默认")
        }
        putJsonObject("duration") {
            put("type", "integer")
            put("description", "视频时长（秒），可选；留空用供应商默认")
        }
        putJsonObject("image_url") {
            put("type", "string")
            put("description", "可选参考图（图生视频）：支持 http(s) 图片链接或工作区相对路径（png/jpeg/jpg/webp，不超过 5MB）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val prompt = args.stringArg("prompt")
        if (prompt.isBlank()) return@withContext ToolResult.error("generate_video 需要 prompt")
        val size = args.stringArg("size").trim()
        val duration = (args["duration"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
        val rawImageUrl = args.stringArg("image_url").trim()

        val workspace = workspaceProvider.currentForRun()
        val resolvedImageUrl = resolveVideoImageUrl(rawImageUrl) { relPath ->
            workspace.localPath(relPath)?.let { lp ->
                val f = java.io.File(lp)
                if (f.isFile && f.length() > VIDEO_IMAGE_MAX_BYTES) {
                    val mb = String.format(java.util.Locale.ROOT, "%.2f", f.length() / (1024.0 * 1024.0))
                    return@resolveVideoImageUrl Result.failure(
                        IllegalArgumentException("参考图过大（${mb} MB），不能超过 5 MB")
                    )
                }
            }
            workspace.readBytesCapped(relPath, VIDEO_IMAGE_MAX_BYTES.toLong())
        }.getOrElse { e ->
            return@withContext ToolResult.error("读取视频参考图失败：${e.message}")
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
            videoBaseUrl = targetCfg?.videoBaseUrl.orEmpty()
        )
        val model = videoSettings.model

        val client = clientFactory(videoSettings)
        val bytes = runCatching {
            runInterruptible {
                try {
                    client.generateVideo(prompt, model, size, duration, videoPath, videoResultPath, resolvedImageUrl)
                } catch (e: Throwable) {
                    if (size.isNotBlank() && isVideoSizeRejectedError(e)) {
                        AppLog.info("video", "size=$size 被供应商拒绝，去掉 size 重试一次：${e.message}")
                        client.generateVideo(prompt, model, "", duration, videoPath, videoResultPath, resolvedImageUrl)
                    } else {
                        throw e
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

        val name = videoArtifactPath()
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

internal suspend fun videoArtifactPath(now: Long = System.currentTimeMillis()): String =
    "videos/${currentRunSessionId() ?: 0L}-$now.mp4"

internal const val VIDEO_MODEL_NOT_CONFIGURED =
    "未配置视频模型：请在 设置 → 默认模型 → 视频模型 里指定"

internal const val VIDEO_IMAGE_MAX_BYTES = 5 * 1024 * 1024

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
 * 优先取供应商条目里显式配置的值；留空时回退到内置预设默认值（例如 zhipu 的 `/async-result/{id}`），
 * 使老用户无需手动补填也能直接跑通。
 */
internal fun resolveVideoResultPathTemplate(
    configuredPath: String?,
    providerId: String,
    videoBaseUrl: String = ""
): String =
    configuredPath?.trim()?.takeIf { it.isNotBlank() }
        ?: if (videoBaseUrl.isNotBlank()) "" else ProviderPreset.byId(providerId).videoResultPath

/**
 * 判定异常是否属于「供应商拒绝当前 size 参数」的 4xx 报错：
 * 仅命中 4xx 且报错文案提及 size / 尺寸 / 分辨率 时才允许去掉 size 重试一次。
 */
internal fun isVideoSizeRejectedError(error: Throwable): Boolean {
    val httpErr = error as? ApiHttpException ?: return false
    if (httpErr.statusCode !in 400..499) return false
    val msg = httpErr.message.orEmpty()
    return msg.contains("size", ignoreCase = true) ||
        msg.contains("尺寸") ||
        msg.contains("分辨率")
}

/**
 * 解析图生视频参考图参数：
 * - 留空：返回空串；
 * - http(s) 链接或 data:image/ URI：原样透传；
 * - 工作区相对路径：读取字节、校验扩展名与 5MB 上限，编成 data URI。
 */
internal fun resolveVideoImageUrl(
    rawImageUrl: String,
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
        if (commaIdx > 0 && trimmed.substring(0, commaIdx).contains(";base64", ignoreCase = true)) {
            val payload = trimmed.substring(commaIdx + 1).filterNot { it.isWhitespace() }
            val padding = when {
                payload.endsWith("==") -> 2
                payload.endsWith("=") -> 1
                else -> 0
            }
            val estimatedBytes = ((payload.length.toLong() * 3L) / 4L - padding).coerceAtLeast(0L)
            if (estimatedBytes > VIDEO_IMAGE_MAX_BYTES) {
                val mb = String.format(java.util.Locale.ROOT, "%.2f", estimatedBytes / (1024.0 * 1024.0))
                return Result.failure(IllegalArgumentException("参考图过大（约 ${mb} MB），不能超过 5 MB"))
            }
        }
        return Result.success(trimmed)
    }
    val fileName = trimmed.substringAfterLast('/').substringAfterLast('\\')
    val ext = if ('.' in fileName) fileName.substringAfterLast('.').lowercase() else ""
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
        val mb = String.format(java.util.Locale.ROOT, "%.2f", bytes.size / (1024.0 * 1024.0))
        return Result.failure(IllegalArgumentException("参考图过大（${mb} MB），不能超过 5 MB"))
    }
    val encoded = Base64.getEncoder().encodeToString(bytes)
    return Result.success("data:$mime;base64,$encoded")
}
