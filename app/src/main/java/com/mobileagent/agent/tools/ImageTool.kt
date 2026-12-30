package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.currentForRun
import com.mobileagent.agent.currentRunSessionId
import com.mobileagent.agent.stringArg
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.ToolResult
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.GeneratedImageResult
import com.mobileagent.net.ImageGenerationOptions
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.detectImageFormat
import com.mobileagent.util.AppLog
import com.mobileagent.util.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.Locale

/**
 * 文生图 / 图生图：支持 OpenAI 兼容、Agnes Image 与阿里云 DashScope 原生生图协议，
 * 结果按真实文件头格式（PNG/JPG/WebP）存到工作区 images/ 目录并返回路径与上游公开链接。
 *
 * ## 双基准（1.23.77 P2②，并发隔离）
 * 图像请求涉及两件互相独立的东西，分别由两个闭包提供，**永不互换**：
 * - **模型名**来自 run 生效设置（[settingsProvider]，含会话覆盖 / 助手默认 / run 覆盖）。
 * - **供应商槽基准**（apiKey / baseUrl / apiPath / extraHeaders 整槽）来自 run 启动时的全局快照（[globalSettingsProvider]）。
 */
class ImageTool(
    private val settingsProvider: suspend () -> AppSettings,
    private val workspaceProvider: WorkspaceProvider,
    private val clientFactory: (AppSettings) -> OpenAiClient,
    private val globalSettingsProvider: suspend () -> AppSettings = settingsProvider,
    private val attachmentsDir: File? = null,
    private val imageCompressor: (ByteArray, String) -> Pair<ByteArray, String> = ::compressVideoReferenceImageIfNeeded
) : AgentTool {

    override val name = "generate_image"
    override val description =
        "根据文字描述（可选参考图进行图生图/多图融合/角色一致性、画幅比例、负面提示词等）生成图片，保存到工作区 images/ 目录并返回路径与上游链接；" +
            "需先在 设置 → 默认模型 → 图像模型 里指定模型（支持 OpenAI/Seedream、Agnes Image 与阿里云 DashScope 原生协议）。" +
            "若返回上游链接，可直接传给 generate_video 作为首帧/尾帧/参考图。"

    override val requiredArgs = listOf("prompt")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("prompt") {
            put("type", "string")
            put("description", "图片的文字描述（越具体越好）")
        }
        putJsonObject("size") {
            put("type", "string")
            put("description", "尺寸或清晰度档位，如 1024x1024、1024x1792、1K、2K；留空用供应商默认")
        }
        putJsonObject("ratio") {
            put("type", "string")
            put("description", "可选画幅比例，如 1:1、16:9、9:16、3:4、4:3、2:3、3:2、21:9（Agnes / 部分 OpenAI 兼容模型支持）")
        }
        putJsonObject("negative_prompt") {
            put("type", "string")
            put("description", "可选负面提示词（不希望出现的画面元素，如模糊、水印、畸形手指；不支持的供应商会自动降级忽略）")
        }
        putJsonObject("image_urls") {
            put("type", "array")
            put("description", "可选参考图列表（用于图生图、多图融合、角色/画风一致）：每项支持 http(s) 图片链接或工作区相对路径（png/jpeg/jpg/webp，≤5MB，超 1MB 自动压缩）")
            putJsonObject("items") {
                put("type", "string")
            }
        }
        putJsonObject("image_url") {
            put("type", "string")
            put("description", "可选单张参考图（image_urls 的快捷别名）：支持 http(s) 图片链接或工作区相对路径")
        }
        putJsonObject("name") {
            put("type", "string")
            put("description", "可选输出文件名（不含目录，如 hero_keyframe.png）；留空自动命名")
        }
        putJsonObject("seed") {
            put("type", "integer")
            put("description", "可选随机种子（用于复现或微调画面风格）")
        }
        putJsonObject("watermark") {
            put("type", "boolean")
            put("description", "可选是否添加供应商水印（如 Seedream / DashScope 设为 false 去水印）")
        }
        putJsonObject("prompt_extend") {
            put("type", "boolean")
            put("description", "可选是否开启供应商自动扩写提示词（DashScope 等支持；需严格按描述出图时可设为 false）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val prompt = args.stringArg("prompt").trim()
        if (prompt.isBlank()) return@withContext ToolResult.error("generate_image 需要 prompt")
        val size = args.stringArg("size").trim()
        val ratio = args.stringArg("ratio").trim()
        val negativePrompt = args.stringArg("negative_prompt").trim()
        val customName = args.stringArg("name").trim()
        val seed = (args["seed"] as? JsonPrimitive)?.longOrNull
        val watermark = (args["watermark"] as? JsonPrimitive)?.booleanOrNull
        val promptExtend = (args["prompt_extend"] as? JsonPrimitive)?.booleanOrNull

        val rawImageRefs = buildList {
            val single = args.stringArg("image_url").trim()
            if (single.isNotEmpty()) add(single)
            when (val arr = args["image_urls"]) {
                is JsonArray -> arr.forEach { el ->
                    val s = (el as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (s.isNotEmpty()) add(s)
                }
                is JsonPrimitive -> arr.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                else -> Unit
            }
        }.distinct().take(IMAGE_MAX_REFERENCE_COUNT)

        val workspace = workspaceProvider.currentForRun()
        val resolvedRefs = mutableListOf<String>()
        for (rawRef in rawImageRefs) {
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
                return@withContext ToolResult.error("读取参考图失败（$rawRef）：${e.message}")
            }
            if (resolved.isNotBlank()) resolvedRefs += resolved
        }

        // 模型名看 run 快照，槽基准看启动快照；判定细节见 [chooseImageModelSettings]。
        val runSettings = settingsProvider()
        val base = globalSettingsProvider()
        val choice = chooseImageModelSettings(runSettings, base)
        if (choice is RoleModelChoice.Invalid) return@withContext ToolResult.error(choice.message)
        val ok = choice as RoleModelChoice.Ok
        if (needsSwitchLog(ok.ref, base.providerId)) {
            AppLog.info(
                "image",
                "image model explicit provider switch base=${base.providerId} -> target=${ok.ref!!.providerId}, model=${ok.ref.model}"
            )
        }
        val targetCfg = ok.settings.providerConfigs.firstOrNull { it.providerId == ok.settings.providerId }
        val imageSettings = targetCfg?.imageBaseUrl?.takeIf { it.isNotBlank() }?.let { overrideUrl ->
            ok.settings.copy(baseUrl = overrideUrl)
        } ?: ok.settings
        val imagePath = targetCfg?.imageApiPath?.takeIf { it.isNotBlank() } ?: "/images/generations"
        val model = imageSettings.model

        val options = ImageGenerationOptions(
            ratio = ratio,
            negativePrompt = negativePrompt,
            imageUrls = resolvedRefs,
            seed = seed,
            watermark = watermark,
            promptExtend = promptExtend
        )

        val generated = runCatchingCancellable {
            runInterruptible {
                generateImageWithFallback(
                    client = clientFactory(imageSettings),
                    prompt = prompt,
                    model = model,
                    size = size,
                    imagePath = imagePath,
                    options = options
                )
            }
        }.getOrElse { e ->
            return@withContext ToolResult.error(
                "生成图片失败：${e.message}（供应商可能不支持 $imagePath，或模型名/参数不对）"
            )
        }

        val bytes = generated.bytes
        val format = detectImageFormat(bytes)
        // 产物名带会话 id 前缀（或自定义名）：两个会话并发出图时各写各的文件，不会互相覆盖。
        val name = imageArtifactPath(
            extension = format.extension,
            customName = customName
        )
        val saved = workspace.writeBytes(name, bytes)
        if (saved.isFailure) {
            return@withContext ToolResult.error("保存图片失败：${saved.exceptionOrNull()?.message}")
        }

        val local = resolveChatMediaAttachmentPath(workspace, name, bytes, attachmentsDir)
        val sourceUrlHint = generated.sourceUrl?.takeIf { it.isNotBlank() }?.let {
            "；上游链接：$it（可直接传给 generate_video）"
        }.orEmpty()
        ToolResult.ok(
            text = "已生成图片并保存到 $name（${bytes.size / 1024} KB$sourceUrlHint）",
            attachments = local?.let {
                listOf(
                    Attachment(
                        path = it,
                        name = name.substringAfterLast('/'),
                        mime = format.mime,
                        kind = Attachment.KIND_IMAGE
                    )
                )
            }.orEmpty()
        )
    }
}

/**
 * 生图参数降级重试：
 * 1) 若传了可选扩展参数（ratio/negative_prompt/seed/watermark/prompt_extend）且供应商返回 4xx 参数拒绝，
 *    剥离扩展参数（保留参考图 imageUrls）重试一次；
 * 2) 若仍返回 4xx 且传了 size，则一并剥离 size 再重试一次。
 */
internal fun generateImageWithFallback(
    client: OpenAiClient,
    prompt: String,
    model: String,
    size: String,
    imagePath: String,
    options: ImageGenerationOptions
): GeneratedImageResult {
    val hasOptionalExtras = options.ratio.isNotBlank() ||
        options.negativePrompt.isNotBlank() ||
        options.seed != null ||
        options.watermark != null ||
        options.promptExtend != null

    try {
        return client.generateImageDetailed(prompt, model, size, imagePath, options)
    } catch (e: Throwable) {
        if (!isImageParamRejectedError(e)) throw e
        if (hasOptionalExtras) {
            AppLog.info("image", "生图扩展参数被供应商拒绝，剥离扩展参数后重试一次：${e.message}")
            val stripped = ImageGenerationOptions(imageUrls = options.imageUrls)
            try {
                return client.generateImageDetailed(prompt, model, size, imagePath, stripped)
            } catch (e2: Throwable) {
                if (size.isNotBlank() && isImageParamRejectedError(e2)) {
                    AppLog.info("image", "生图 size=$size 仍被供应商拒绝，剥离 size 重试一次：${e2.message}")
                    return client.generateImageDetailed(prompt, model, "", imagePath, stripped)
                }
                throw e2
            }
        }
        if (size.isNotBlank()) {
            AppLog.info("image", "生图 size=$size 被供应商拒绝，剥离 size 重试一次：${e.message}")
            return client.generateImageDetailed(prompt, model, "", imagePath, options)
        }
        throw e
    }
}

internal fun isImageParamRejectedError(error: Throwable): Boolean {
    val httpErr = error as? ApiHttpException ?: return false
    return httpErr.statusCode == 400 || httpErr.statusCode == 422
}

/**
 * 图像产物的相对路径：
 * - 传 [customName] 时清洗后写入 `images/<customName>.<extension>`；
 * - 未传时为 `images/<sessionId>-<timestamp>.<extension>`。
 */
internal suspend fun imageArtifactPath(
    now: Long = System.currentTimeMillis(),
    extension: String = "png",
    customName: String = ""
): String {
    val cleanExt = extension.trim().trimStart('.').lowercase(Locale.ROOT).ifBlank { "png" }
    val cleanedCustom = sanitizeImageFileName(customName)
    if (cleanedCustom.isNotEmpty()) {
        val base = cleanedCustom.replace(Regex("""\.(png|jpe?g|webp|gif)$""", RegexOption.IGNORE_CASE), "")
            .trim('_', '.')
            .ifBlank { "image-$now" }
        return "images/$base.$cleanExt"
    }
    return "images/${currentRunSessionId() ?: 0L}-$now.$cleanExt"
}

private fun sanitizeImageFileName(raw: String): String {
    val base = raw.trim().substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("""\.{2,}"""), "_")
        .replace(Regex("""[^\p{L}\p{N}._-]"""), "_")
        .replace(Regex("""_+"""), "_")
        .trim('_', '.')
    return base.take(48)
}

/** 边界①（未配置图像模型）的用户可见文案；抽成常量，测试可精确比对。 */
internal const val IMAGE_MAX_REFERENCE_COUNT = 10

internal const val IMAGE_MODEL_NOT_CONFIGURED =
    "未配置图像模型：请在 设置 → 默认模型 → 图像模型 里指定（如 dall-e-3、gpt-image-1）"

/**
 * 图像模型的生效判定：run 快照优先、启动快照兜底；边界① 未配置直接报错，
 * 绝不回退会话主模型供应商（那会把图发到聊天端点）。
 */
internal fun chooseImageModelSettings(run: AppSettings, base: AppSettings): RoleModelChoice {
    val modelRaw = run.imageModel.ifBlank { base.imageModel }.trim()
    if (modelRaw.isBlank()) return RoleModelChoice.Invalid(IMAGE_MODEL_NOT_CONFIGURED)
    return when (val choice = chooseRoleModelSettings(run, base, modelRaw)) {
        is RoleModelChoice.Invalid -> RoleModelChoice.Invalid("图像模型${choice.message}")
        is RoleModelChoice.Ok -> choice
    }
}
