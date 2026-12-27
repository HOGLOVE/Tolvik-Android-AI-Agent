package com.mobileagent.net

import com.mobileagent.util.WireJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException

/** Pure accumulator for Anthropic's named SSE events. Unknown future events are ignored. */
internal class AnthropicStreamAccumulator(
    private val json: Json = WireJson.parsing
) {
    companion object {
        internal const val REDACTED_THINKING_PLACEHOLDER = "（包含加密思考内容）"

        /**
         * 从回放用的 reasoning 文本中剥离加密思考块的 UI 占位提示，
         * 避免兼容代理在开启 replayReasoning 时把假文案发回模型。
         */
        internal fun stripRedactedThinkingPlaceholder(text: String?): String? {
            if (text.isNullOrBlank()) return null
            val cleaned = text.replace(REDACTED_THINKING_PLACEHOLDER, "").trim()
            return cleaned.takeIf { it.isNotBlank() }
        }
    }
    private data class Block(
        val index: Int,
        val type: String,
        val initial: JsonObject,
        val text: StringBuilder = StringBuilder(),
        val thinking: StringBuilder = StringBuilder(),
        val partialInput: StringBuilder = StringBuilder(),
        var id: String = "",
        var name: String = "",
        val signature: StringBuilder = StringBuilder(),
        var input: JsonElement? = null
    ) {
        fun toJson(): JsonObject = when (type) {
            "text" -> buildJsonObject {
                put("type", "text")
                put("text", text.toString())
            }
            "thinking" -> buildJsonObject {
                put("type", "thinking")
                put("thinking", thinking.toString())
                if (signature.isNotEmpty()) put("signature", signature.toString())
            }
            "tool_use" -> buildJsonObject {
                put("type", "tool_use")
                put("id", id)
                put("name", name)
                put("input", input ?: JsonObject(emptyMap()))
            }
            else -> initial
        }
    }

    private val blocks = sortedMapOf<Int, Block>()
    private val allText = StringBuilder()
    private val allThinking = StringBuilder()
    private var stopReason: String? = null
    private var inputTokens = 0
    private var cacheCreationTokens = 0
    private var cacheReadTokens = 0
    private var outputTokens = 0
    private var messageStopped = false
    val isMessageStopped: Boolean get() = messageStopped

    fun accept(eventName: String?, data: String): List<StreamEvent> {
        // 个别 Anthropic 兼容端点沿用 OpenAI 的流结束哨兵（1.23.15）：它不是 JSON，
        // 不跳过就会被下面当成坏数据抛 IOException，整条流失败。官方协议不发这一行。
        if (data.trim() == "[DONE]") return emptyList()
        val root = runCatching { json.parseToJsonElement(data) as? JsonObject }.getOrNull()
            ?: throw IOException("Claude 流式事件不是有效 JSON")
        val type = root.string("type") ?: eventName ?: return emptyList()
        if (type == "error") {
            val error = root["error"] as? JsonObject
            val message = error?.string("message") ?: error?.string("type") ?: "未提供错误原因"
            throw IOException("Claude 流式请求失败：$message")
        }

        return when (type) {
            "message_start" -> {
                ((root["message"] as? JsonObject)?.get("usage") as? JsonObject)?.let(::readUsage)
                emptyList()
            }
            "content_block_start" -> {
                val index = root.int("index") ?: return emptyList()
                val initial = root["content_block"] as? JsonObject ?: JsonObject(emptyMap())
                val blockType = initial.string("type") ?: "unknown"
                val block = Block(index, blockType, initial).apply {
                    id = initial.string("id").orEmpty()
                    name = initial.string("name").orEmpty()
                    initial.string("signature")?.takeIf { it.isNotEmpty() }?.let(signature::append)
                    input = initial["input"]
                    initial.string("text")?.let(text::append)
                    initial.string("thinking")?.let(thinking::append)
                }
                if (index !in blocks && blocks.size >= MAX_CONTENT_BLOCKS) {
                    throw IOException("Claude 流式响应内容块数量超过上限（$MAX_CONTENT_BLOCKS）")
                }
                blocks[index] = block
                val initialThinking = initial.string("thinking")?.takeIf { it.isNotEmpty() }
                when {
                    blockType == "thinking" && initialThinking != null -> {
                        allThinking.append(initialThinking)
                        listOf(StreamEvent.Reasoning(initialThinking))
                    }
                    // 加密思考块无明文，发一条轻量占位提示，避免用户误以为模型未思考。
                    blockType == "redacted_thinking" -> listOf(StreamEvent.Reasoning(REDACTED_THINKING_PLACEHOLDER))
                    else -> emptyList()
                }
            }
            "content_block_delta" -> contentDelta(root)
            "content_block_stop" -> emptyList()
            "message_delta" -> {
                (root["delta"] as? JsonObject)?.string("stop_reason")?.let { stopReason = it }
                (root["usage"] as? JsonObject)?.let(::readUsage)
                emptyList()
            }
            "message_stop" -> {
                messageStopped = true
                emptyList()
            }
            "ping" -> emptyList()
            else -> emptyList()
        }
    }

    private fun contentDelta(root: JsonObject): List<StreamEvent> {
        val index = root.int("index") ?: return emptyList()
        val block = blocks[index] ?: return emptyList()
        val delta = root["delta"] as? JsonObject ?: return emptyList()
        return when (delta.string("type")) {
            "text_delta" -> {
                val value = delta.string("text").orEmpty()
                if (value.isEmpty()) emptyList() else {
                    if (allText.length + value.length > MAX_STREAM_TEXT_CHARS) {
                        throw IOException("Claude 流式响应正文超过上限")
                    }
                    block.text.append(value)
                    allText.append(value)
                    listOf(StreamEvent.Content(value))
                }
            }
            "thinking_delta" -> {
                val value = delta.string("thinking").orEmpty()
                if (value.isEmpty()) emptyList() else {
                    if (allThinking.length + value.length > MAX_STREAM_TEXT_CHARS) {
                        throw IOException("Claude 流式响应思考内容超过上限")
                    }
                    block.thinking.append(value)
                    allThinking.append(value)
                    listOf(StreamEvent.Reasoning(value))
                }
            }
            "signature_delta" -> {
                val value = delta.string("signature").orEmpty()
                if (value.isNotEmpty()) {
                    if (block.signature.length + value.length > MAX_SIGNATURE_CHARS) {
                        throw IOException("Claude 流式签名体积超过上限")
                    }
                    block.signature.append(value)
                }
                emptyList()
            }
            "input_json_delta" -> {
                val chunk = delta.string("partial_json").orEmpty()
                if (block.partialInput.length + chunk.length > MAX_TOOL_INPUT_CHARS) {
                    throw IOException("Claude 工具 ${block.name} 输入参数超过上限（${MAX_TOOL_INPUT_CHARS / 1024} KB）")
                }
                block.partialInput.append(chunk)
                emptyList()
            }
            else -> emptyList()
        }
    }

    fun complete(): AnthropicCompleted {
        if (!messageStopped) throw IOException("Claude 流式响应未收到 message_stop，按不完整响应处理")
        val calls = blocks.values.filter { it.type == "tool_use" }.map { block ->
            val input = if (block.partialInput.isNotEmpty()) {
                runCatching { json.parseToJsonElement(block.partialInput.toString()).jsonObject }
                    .getOrElse { throw IOException("Claude 工具 ${block.name} 的输入 JSON 不完整", it) }
            } else {
                block.input ?: JsonObject(emptyMap())
            }
            val objectInput = input as? JsonObject
                ?: throw IOException("Claude 工具 ${block.name} 的 input 不是 JSON 对象")
            if (block.id.isBlank() || block.name.isBlank()) throw IOException("Claude 工具调用缺少 id 或 name")
            // 同步回写解析好的 input，避免后续 blocks.values.map { it.toJson() } 序列化成空对象 {}。
            block.input = objectInput
            WireToolCall(
                id = block.id,
                function = WireFunctionCall(block.name, objectInput.toString())
            )
        }
        val contentBlocks = blocks.values.map { it.toJson() }
        val usage = WireUsage(
            // Tolvik stores promptTokens as the full input total (cached tokens are included).
            promptTokens = inputTokens + cacheCreationTokens + cacheReadTokens,
            completionTokens = outputTokens,
            promptCacheHitTokens = cacheReadTokens,
            cacheCreationTokens = cacheCreationTokens
        )
        val finish = when (stopReason) {
            "tool_use" -> "tool_calls"
            else -> stopReason
        }
        return AnthropicCompleted(
            content = allText.toString().ifBlank { if (calls.isEmpty()) allThinking.toString() else "" },
            toolCalls = calls,
            finishReason = finish,
            usage = usage,
            rawContentBlocks = contentBlocks
        )
    }

    private fun readUsage(value: JsonObject) {
        value.int("input_tokens")?.let { inputTokens = it }
        value.int("cache_creation_input_tokens")?.let { cacheCreationTokens = it }
        value.int("cache_read_input_tokens")?.let { cacheReadTokens = it }
        value.int("output_tokens")?.let { outputTokens = it }
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(name: String): Int? =
        (this[name] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
}

internal data class AnthropicCompleted(
    val content: String,
    val toolCalls: List<WireToolCall>,
    val finishReason: String?,
    val usage: WireUsage,
    val rawContentBlocks: List<JsonObject>
)

private const val MAX_TOOL_INPUT_CHARS = 2 * 1024 * 1024
        private const val MAX_CONTENT_BLOCKS = 256
        private const val MAX_STREAM_TEXT_CHARS = 8 * 1024 * 1024
        private const val MAX_SIGNATURE_CHARS = 1024 * 1024
