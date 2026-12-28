package com.mobileagent.agent.tools

import com.mobileagent.agent.currentForRun

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ModelRef
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.ToolResult
import com.mobileagent.model.knownProviderIds
import com.mobileagent.model.parseModelRef
import com.mobileagent.model.withRoleModel
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.WireMessage
import com.mobileagent.net.supportsTemperature
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/**
 * 使用默认翻译模型的真实翻译工具。空角色配置时沿用对话模型。
 *
 * ## 双基准（1.23.77 P2②，并发隔离）
 * - **模型名**来自 run 生效设置（[settingsProvider]，含会话覆盖）；
 * - **供应商槽基准**来自 run 启动时的全局快照（[globalSettingsProvider]）；
 * - 两者永不互换，run 内不重读全局。
 * - 判定逻辑集中在 [chooseRoleModelSettings]（图像 / 翻译 / OCR 三个工具共用一份）。
 *
 * 生产构造必须显式传 [globalSettingsProvider]；默认值仅非 run 上下文（测试 / 直调）使用。
 */
class TranslateTextTool(
    private val settingsProvider: suspend () -> AppSettings,
    private val clientFactory: (AppSettings) -> OpenAiClient,
    private val globalSettingsProvider: suspend () -> AppSettings = settingsProvider
) : AgentTool {
    override val name: String = "translate_text"
    override val description: String =
        "翻译文本。根据用户给定的目标语言翻译，保留原意、专有名词、格式与占位符；" +
            "使用 设置 → 默认模型 → 翻译模型 指定的模型（未设置时跟随对话模型）。"
    override val requiredArgs: List<String> = listOf("text", "target_language")
    override val isReadOnly: Boolean = true

    private companion object {
        const val MAX_TRANSLATION_CHARS = 16_000

        /**
         * 翻译请求的 system 段。职责同 [com.mobileagent.agent.SummaryManager.SUMMARY_SYSTEM_PROMPT]：
         * 满足上游「首条必须是 system」的校验（否则 400 code=11128）。
         * 语言方向、格式要求与原文仍在 user 段——它们是逐次变化的素材，不进 system。
         */
        const val TRANSLATE_SYSTEM_PROMPT: String =
            "你是翻译器。严格按用户消息给出的语言方向与格式要求输出，只输出译文，不要任何解释。"
    }

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("text") {
            put("type", "string")
            put("description", "需要翻译的原文")
        }
        putJsonObject("target_language") {
            put("type", "string")
            put("description", "目标语言，例如简体中文、English、日本語")
        }
        putJsonObject("source_language") {
            put("type", "string")
            put("description", "源语言；留空时自动识别")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val text = args.stringArg("text").trim()
        val target = args.stringArg("target_language").trim()
        if (text.isEmpty()) return@withContext ToolResult.error("translate_text 缺少待翻译文本")
        if (text.length > MAX_TRANSLATION_CHARS) {
            return@withContext ToolResult.error("待翻译文本过长（上限 ${MAX_TRANSLATION_CHARS} 个字符），请分段翻译")
        }
        if (target.isEmpty()) return@withContext ToolResult.error("translate_text 缺少 target_language")

        val source = args.stringArg("source_language").trim().ifBlank { "自动识别" }
        // 模型名取 run 快照、槽基准取启动快照（详见类头 KDoc）。
        // 判定与图像工具共用 [chooseRoleModelSettings]，这里只补自己的角色前缀。
        val runSettings = settingsProvider()
        val base = globalSettingsProvider()
        val ok = when (val choice = chooseRoleModelSettings(runSettings, base, runSettings.translateModel)) {
            is RoleModelChoice.Invalid -> return@withContext ToolResult.error("翻译模型${choice.message}")
            is RoleModelChoice.Ok -> choice
        }
        if (needsSwitchLog(ok.ref, base.providerId)) {
            AppLog.info(
                "translate",
                "translate model explicit provider switch base=${base.providerId} -> target=${ok.ref!!.providerId}, model=${ok.ref.model}"
            )
        }
        val settings = ok.settings
        val prompt = buildString {
            append("请将以下文本从").append(source).append("翻译为").append(target).append("。\n")
            append("只输出译文，不要解释，不要添加引号；保留原文的段落、列表、代码、Markdown、数字、链接和占位符。\n\n")
            append("原文：\n").append(text)
        }
        try {
            val response = clientFactory(settings).chatCancellable(
                ChatRequest(
                    model = settings.model,
                    // 首条必须是 system（与 SummaryManager / TaskPlanner / MemorySidecar 同一判据）：
                    // 部分上游对 messages[0].role != "system" 直接回 400 code=11128，
                    // 表现为「翻译工具一直报失败」，且错误文案会误导用户以为模型不支持翻译。
                    messages = listOf(
                        WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(TRANSLATE_SYSTEM_PROMPT)),
                        WireMessage(role = ROLE_USER, content = JsonPrimitive(prompt))
                    ),
                    temperature = if (supportsTemperature(settings.model)) 0.2 else null,
                    stream = false,
                    maxTokens = 4096
                )
            )
            val translated = response.choices.firstOrNull()?.message?.content
                .let { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
                .trim()
            if (translated.isBlank()) ToolResult.error("翻译模型返回了空内容")
            else ToolResult.ok(translated)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error("翻译失败：${e.message ?: e::class.simpleName}")
        }
    }
}

/**
 * 使用默认 OCR 模型识别工作区图片中的文字；支持内置与 SAF 工作区。
 *
 * ## 双基准（1.23.77 P2②，并发隔离）
 * - **模型名**来自 run 生效设置（[settingsProvider]，含会话覆盖）；
 * - **供应商槽基准**来自 run 启动时的全局快照（[globalSettingsProvider]）；
 * - 两者永不互换，run 内不重读全局。
 * - 判定逻辑集中在 [chooseRoleModelSettings]（图像 / 翻译 / OCR 三个工具共用一份）。
 *
 * 生产构造必须显式传 [globalSettingsProvider]；默认值仅非 run 上下文（测试 / 直调）使用。
 */
class OcrImageTool(
    private val settingsProvider: suspend () -> AppSettings,
    private val workspaceProvider: WorkspaceProvider,
    private val clientFactory: (AppSettings) -> OpenAiClient,
    private val globalSettingsProvider: suspend () -> AppSettings = settingsProvider
) : AgentTool {
    override val name: String = "ocr_image"
    override val description: String =
        "识别工作区图片中的文字并尽量保留阅读顺序与段落。参数 path 是工作区内图片的相对路径；" +
            "使用 设置 → 默认模型 → OCR 模型 指定的视觉模型（未设置时跟随对话模型）。"
    override val requiredArgs: List<String> = listOf("path")
    override val isReadOnly: Boolean = true

    /** 识别结果来自图片本身（可能是截图/扫描件/他人发来的图），按不可信处理（1.23.44）。 */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "工作区内图片的相对路径，例如 images/screenshot.png")
        }
        putJsonObject("language") {
            put("type", "string")
            put("description", "图片文字的语言线索；留空则自动识别")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path").trim()
        if (path.isEmpty()) return@withContext ToolResult.error("ocr_image 缺少图片 path")
        val imageMime = try {
            imageMime(path)
        } catch (e: Exception) {
            return@withContext ToolResult.error(e.message ?: "不支持的图片格式")
        }
        // 模型名取 run 快照、槽基准取启动快照（详见类头 KDoc）。
        // 放在读图之前：配置类错误先报出来，不必先做一次最多 8 MiB 的读盘。
        val runSettings = settingsProvider()
        val base = globalSettingsProvider()
        val ok = when (val choice = chooseRoleModelSettings(runSettings, base, runSettings.ocrModel)) {
            is RoleModelChoice.Invalid -> return@withContext ToolResult.error("OCR 模型${choice.message}")
            is RoleModelChoice.Ok -> choice
        }
        if (needsSwitchLog(ok.ref, base.providerId)) {
            AppLog.info(
                "ocr",
                "ocr model explicit provider switch base=${base.providerId} -> target=${ok.ref!!.providerId}, model=${ok.ref.model}"
            )
        }
        val settings = ok.settings
        val dataUri = try {
            val workspace = workspaceProvider.currentForRun()
            workspace.localPath(path)?.let { lp ->
                val f = java.io.File(lp)
                if (f.isFile && f.length() > MAX_IMAGE_BYTES) {
                    error("图片过大（上限 ${MAX_IMAGE_BYTES / 1024 / 1024} MiB）")
                }
            }
            val bytes = workspace.readBytesCapped(path, MAX_IMAGE_BYTES.toLong()).getOrThrow()
            if (bytes.isEmpty()) error("图片文件为空")
            if (bytes.size > MAX_IMAGE_BYTES) error("图片过大（上限 ${MAX_IMAGE_BYTES / 1024 / 1024} MiB）")
            if (!matchesImageSignature(imageMime, bytes)) error("图片内容与文件扩展名不匹配或文件已损坏")
            "data:$imageMime;base64,${Base64.getEncoder().encodeToString(bytes)}"
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return@withContext ToolResult.error("读取 OCR 图片失败：${e.message}")
        }

        val language = args.stringArg("language").trim().ifBlank { DEFAULT_OCR_LANGUAGE }
        try {
            val response = clientFactory(settings).chatCancellable(
                ChatRequest(
                    model = settings.model,
                    // 首条必须是 system（与 SummaryManager / TaskPlanner / MemorySidecar 同一判据）：
                    // 部分上游对 messages[0].role != "system" 直接回 400 code=11128，
                    // 表现为「OCR 一直报失败」，错误文案还会误导用户以为模型不支持图片输入。
                    // system 用纯文本，多模态 JsonArray 仍留在 user 段——两者角色不同不可合并。
                    messages = buildOcrMessages(dataUri, language),
                    temperature = if (supportsTemperature(settings.model)) 0.1 else null,
                    stream = false,
                    maxTokens = 4096
                )
            )
            val recognized = response.choices.firstOrNull()?.message?.content
                .let { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
                .trim()
            if (recognized.isBlank()) ToolResult.error("OCR 模型返回了空内容")
            else ToolResult.ok(recognized)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error("OCR 识别失败：${e.message ?: e::class.simpleName}（请确认模型支持图片输入）")
        }
    }

    private fun imageMime(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "png" -> "image/png"
        else -> error("不支持的图片格式，请使用 PNG、JPEG、WebP 或 GIF")
    }

    private fun matchesImageSignature(mime: String, bytes: ByteArray): Boolean = when (mime) {
        "image/png" -> bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        )
        "image/jpeg" -> bytes.size >= 3 && bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        "image/webp" -> bytes.size >= 12 &&
            bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
            bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray())
        "image/gif" -> bytes.size >= 6 && (
            bytes.copyOfRange(0, 6).contentEquals("GIF87a".toByteArray()) ||
                bytes.copyOfRange(0, 6).contentEquals("GIF89a".toByteArray())
            )
        else -> false
    }

    private companion object {
        const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    }
}

/**
 * OCR 请求的 system 段。职责同 [TranslateTextTool.TRANSLATE_SYSTEM_PROMPT]：
 * 满足上游「首条必须是 system」的校验（否则 400 code=11128）。
 * 语言线索、输出格式与图片本身仍在 user 段（图片必须跟着 user 走）。
 */
internal const val OCR_SYSTEM_PROMPT: String =
    "你是图片文字识别器。严格按用户消息给出的格式要求输出识别结果，不要添加任何解释。"

/** OCR 未指定语言线索时的默认值。 */
internal const val DEFAULT_OCR_LANGUAGE = "自动识别"

/**
 * OCR 请求的消息体（1.23.111 抽为纯函数，JVM 单测可直接测，不需要伪造 WorkspaceProvider）。
 *
 * 结构契约（与上游 400 `code=11128` 直接相关）：
 * - `messages[0]` 必须是 `system` 纯文本，**不能**把图片塞进 system；
 * - 多模态 JsonArray 留在 user 段：text 在前（语言线索 + 输出格式），image_url 在后；
 * - 语言线索逐次变化，不进 system（保证 system 段稳定，可被上游缓存复用）。
 */
internal fun buildOcrMessages(dataUri: String, language: String): List<WireMessage> {
    val content = buildJsonArray {
        add(buildJsonObject {
            put("type", "text")
            put(
                "text",
                "请识别图片中的全部可见文字。语言线索：$language。" +
                    "按原阅读顺序输出，尽量保留段落、表格结构、标点与换行；" +
                    "无法辨认的片段标记为 [不清晰]，不要猜测或添加解释。"
            )
        })
        add(buildJsonObject {
            put("type", "image_url")
            putJsonObject("image_url") { put("url", dataUri) }
        })
    }
    return listOf(
        WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(OCR_SYSTEM_PROMPT)),
        WireMessage(role = ROLE_USER, content = content)
    )
}

/** 角色模型判定的结果：要么给出可用设置与解析出的引用，要么给出面向用户的错误（不含角色前缀）。 */
internal sealed interface RoleModelChoice {
    data class Ok(val settings: AppSettings, val ref: ModelRef?) : RoleModelChoice
    data class Invalid(val message: String) : RoleModelChoice
}

/**
 * 角色模型的「模型名 / 供应商槽」判定（P2②，图像 / 翻译 / OCR 三个工具共用同一份）。
 *
 * 不变式：模型名来自 run 生效设置（raw 由调用方从 run 快照取好）；供应商槽基准一律取
 * run 启动时的全局快照 [base]。两者永不互换，run 内不重读全局。
 * 空 raw = 跟随本轮对话模型（返回 [run] 原样，槽也是 run 的槽）。
 *
 * 三条边界都收在这里，调用方只负责加上自己的角色前缀（如「翻译模型」「OCR 模型」）：
 * - 边界②：未知前缀 / `@` 在首尾 / 空模型名——当纯模型名发出去只会 400；
 * - 边界③：parseModelRef 保证两字段非空，这里是纵深防御（实际畸形串由边界② 拦下）。
 */
internal fun chooseRoleModelSettings(run: AppSettings, base: AppSettings, raw: String): RoleModelChoice {
    val modelRaw = raw.trim()
    if (modelRaw.isEmpty()) return RoleModelChoice.Ok(run, null)
    val ref = parseModelRef(modelRaw, knownProviderIds(base))
    if (ref == null && '@' in modelRaw) return RoleModelChoice.Invalid("供应商引用无效：$modelRaw")
    if (ref != null && (ref.providerId.isBlank() || ref.model.isBlank())) {
        return RoleModelChoice.Invalid("引用不完整：$modelRaw")
    }
    // 槽来自启动快照，模型名来自 run 快照。
    return RoleModelChoice.Ok(base.withRoleModel(modelRaw), ref)
}

/** 只有显式切到别的槽才值得记一条诊断日志；同槽不记，避免每张图/每次翻译刷屏。 */
internal fun needsSwitchLog(ref: ModelRef?, baseProviderId: String): Boolean =
    ref != null && ref.providerId.isNotBlank() && ref.providerId != baseProviderId
