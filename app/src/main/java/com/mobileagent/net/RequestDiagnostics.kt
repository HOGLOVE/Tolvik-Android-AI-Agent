package com.mobileagent.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 不包含正文、Key、Authorization 或附件内容的请求快照，用于同任务 A/B 对照。 */
data class SanitizedRequestSnapshot(
    val model: String,
    val reasoningEffort: String?,
    val temperature: Double?,
    val maxTokens: Int?,
    val hasTools: Boolean,
    val toolCount: Int,
    val toolNames: List<String>,
    val stream: Boolean,
    val messageCount: Int,
    val estimatedInputChars: Int,
    val estimatedInputTokens: Int
) {
    fun render(): String = buildString {
        append("model=").append(model)
        append(" reasoning_effort=").append(reasoningEffort ?: "<omitted>")
        append(" temperature=").append(temperature ?: "<omitted>")
        append(" max_tokens=").append(maxTokens ?: "<server-default>")
        append(" tools=").append(hasTools).append('/').append(toolCount)
        if (toolNames.isNotEmpty()) append(" tool_names=").append(toolNames.joinToString(","))
        append(" stream=").append(stream)
        append(" messages=").append(messageCount)
        append(" input_chars≈").append(estimatedInputChars)
        append(" input_tokens≈").append(estimatedInputTokens)
    }
}

fun ChatRequest.sanitizedSnapshot(): SanitizedRequestSnapshot {
    var chars = 0
    messages.forEach { message ->
        chars += estimateWireContentChars(message.content)
        chars += message.reasoningContent?.length ?: 0
        chars += message.reasoning?.length ?: 0
        chars += message.toolCalls.orEmpty().sumOf { it.function.name.length + it.function.arguments.length }
    }
    val toolNames = tools.orEmpty().mapNotNull { it.function?.name ?: it.type.takeIf { type -> type != "function" } }
    val schemaChars = tools.orEmpty().sumOf { tool ->
        tool.function?.let { it.description.length + it.parameters.toString().length } ?: tool.type.length
    }
    chars += schemaChars
    return SanitizedRequestSnapshot(
        model = model,
        reasoningEffort = reasoningEffort,
        temperature = temperature,
        maxTokens = maxTokens,
        hasTools = !tools.isNullOrEmpty(),
        toolCount = tools?.size ?: 0,
        toolNames = toolNames,
        stream = stream,
        messageCount = messages.size,
        estimatedInputChars = chars,
        // 1.23.111 系数校准：与 RequestBudget.estimateInputTokensFromChars 同一口径
        // （2.5 字符/token，整数 5/2 向上取整）。net 包不反向依赖 agent 包，
        // 故此处内联同一公式，改 RequestBudget 的系数时两处必须同步。
        estimatedInputTokens = estimateSnapshotInputTokens(chars)
    )
}

/** 与 [com.mobileagent.agent.RequestBudget.estimateInputTokensFromChars] 同口径：2.5 字符/token。 */
private fun estimateSnapshotInputTokens(chars: Int): Int {
    val safeChars = chars.coerceAtLeast(0).toLong()
    return ((safeChars * 2L + 4L) / 5L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/** 估算 WireMessage.content 的字符占用：多模态 image_url 按 2_560 占位计价，避免 base64 撑爆预算。 */
fun estimateWireContentChars(content: kotlinx.serialization.json.JsonElement?): Int = when (content) {
    null -> 0
    is JsonPrimitive -> content.contentOrNull?.length ?: 0
    is JsonArray -> content.sumOf { part ->
        val obj = part as? JsonObject
        when ((obj?.get("type") as? JsonPrimitive)?.contentOrNull) {
            "text" -> (obj?.get("text") as? JsonPrimitive)?.contentOrNull?.length ?: 0
            // 1.23.111 系数校准：占位 3072→2560 与分母 3.0→2.5 配套，
            // 保证每张图仍折算 1024 tokens（2560 ÷ 2.5），与 RequestBudget.IMAGE_TOKEN_ESTIMATE 一致。
            "image_url" -> 2_560
            else -> 256
        }
    }
    else -> content.toString().length
}
