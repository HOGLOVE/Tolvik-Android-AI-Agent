package com.mobileagent.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
/** 图像生成结果：包含已下载的原始字节以及（可选）上游公开图片链接。 */
class GeneratedImageResult(
    val bytes: ByteArray,
    val sourceUrl: String? = null
)

/** 图像生成扩展选项。 */
data class ImageGenerationOptions(
    val ratio: String = "",
    val negativePrompt: String = "",
    val imageUrls: List<String> = emptyList(),
    val seed: Long? = null,
    val watermark: Boolean? = null,
    val promptExtend: Boolean? = null
)

/** 图像生成协议形态。 */
internal enum class ImageProtocol {
    OPENAI_COMPAT,
    AGNES_IMAGE,
    DASHSCOPE_NATIVE
}

/** 通过文件头魔数识别出的图片格式。 */
internal data class DetectedImageFormat(
    val extension: String,
    val mime: String
)

internal fun detectImageFormat(bytes: ByteArray): DetectedImageFormat {
    if (bytes.size >= 4 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte()
    ) {
        return DetectedImageFormat("png", "image/png")
    }
    if (bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte()
    ) {
        return DetectedImageFormat("jpg", "image/jpeg")
    }
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte()
    ) {
        return DetectedImageFormat("webp", "image/webp")
    }
    if (bytes.size >= 6 &&
        bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte()
    ) {
        return DetectedImageFormat("gif", "image/gif")
    }
    return DetectedImageFormat("png", "image/png")
}

internal fun detectImageProtocol(path: String, model: String = ""): ImageProtocol {
    val lowerPath = path.trim().lowercase(java.util.Locale.ROOT)
    if (lowerPath.contains("image-synthesis") ||
        lowerPath.contains("multimodal-generation") ||
        lowerPath.contains("text2image")
    ) {
        return ImageProtocol.DASHSCOPE_NATIVE
    }
    val lowerModel = model.trim().lowercase(java.util.Locale.ROOT)
    if (lowerModel.startsWith("agnes-image")) {
        return ImageProtocol.AGNES_IMAGE
    }
    return ImageProtocol.OPENAI_COMPAT
}

internal fun buildImageSubmitPayload(
    protocol: ImageProtocol,
    prompt: String,
    model: String,
    size: String,
    options: ImageGenerationOptions = ImageGenerationOptions(),
    path: String = "/images/generations",
    useAgnesTopLevelImage: Boolean = false
): JsonObject {
    val refs = options.imageUrls.map { it.trim() }.filter { it.isNotBlank() }
    return when (protocol) {
        ImageProtocol.OPENAI_COMPAT -> buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            put("n", 1)
            if (size.isNotBlank()) put("size", size)
            if (options.ratio.isNotBlank()) put("aspect_ratio", options.ratio)
            if (options.negativePrompt.isNotBlank()) put("negative_prompt", options.negativePrompt)
            if (options.seed != null) put("seed", options.seed)
            if (options.watermark != null) put("watermark", options.watermark)
            if (options.promptExtend != null) put("prompt_extend", options.promptExtend)
            if (refs.size == 1) {
                put("image", refs.first())
            } else if (refs.size > 1) {
                putJsonArray("image") { refs.forEach { add(JsonPrimitive(it)) } }
            }
        }
        ImageProtocol.AGNES_IMAGE -> buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            if (size.isNotBlank()) put("size", size)
            if (options.ratio.isNotBlank()) put("ratio", options.ratio)
            if (options.negativePrompt.isNotBlank()) put("negative_prompt", options.negativePrompt)
            if (options.seed != null) put("seed", options.seed)
            if (useAgnesTopLevelImage && refs.isNotEmpty()) {
                putJsonArray("image") { refs.forEach { add(JsonPrimitive(it)) } }
            }
            putJsonObject("extra_body") {
                put("response_format", "url")
                if (!useAgnesTopLevelImage && refs.isNotEmpty()) {
                    putJsonArray("image") { refs.forEach { add(JsonPrimitive(it)) } }
                }
            }
        }
        ImageProtocol.DASHSCOPE_NATIVE -> {
            val isMultimodal = path.trim().lowercase(java.util.Locale.ROOT).contains("multimodal-generation")
            val normalizedSize = normalizeDashScopeVideoSize(size)
            buildJsonObject {
                put("model", model)
                putJsonObject("input") {
                    if (isMultimodal) {
                        putJsonArray("messages") {
                            add(buildJsonObject {
                                put("role", "user")
                                putJsonArray("content") {
                                    refs.forEach { ref ->
                                        add(buildJsonObject { put("image", ref) })
                                    }
                                    add(buildJsonObject { put("text", prompt) })
                                }
                            })
                        }
                    } else {
                        put("prompt", prompt)
                        if (options.negativePrompt.isNotBlank()) put("negative_prompt", options.negativePrompt)
                        if (refs.isNotEmpty()) {
                            putJsonArray("images") { refs.forEach { add(JsonPrimitive(it)) } }
                        }
                    }
                }
                putJsonObject("parameters") {
                    if (normalizedSize.isNotBlank()) put("size", normalizedSize)
                    put("n", 1)
                    if (isMultimodal && options.negativePrompt.isNotBlank()) put("negative_prompt", options.negativePrompt)
                    if (options.seed != null) put("seed", options.seed)
                    if (options.watermark != null) put("watermark", options.watermark)
                    if (options.promptExtend != null) put("prompt_extend", options.promptExtend)
                }
            }
        }
    }
}

internal data class ExtractedImagePayload(
    val b64Json: String? = null,
    val url: String? = null,
    val taskId: String? = null
)

internal fun extractImagePayloadFields(root: JsonObject): ExtractedImagePayload {
    // 1. OpenAI / Agnes / Seedream: data[0].b64_json / data[0].url
    val dataFirst = (root["data"] as? JsonArray)?.firstOrNull() as? JsonObject
    if (dataFirst != null) {
        val b64 = (dataFirst["b64_json"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val url = (dataFirst["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (dataFirst["image"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        if (b64 != null || url != null) {
            return ExtractedImagePayload(b64Json = b64, url = url)
        }
    }
    // 2. DashScope output.results[0] / output.choices[0].message.content[].image / output.task_id
    val output = root["output"] as? JsonObject
    if (output != null) {
        val resultFirst = (output["results"] as? JsonArray)?.firstOrNull() as? JsonObject
        if (resultFirst != null) {
            val b64 = (resultFirst["b64_json"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val url = (resultFirst["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: (resultFirst["image"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            if (b64 != null || url != null) {
                return ExtractedImagePayload(b64Json = b64, url = url)
            }
        }
        val choiceFirst = (output["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val msgContent = (choiceFirst?.get("message") as? JsonObject)?.get("content") as? JsonArray
        if (msgContent != null) {
            for (el in msgContent) {
                val item = el as? JsonObject ?: continue
                val url = (item["image"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: (item["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                if (url != null) {
                    return ExtractedImagePayload(url = url)
                }
            }
        }
        val taskId = (output["task_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        if (taskId != null) {
            return ExtractedImagePayload(taskId = taskId)
        }
    }
    // 3. Top-level fallback
    val topB64 = (root["b64_json"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val topUrl = (root["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (root["image"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val topTaskId = (root["task_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    return ExtractedImagePayload(b64Json = topB64, url = topUrl, taskId = topTaskId)
}

