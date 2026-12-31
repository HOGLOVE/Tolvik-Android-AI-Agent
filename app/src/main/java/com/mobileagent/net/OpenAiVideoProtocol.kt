package com.mobileagent.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val DASHSCOPE_ASYNC_HEADER = "X-DashScope-Async"
internal const val DASHSCOPE_DEFAULT_RESULT_PATH = "/api/v1/tasks/{task_id}"
internal const val AGNES_DEFAULT_RESULT_PATH = "/agnesapi?video_id={id}&model_name={model}"
internal const val VIDEO_DEFAULT_POLL_TIMEOUT_MS = 300_000L

/** 视频生成协议形态。 */
internal enum class VideoProtocol {
    OPENAI_COMPAT,
    DASHSCOPE_NATIVE,
    /** Agnes /v1/videos 协议：mode/seconds/size/aspect_ratio/first_frame，轮询 /agnesapi?video_id={id}&model_name={model}。 */
    AGNES_VIDEO
}

/** 视频任务提交结果：同步直返字节，或异步任务 ID。 */
sealed class VideoSubmitResult {
    class Immediate(val bytes: ByteArray) : VideoSubmitResult()
    data class Pending(val taskId: String) : VideoSubmitResult()
}

/** 视频任务轮询结果：已出片，或超时仍在生成中（保留 taskId 供续查）。 */
sealed class VideoPollResult {
    class Completed(val bytes: ByteArray) : VideoPollResult()
    data class StillRunning(val taskId: String, val lastStatus: String = "") : VideoPollResult()
}

/**
 * 拼接视频提交/轮询的完整请求 URL：
 * - [path] 本身是完整 http(s) URL 时直接使用；
 * - DashScope 原生根路径（`/api/v1/...`）遇到 `/compatible-mode/v1` 或 `/compatible-mode` 的 Base URL 时，
 *   自动剥离兼容模式前缀，避免拼出 `/compatible-mode/v1/api/v1/...` 导致 404；
 * - 其余路径沿用 `baseUrl + "/" + path` 标准拼接。
 */
internal fun resolveVideoUrl(baseUrl: String, path: String): String {
    val trimmedPath = path.trim()
    if (trimmedPath.startsWith("http://", ignoreCase = true) ||
        trimmedPath.startsWith("https://", ignoreCase = true)
    ) {
        return trimmedPath
    }
    val cleanBase = baseUrl.trim().trimEnd('/')
    val normalizedPath = "/" + trimmedPath.trimStart('/')
    val effectiveBase = when {
        normalizedPath.startsWith("/api/v1/", ignoreCase = true) -> when {
            cleanBase.endsWith("/compatible-mode/v1", ignoreCase = true) ->
                cleanBase.dropLast("/compatible-mode/v1".length)
            cleanBase.endsWith("/compatible-mode", ignoreCase = true) ->
                cleanBase.dropLast("/compatible-mode".length)
            else -> cleanBase
        }
        normalizedPath.startsWith("/agnesapi", ignoreCase = true) &&
            cleanBase.endsWith("/v1", ignoreCase = true) ->
            cleanBase.dropLast("/v1".length)
        else -> cleanBase
    }
    return effectiveBase.trimEnd('/') + normalizedPath
}

internal fun detectVideoProtocol(path: String, model: String = ""): VideoProtocol {
    val lowerPath = path.trim().lowercase(java.util.Locale.ROOT)
    if (lowerPath.contains("video-synthesis") || lowerPath.contains("image2video")) {
        return VideoProtocol.DASHSCOPE_NATIVE
    }
    val lowerModel = model.trim().lowercase(java.util.Locale.ROOT)
    if (lowerModel.startsWith("agnes-video")) {
        return VideoProtocol.AGNES_VIDEO
    }
    return VideoProtocol.OPENAI_COMPAT
}

internal fun normalizeDashScopeVideoSize(size: String): String {
    val trimmed = size.trim()
    if (trimmed.isEmpty()) return ""
    // DashScope 原生参数使用 * 分隔分辨率（如 1280*720），兼容用户/模型习惯传入的 1280x720
    return if (Regex("""^\d+[xX]\d+$""").matches(trimmed)) {
        trimmed.replace('x', '*').replace('X', '*')
    } else {
        trimmed
    }
}

internal enum class DashScopeVideoSchema {
    /** Wan 3.0 / Wan 2.7 T2V/R2V：input.media=[{type:"first_frame",url}] + parameters.resolution/ratio/duration */
    MEDIA_V2_RESOLUTION_RATIO,
    /** Wan 2.7 I2V：input.media=[{type:"first_frame",url}] + parameters.resolution/duration（画幅跟随首帧，不传 ratio） */
    MEDIA_V2_RESOLUTION_ONLY,
    /** 旧版 DashScope I2V（wanx2.1/wan2.2/wan2.5/wan2.6-i2v）：input.img_url + parameters.resolution/duration */
    LEGACY_I2V_RESOLUTION,
    /** 旧版 DashScope T2V/R2V（wan2.5/2.6-t2v/r2v 等）：input.img_url + parameters.size/duration */
    LEGACY_SIZE
}

internal fun detectDashScopeVideoSchema(model: String): DashScopeVideoSchema {
    val lower = model.trim().substringAfterLast('/').lowercase(java.util.Locale.ROOT)
    return when {
        lower.startsWith("wan2.7-i2v") || lower.startsWith("wan2.7_i2v") ->
            DashScopeVideoSchema.MEDIA_V2_RESOLUTION_ONLY
        lower.startsWith("wan3.") || lower.startsWith("wan3-") ||
            lower.startsWith("wan2.7") || lower.startsWith("happywan") ->
            DashScopeVideoSchema.MEDIA_V2_RESOLUTION_RATIO
        lower.contains("-i2v") || lower.contains("_i2v") ->
            DashScopeVideoSchema.LEGACY_I2V_RESOLUTION
        else -> DashScopeVideoSchema.LEGACY_SIZE
    }
}

internal data class DashScopeResolutionSpec(
    val resolution: String = "",
    val ratio: String = ""
)

private val DASHSCOPE_RATIO_OPTIONS = listOf(
    "21:9" to (21.0 / 9.0),
    "16:9" to (16.0 / 9.0),
    "4:3" to (4.0 / 3.0),
    "1:1" to 1.0,
    "3:4" to (3.0 / 4.0),
    "9:16" to (9.0 / 16.0)
)
private val DASHSCOPE_VALID_RATIOS = setOf("adaptive", "21:9", "16:9", "4:3", "1:1", "3:4", "9:16")
private val DASHSCOPE_TIER_REGEX = Regex("""^(480|720|1080)[pP]$|^4[kK]$""")
private val DASHSCOPE_WH_REGEX = Regex("""^(\d+)[xX*](\d+)$""")

/**
 * 将 `size`（如 `720*1280`、`1280x720`、`720P`、`9:16`）与显式 `resolution` / `ratio`
 * 规范化为 DashScope Wan3.0/Wan2.7 的 `parameters.resolution` 与 `parameters.ratio`。
 */
internal fun parseDashScopeResolutionAndRatio(
    size: String,
    explicitResolution: String = "",
    explicitRatio: String = ""
): DashScopeResolutionSpec {
    var res = explicitResolution.trim().let {
        if (DASHSCOPE_TIER_REGEX.matches(it)) it.uppercase(java.util.Locale.ROOT) else ""
    }
    var rat = explicitRatio.trim().lowercase(java.util.Locale.ROOT).let {
        if (it in DASHSCOPE_VALID_RATIOS) it else ""
    }
    val trimmedSize = size.trim()
    if (trimmedSize.isNotEmpty()) {
        val whMatch = DASHSCOPE_WH_REGEX.matchEntire(trimmedSize)
        when {
            DASHSCOPE_TIER_REGEX.matches(trimmedSize) -> {
                if (res.isEmpty()) res = trimmedSize.uppercase(java.util.Locale.ROOT)
            }
            trimmedSize.lowercase(java.util.Locale.ROOT) in DASHSCOPE_VALID_RATIOS -> {
                if (rat.isEmpty()) rat = trimmedSize.lowercase(java.util.Locale.ROOT)
            }
            whMatch != null -> {
                val w = whMatch.groupValues[1].toLongOrNull() ?: 0L
                val h = whMatch.groupValues[2].toLongOrNull() ?: 0L
                if (w > 0L && h > 0L) {
                    if (res.isEmpty()) {
                        val pixels = w.toDouble() * h.toDouble()
                        res = when {
                            pixels <= 450_000.0 -> "480P"
                            pixels <= 1_200_000.0 -> "720P"
                            else -> "1080P"
                        }
                    }
                    if (rat.isEmpty()) {
                        val target = w.toDouble() / h.toDouble()
                        rat = DASHSCOPE_RATIO_OPTIONS.minBy { (_, r) -> kotlin.math.abs(r - target) }.first
                    }
                }
            }
        }
    }
    return DashScopeResolutionSpec(resolution = res, ratio = rat)
}

/** 当只传了 resolution/ratio 而未传具体 WxH size 时，按标准档位合成通用尺寸（用于 OpenAI/智谱与旧版 DashScope T2V）。 */
internal fun synthesizeSizeFromResolutionAndRatio(
    resolution: String,
    ratio: String,
    separator: Char = 'x'
): String {
    val tier = resolution.trim().uppercase(java.util.Locale.ROOT)
    val rat = ratio.trim().lowercase(java.util.Locale.ROOT)
    if (tier.isEmpty() && rat.isEmpty()) return ""
    val effectiveTier = tier.ifEmpty { "720P" }
    val effectiveRatio = if (rat.isEmpty() || rat == "adaptive") "16:9" else rat
    val dims: Pair<Int, Int>? = when (effectiveTier) {
        "480P" -> when (effectiveRatio) {
            "9:16" -> 480 to 832
            "1:1" -> 624 to 624
            "4:3" -> 720 to 544
            "3:4" -> 544 to 720
            "21:9" -> 960 to 416
            else -> 832 to 480
        }
        "720P" -> when (effectiveRatio) {
            "9:16" -> 720 to 1280
            "1:1" -> 960 to 960
            "4:3" -> 1088 to 832
            "3:4" -> 832 to 1088
            "21:9" -> 1680 to 720
            else -> 1280 to 720
        }
        "1080P" -> when (effectiveRatio) {
            "9:16" -> 1080 to 1920
            "1:1" -> 1440 to 1440
            "4:3" -> 1632 to 1248
            "3:4" -> 1248 to 1632
            "21:9" -> 2520 to 1080
            else -> 1920 to 1080
        }
        else -> null
    }
    return dims?.let { (w, h) -> "$w$separator$h" }.orEmpty()
}

internal fun buildVideoSubmitPayload(
    protocol: VideoProtocol,
    prompt: String,
    model: String,
    size: String,
    durationSeconds: Int?,
    imageUrl: String,
    resolution: String = "",
    ratio: String = "",
    lastImageUrl: String = "",
    negativePrompt: String = "",
    referenceImages: List<String> = emptyList(),
    audio: Boolean? = null,
    promptExtend: Boolean? = null,
    seed: Long? = null,
    watermark: Boolean? = null
): JsonObject {
    val cleanRefs = referenceImages.map { it.trim() }.filter { it.isNotBlank() }
    return when (protocol) {
        VideoProtocol.OPENAI_COMPAT -> buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            if (negativePrompt.isNotBlank()) put("negative_prompt", negativePrompt)
            val effectiveSize = size.trim().ifBlank {
                synthesizeSizeFromResolutionAndRatio(resolution, ratio, separator = 'x')
            }
            if (effectiveSize.isNotBlank()) put("size", effectiveSize)
            if (durationSeconds != null && durationSeconds > 0) put("duration", durationSeconds)
            if (imageUrl.isNotBlank()) put("image_url", imageUrl)
            if (lastImageUrl.isNotBlank()) put("last_image_url", lastImageUrl)
            if (cleanRefs.isNotEmpty()) {
                putJsonArray("reference_images") { cleanRefs.forEach { add(JsonPrimitive(it)) } }
            }
            if (audio != null) put("audio", audio)
            if (promptExtend != null) put("prompt_extend", promptExtend)
            if (seed != null) put("seed", seed)
            if (watermark != null) put("watermark", watermark)
        }
        VideoProtocol.AGNES_VIDEO -> buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            val hasFirst = imageUrl.isNotBlank()
            val hasLast = lastImageUrl.isNotBlank()
            val agnesRefs = cleanRefs.take(5)
            when {
                !hasFirst && !hasLast && agnesRefs.isNotEmpty() -> {
                    put("mode", "reference")
                    putJsonArray("images") { agnesRefs.forEach { add(JsonPrimitive(it)) } }
                }
                hasFirst || hasLast -> {
                    put("mode", "keyframe")
                    if (hasFirst) put("first_frame", imageUrl)
                    if (hasLast) put("last_frame", lastImageUrl)
                }
                else -> put("mode", "text")
            }
            if (durationSeconds != null && durationSeconds > 0) {
                put("seconds", durationSeconds.toString())
            }
            val spec = parseDashScopeResolutionAndRatio(size, resolution, ratio)
            val resolvedSize = spec.resolution.ifBlank {
                if (model.lowercase(java.util.Locale.ROOT).contains("flash")) "720P" else ""
            }
            if (resolvedSize.isNotBlank()) put("size", resolvedSize)
            if (spec.ratio.isNotBlank()) put("aspect_ratio", spec.ratio)
            if (seed != null) put("seed", seed)
        }
        VideoProtocol.DASHSCOPE_NATIVE -> {
            val schema = detectDashScopeVideoSchema(model)
            val hasDuration = durationSeconds != null && durationSeconds > 0
            val useMediaV2 = schema == DashScopeVideoSchema.MEDIA_V2_RESOLUTION_RATIO ||
                schema == DashScopeVideoSchema.MEDIA_V2_RESOLUTION_ONLY
            val hasExtraParams = audio != null || promptExtend != null || seed != null || watermark != null
            buildJsonObject {
                put("model", model)
                putJsonObject("input") {
                    put("prompt", prompt)
                    if (negativePrompt.isNotBlank()) put("negative_prompt", negativePrompt)
                    val hasFirst = imageUrl.isNotBlank()
                    val hasLast = lastImageUrl.isNotBlank()
                    if (useMediaV2) {
                        if (hasFirst || hasLast || cleanRefs.isNotEmpty()) {
                            putJsonArray("media") {
                                if (hasFirst) {
                                    add(buildJsonObject {
                                        put("type", "first_frame")
                                        put("url", imageUrl)
                                    })
                                }
                                if (hasLast) {
                                    add(buildJsonObject {
                                        put("type", "last_frame")
                                        put("url", lastImageUrl)
                                    })
                                }
                                cleanRefs.forEach { ref ->
                                    add(buildJsonObject {
                                        put("type", "reference_image")
                                        put("url", ref)
                                    })
                                }
                            }
                        }
                    } else {
                        if (hasLast) {
                            if (hasFirst) put("first_frame_url", imageUrl)
                            put("last_frame_url", lastImageUrl)
                        } else if (hasFirst) {
                            put("img_url", imageUrl)
                        }
                        if (cleanRefs.isNotEmpty()) {
                            putJsonArray("reference_urls") { cleanRefs.forEach { add(JsonPrimitive(it)) } }
                        }
                    }
                }
                when (schema) {
                    DashScopeVideoSchema.MEDIA_V2_RESOLUTION_RATIO -> {
                        val spec = parseDashScopeResolutionAndRatio(size, resolution, ratio)
                        if (spec.resolution.isNotBlank() || spec.ratio.isNotBlank() || hasDuration || hasExtraParams) {
                            putJsonObject("parameters") {
                                if (spec.resolution.isNotBlank()) put("resolution", spec.resolution)
                                if (spec.ratio.isNotBlank()) put("ratio", spec.ratio)
                                if (hasDuration) put("duration", durationSeconds!!)
                                if (audio != null) put("audio", audio)
                                if (promptExtend != null) put("prompt_extend", promptExtend)
                                if (seed != null) put("seed", seed)
                                if (watermark != null) put("watermark", watermark)
                            }
                        }
                    }
                    DashScopeVideoSchema.MEDIA_V2_RESOLUTION_ONLY,
                    DashScopeVideoSchema.LEGACY_I2V_RESOLUTION -> {
                        val spec = parseDashScopeResolutionAndRatio(size, resolution, ratio)
                        if (spec.resolution.isNotBlank() || hasDuration || hasExtraParams) {
                            putJsonObject("parameters") {
                                if (spec.resolution.isNotBlank()) put("resolution", spec.resolution)
                                if (hasDuration) put("duration", durationSeconds!!)
                                if (audio != null) put("audio", audio)
                                if (promptExtend != null) put("prompt_extend", promptExtend)
                                if (seed != null) put("seed", seed)
                                if (watermark != null) put("watermark", watermark)
                            }
                        }
                    }
                    DashScopeVideoSchema.LEGACY_SIZE -> {
                        val normalizedSize = normalizeDashScopeVideoSize(size).ifBlank {
                            synthesizeSizeFromResolutionAndRatio(resolution, ratio, separator = '*')
                        }
                        if (normalizedSize.isNotBlank() || hasDuration || hasExtraParams) {
                            putJsonObject("parameters") {
                                if (normalizedSize.isNotBlank()) put("size", normalizedSize)
                                if (hasDuration) put("duration", durationSeconds!!)
                                if (audio != null) put("audio", audio)
                                if (promptExtend != null) put("prompt_extend", promptExtend)
                                if (seed != null) put("seed", seed)
                                if (watermark != null) put("watermark", watermark)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun summarizeVideoResponse(raw: String, maxChars: Int = 500): String =
    com.mobileagent.util.redact(raw.trim().take(maxChars)).ifBlank { "(空响应)" }

internal val VIDEO_PENDING_STATUSES = setOf("queued", "pending", "processing", "in_progress", "running", "submitted")
internal val VIDEO_SUCCESS_STATUSES = setOf("success", "succeeded", "completed", "done")
internal val VIDEO_FAILURE_STATUSES = setOf("fail", "failure", "failed", "error", "cancelled", "canceled")

internal fun extractVideoTaskId(root: JsonObject): String? {
    val output = root["output"] as? JsonObject
    val data = root["data"] as? JsonObject
    return (root["video_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (root["videoId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (root["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (root["task_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (output?.get("video_id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (output?.get("task_id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (output?.get("id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (data?.get("video_id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (data?.get("task_id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (data?.get("id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
}

internal fun extractVideoTaskStatus(root: JsonObject): String {
    val output = root["output"] as? JsonObject
    return ((root["status"] as? JsonPrimitive)?.contentOrNull
        ?: (root["task_status"] as? JsonPrimitive)?.contentOrNull
        ?: (output?.get("task_status") as? JsonPrimitive)?.contentOrNull
        ?: (output?.get("status") as? JsonPrimitive)?.contentOrNull)
        ?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
}

internal fun extractVideoFailureMessage(root: JsonObject, fallbackStatus: String): String {
    val output = root["output"] as? JsonObject
    return (root["error"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: ((root["error"] as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (output?.get("message") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (output?.get("code") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (root["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: fallbackStatus
}

/**
 * 解析异步视频任务轮询路径：
 * - [resultPath] 留空：沿用旧行为 `<resolvedPath>/<taskId>`；
 * - 含 `{id}` / `{task_id}` / `{taskId}` 占位：按模板替换为 `<taskId>`；
 * - 非空但不含占位符：在末尾拼接 `/<taskId>`。
 */
internal fun resolveVideoPollPath(
    resolvedPath: String,
    resultPath: String,
    taskId: String,
    model: String = ""
): String {
    val cleanId = taskId.trim()
    require(
        cleanId.isNotEmpty() &&
            cleanId != "." &&
            cleanId != ".." &&
            cleanId.none { it == '/' || it == '\\' || it == '?' || it == '#' || it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }
    ) { "非法的异步视频任务 ID" }
    val encodedId = java.net.URLEncoder.encode(cleanId, "UTF-8").replace("+", "%20")
    var tpl = resultPath.trim()
    if (tpl.isEmpty()) return "${resolvedPath.trimEnd('/')}/$encodedId"

    val modelPlaceholders = listOf("{model}", "{model_name}", "{modelName}")
    if (modelPlaceholders.any { tpl.contains(it) }) {
        val cleanModel = model.trim()
        require(cleanModel.isNotEmpty()) { "轮询路径模板包含 {model} 占位符，但未指定视频模型" }
        val encodedModel = java.net.URLEncoder.encode(cleanModel, "UTF-8").replace("+", "%20")
        for (mp in modelPlaceholders) {
            if (tpl.contains(mp)) tpl = tpl.replace(mp, encodedModel)
        }
    }

    var replacedId = false
    for (placeholder in listOf("{id}", "{task_id}", "{taskId}")) {
        if (tpl.contains(placeholder)) {
            tpl = tpl.replace(placeholder, encodedId)
            replacedId = true
        }
    }
    return if (replacedId) tpl else "${tpl.trimEnd('/')}/$encodedId"
}

/**
 * 解析模型返回的媒体下载链接（图片 / 视频）：
 * - 完整 http(s) URL 原样返回；
 * - 协议相对链接（`//host/path`）继承 [baseUrl] 的协议；
 * - 天翼 AI 开放平台（`*.teleai.com.cn`）返回的无域名带签名相对路径，自动补齐
 *   `/aipaas-file/lm/` 文件代理前缀（若路径本身已带 `aipaas-file/` 则避免重复拼接）；
 * - 其余供应商返回的相对路径按 [baseUrl] 标准 RFC 3986 解析；
 * - 非 HTTP scheme（如 `file://`、`ftp://`、`javascript:`）保持原样，交由下游安全校验拒绝。
 */
internal fun resolveMediaDownloadUrl(rawUrl: String, baseUrl: String): String {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return trimmed
    }
    val firstDelimiter = trimmed.indexOfAny(charArrayOf('/', '?', '#'))
    val colonIdx = trimmed.indexOf(':')
    if (colonIdx > 0 && (firstDelimiter < 0 || colonIdx < firstDelimiter)) {
        return trimmed
    }
    val base = baseUrl.trim().toHttpUrlOrNull() ?: return trimmed
    if (trimmed.startsWith("//")) {
        return "${base.scheme}:$trimmed"
    }
    val host = base.host
    if (host.equals("teleai.com.cn", ignoreCase = true) ||
        host.endsWith(".teleai.com.cn", ignoreCase = true)
    ) {
        val origin = base.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')
        val cleanPath = trimmed.trimStart('/')
        return if (cleanPath.startsWith("aipaas-file/", ignoreCase = true)) {
            "$origin/$cleanPath"
        } else {
            "$origin/aipaas-file/lm/$cleanPath"
        }
    }
    return base.resolve(trimmed)?.toString() ?: trimmed
}
