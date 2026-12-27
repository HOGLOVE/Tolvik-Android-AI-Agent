package com.mobileagent.agent

import com.mobileagent.model.Attachment
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** 回灌给模型的一条历史消息，及其附带图片。 */
internal data class HistoryItem(
    val wire: WireMessage,
    val images: List<Attachment> = emptyList()
)

/**
 * 需要随本次请求发给模型的带图下标：只保留最后 [maxImages] 条。
 * 历史里每张截屏都回灌会让 token 失控，而操作界面时只有当前画面有意义。
 */
internal fun visionIndices(history: List<HistoryItem>, maxImages: Int): Set<Int> {
    if (maxImages <= 0) return emptySet()
    return history.indices
        .filter { history[it].images.isNotEmpty() }
        .takeLast(maxImages)
        .toSet()
}

/**
 * 成批淘汰的带图下标选择：避免每新增 1 张图就滑动淘汰 1 张旧图导致前缀缓存连续失效。
 * [batchDrop] <= 1 时退化为 [visionIndices]；超限时按 [batchDrop] 的整数倍从头部裁剪。
 */
internal fun batchVisionIndices(
    history: List<HistoryItem>,
    maxImages: Int,
    batchDrop: Int = 1
): Set<Int> {
    if (maxImages <= 0) return emptySet()
    if (batchDrop <= 1) return visionIndices(history, maxImages)
    val all = history.indices.filter { history[it].images.isNotEmpty() }
    if (all.size <= maxImages) return all.toSet()
    val overflow = all.size - maxImages
    val dropCount = ((overflow + batchDrop - 1) / batchDrop) * batchDrop
    return all.drop(dropCount).toSet()
}

/**
 * 合成一条 user 消息承载画面。OpenAI 规范里 tool 结果只允许文本，图片放进去
 * 会被部分服务端拒绝，因此图片单独作为一轮用户输入跟在工具结果之后。
 */
internal fun visionMessage(parts: List<JsonElement>): WireMessage = WireMessage(
    role = ROLE_USER,
    content = buildJsonArray {
        add(
            buildJsonObject {
                put("type", "text")
                put("text", "以下是设备上一步的截屏，请以图片为准判断当前界面。")
            }
        )
        parts.forEach { add(it) }
    }
)

/** 一张图片的内容片段（data URI）。 */
internal fun imagePart(dataUri: String): JsonElement = buildJsonObject {
    put("type", "image_url")
    putJsonObject("image_url") { put("url", dataUri) }
}
