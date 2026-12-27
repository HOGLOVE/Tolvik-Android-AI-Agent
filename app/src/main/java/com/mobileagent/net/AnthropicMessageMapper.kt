package com.mobileagent.net

import com.mobileagent.util.WireJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.Base64

/** Converts Tolvik's existing OpenAI-shaped wire messages into Anthropic Messages API payloads. */
internal object AnthropicMessageMapper {
    private val json = WireJson.parsing
    private val ephemeralCacheControl = buildJsonObject { put("type", "ephemeral") }
    private const val CONTEXT_BLOCK_PREFIX = "[系统上下文]\n"

    fun requestBody(
        request: ChatRequest,
        stream: Boolean,
        rawAssistantBlocks: Map<String, List<JsonObject>> = emptyMap(),
        enableCacheControl: Boolean = true,
        /** 仅在严格要求 user/assistant 严格交替的第三方中转报 400 后启用回退合并。 */
        mergeTrailingContextIntoUser: Boolean = false
    ): JsonObject {
        val leadingSystemParts = mutableListOf<String>()
        val pendingContextTexts = mutableListOf<String>()
        val messageObjects = mutableListOf<JsonObject>()
        var seenNonSystem = false
        var lastStableHistoryIndex = -1
        var dynamicContextUserIndex = -1

        fun appendUserMessage(parts: List<JsonObject>, hasDynamicContext: Boolean) {
            val normalizedParts = parts.ifEmpty {
                listOf(buildJsonObject { put("type", "text"); put("text", "") })
            }
            val prev = messageObjects.lastOrNull()
            if (prev != null && prev.string("role") == "user") {
                val merged = mutableListOf<JsonObject>()
                val prevBlocks = (prev["content"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
                // Anthropic 要求 tool_result 块位于同一条 user 消息的 text 块之前。
                val toolResults = prevBlocks.filter { it.string("type") == "tool_result" } +
                    normalizedParts.filter { it.string("type") == "tool_result" }
                val others = prevBlocks.filter { it.string("type") != "tool_result" } +
                    normalizedParts.filter { it.string("type") != "tool_result" }
                merged.addAll(toolResults)
                merged.addAll(others)
                messageObjects[messageObjects.lastIndex] = buildJsonObject {
                    put("role", "user")
                    put("content", JsonArray(merged))
                }
            } else {
                messageObjects.add(buildJsonObject {
                    put("role", "user")
                    put("content", JsonArray(normalizedParts))
                })
            }
            if (hasDynamicContext) {
                // 断点 4 先落在动态上下文块之前的最后一条历史消息上，确保本轮首条动态注入不影响旧历史命中。
                lastStableHistoryIndex = (messageObjects.size - 2).coerceAtLeast(lastStableHistoryIndex)
                dynamicContextUserIndex = messageObjects.lastIndex
            }
        }

        request.messages.forEach { message ->
            when (message.role.lowercase()) {
                "system", "developer" -> {
                    val text = message.content?.let(::textValue)?.takeIf { it.isNotBlank() }
                    if (text != null) {
                        if (!seenNonSystem) {
                            leadingSystemParts.add(text)
                        } else {
                            // 历史中间/尾部的 system 消息（记忆、任务锚点、技能）不再提升到顶层 system，
                            // 否则 position 0 会每轮变更，导致前缀缓存全部归零。
                            pendingContextTexts.add(text)
                        }
                    }
                }
                "assistant" -> {
                    if (pendingContextTexts.isNotEmpty()) {
                        val contextBlocks = pendingContextTexts.map { ctx ->
                            buildJsonObject {
                                put("type", "text")
                                put("text", CONTEXT_BLOCK_PREFIX + ctx)
                            }
                        }
                        pendingContextTexts.clear()
                        appendUserMessage(contextBlocks, hasDynamicContext = true)
                    }
                    seenNonSystem = true
                    messageObjects.add(assistantMessage(message, rawAssistantBlocks))
                }
                "tool" -> {
                    seenNonSystem = true
                    appendUserMessage(toolResultBlocks(message), hasDynamicContext = false)
                }
                else -> {
                    val hadPending = pendingContextTexts.isNotEmpty()
                    seenNonSystem = true
                    val userParts = buildList {
                        if (hadPending) {
                            pendingContextTexts.forEach { ctx ->
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", CONTEXT_BLOCK_PREFIX + ctx)
                                })
                            }
                            pendingContextTexts.clear()
                        }
                        addAll(message.content?.let(::contentParts).orEmpty())
                    }
                    appendUserMessage(userParts, hasDynamicContext = hadPending)
                }
            }
        }
        if (pendingContextTexts.isNotEmpty()) {
            val contextBlocks = pendingContextTexts.map { ctx ->
                buildJsonObject {
                    put("type", "text")
                    put("text", CONTEXT_BLOCK_PREFIX + ctx)
                }
            }
            pendingContextTexts.clear()
            if (mergeTrailingContextIntoUser) {
                appendUserMessage(contextBlocks, hasDynamicContext = true)
            } else {
                // 末尾 flush 的上下文（任务锚点/记忆/技能）默认独立成条：若合并进上一条 user 消息，
                // 会让 user_1 的 content 数组在第 2 轮被改写，已建立的前缀缓存整段失效。
                messageObjects.add(buildJsonObject {
                    put("role", "user")
                    put("content", JsonArray(contextBlocks))
                })
                lastStableHistoryIndex = (messageObjects.size - 2).coerceAtLeast(lastStableHistoryIndex)
                dynamicContextUserIndex = messageObjects.lastIndex
            }
        }

        // 多轮工具循环中（本轮动态上下文消息之后又追加了 assistant/tool_result）：
        // 断点 4 必须随工具轮推进到 messageObjects.size - 2，避免冻结在上一轮结尾。
        if (dynamicContextUserIndex >= 0 && messageObjects.size - 2 > dynamicContextUserIndex) {
            lastStableHistoryIndex = messageObjects.size - 2
        } else if (lastStableHistoryIndex < 0 && messageObjects.size >= 2) {
            // 若没有动态上下文，则默认把断点 4 放在最后一条用户消息之前的历史消息上。
            lastStableHistoryIndex = messageObjects.size - 2
        }

        // Anthropic 评估序：tools -> system -> messages，最多 4 个 cache_control 断点。
        var remainingBreakpoints = if (enableCacheControl) 4 else 0

        val sortedTools = request.tools.orEmpty()
            .filter { it.function != null }
            .sortedBy { it.function?.name ?: it.type }
        val toolsJson = if (sortedTools.isNotEmpty()) {
            buildJsonArray {
                sortedTools.forEachIndexed { idx, tool ->
                    val fn = tool.function ?: return@forEachIndexed
                    val attachCache = idx == sortedTools.lastIndex && remainingBreakpoints > 0
                    if (attachCache) remainingBreakpoints--
                    add(buildJsonObject {
                        put("name", fn.name)
                        if (fn.description.isNotBlank()) put("description", fn.description)
                        put("input_schema", fn.parameters)
                        if (attachCache) put("cache_control", ephemeralCacheControl)
                    })
                }
            }
        } else null

        val systemJson = if (leadingSystemParts.isNotEmpty()) {
            val markStaticIdx = 0
            val markLastIdx = if (leadingSystemParts.size > 1) leadingSystemParts.lastIndex else -1
            buildJsonArray {
                leadingSystemParts.forEachIndexed { idx, text ->
                    val shouldMark = remainingBreakpoints > 0 && (idx == markStaticIdx || idx == markLastIdx)
                    if (shouldMark) remainingBreakpoints--
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", text)
                        if (shouldMark) put("cache_control", ephemeralCacheControl)
                    })
                }
            }
        } else null

        if (remainingBreakpoints > 0 && lastStableHistoryIndex in messageObjects.indices) {
            val target = messageObjects[lastStableHistoryIndex]
            val marked = markLastCacheableBlock(target)
            if (marked != null) {
                messageObjects[lastStableHistoryIndex] = marked
                remainingBreakpoints--
            }
        }

        val model = request.model.trim()
        if (model.isBlank()) throw IOException("Claude 请求缺少模型名称")

        return buildJsonObject {
            put("model", model)
            put("max_tokens", request.maxTokens?.takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS)
            put("stream", stream)
            if (systemJson != null) put("system", systemJson)
            put("messages", JsonArray(messageObjects))
            if (toolsJson != null) put("tools", toolsJson)

            val effort = request.reasoningEffort?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            when {
                effort != null && isLegacyExtendedThinkingModel(model) -> {
                    val budget = legacyThinkingBudget(effort)
                    val maxTokens = (request.maxTokens?.takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS)
                        .coerceAtLeast(budget + MIN_ANSWER_TOKENS)
                    put("max_tokens", maxTokens)
                    put("thinking", buildJsonObject {
                        put("type", "enabled")
                        put("budget_tokens", budget)
                    })
                }
                effort != null && !model.contains("haiku-4-5", ignoreCase = true) -> {
                    put("thinking", buildJsonObject {
                        put("type", "adaptive")
                        put("display", "summarized")
                    })
                    put("output_config", buildJsonObject { put("effort", normalizeEffort(effort)) })
                }
                else -> {
                    when {
                        model.contains("sonnet-5-5", ignoreCase = true) ->
                            put("thinking", buildJsonObject { put("type", "between_tools") })
                        model.contains("opus-5-5", ignoreCase = true) -> Unit
                        model.contains("sonnet-5", ignoreCase = true) ||
                            model.contains("opus-5", ignoreCase = true) ||
                            model.contains("haiku-5-5", ignoreCase = true) ->
                            put("thinking", buildJsonObject { put("type", "disabled") })
                    }
                }
            }
            // API version 2026-10-21 rejects temperature/top_p/top_k for every Claude model.
        }
    }

    /**
     * 给目标消息最后一个可缓存的非 thinking、非空 content block 附加 cache_control。
     * 严禁改动带签名的 thinking 块，避免破坏 Anthropic 原字节签名校验。
     */
    private fun markLastCacheableBlock(message: JsonObject): JsonObject? {
        val blocks = (message["content"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.toMutableList()
            ?: return null
        val targetIdx = blocks.indexOfLast { block ->
            when (block.string("type")) {
                "thinking", "redacted_thinking" -> false
                "text" -> !block.string("text").isNullOrBlank()
                "tool_use", "tool_result", "image" -> true
                else -> false
            }
        }
        if (targetIdx < 0) return null
        val original = blocks[targetIdx]
        blocks[targetIdx] = buildJsonObject {
            original.forEach { (k, v) -> put(k, v) }
            put("cache_control", ephemeralCacheControl)
        }
        return buildJsonObject {
            message.forEach { (k, v) ->
                if (k == "content") put(k, JsonArray(blocks)) else put(k, v)
            }
        }
    }

    private fun assistantMessage(
        message: WireMessage,
        rawAssistantBlocks: Map<String, List<JsonObject>>
    ): JsonObject {
        val key = assistantKey(message.content, message.toolCalls.orEmpty())
        val cached = rawAssistantBlocks[key]
        if (!cached.isNullOrEmpty()) {
            return buildJsonObject {
                put("role", "assistant")
                put("content", JsonArray(cached))
            }
        }

        val content = buildJsonArray {
            message.content?.let { contentParts(it).forEach(::add) }
            message.toolCalls.orEmpty().forEach { call ->
                val input = if (call.function.arguments.isBlank()) {
                    JsonObject(emptyMap())
                } else {
                    runCatching { json.parseToJsonElement(call.function.arguments).jsonObject }
                        .getOrElse { throw IOException("Claude 工具参数不是有效 JSON 对象：${call.function.name}", it) }
                }
                add(buildJsonObject {
                    put("type", "tool_use")
                    put("id", call.id)
                    put("name", call.function.name)
                    put("input", input)
                })
            }
        }
        return buildJsonObject {
            put("role", "assistant")
            put("content", content)
        }
    }

    private fun toolResultBlocks(message: WireMessage): List<JsonObject> {
        val toolId = message.toolCallId?.takeIf { it.isNotBlank() }
            ?: throw IOException("Claude 工具结果缺少 tool_call_id")
        val resultText = message.content?.let(::textValue).orEmpty()
        return listOf(
            buildJsonObject {
                put("type", "tool_result")
                put("tool_use_id", toolId)
                put("content", resultText)
            }
        )
    }

    private fun contentParts(content: JsonElement): List<JsonObject> = when (content) {
        is JsonPrimitive -> {
            val text = content.contentOrNull.orEmpty()
            if (text.isEmpty()) emptyList() else listOf(buildJsonObject {
                put("type", "text")
                put("text", text)
            })
        }
        is JsonArray -> content.flatMap(::openAiPart)
        is JsonObject -> listOf(buildJsonObject {
            put("type", "text")
            put("text", content.toString())
        })
        JsonNull -> emptyList()
        else -> emptyList()
    }

    private fun openAiPart(part: JsonElement): List<JsonObject> {
        val obj = part as? JsonObject ?: return listOf(buildJsonObject {
            put("type", "text")
            put("text", part.toString())
        })
        return when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
            "text" -> {
                val text = (obj["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (text.isEmpty()) emptyList() else listOf(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                })
            }
            "image_url" -> {
                val urlValue = obj["image_url"]?.let { value ->
                    ((value as? JsonObject)?.get("url") as? JsonPrimitive)?.contentOrNull
                        ?: (value as? JsonPrimitive)?.contentOrNull
                }.orEmpty()
                listOf(imageBlock(urlValue))
            }
            "image" -> listOf(obj) // Already in Anthropic's image block form.
            else -> listOf(buildJsonObject {
                put("type", "text")
                put("text", obj.toString())
            })
        }
    }

    private fun imageBlock(url: String): JsonObject {
        val dataUri = DATA_URI.matchEntire(url)
        return if (dataUri != null) {
            val mediaType = dataUri.groupValues[1].lowercase()
            val data = dataUri.groupValues[2]
            if (mediaType !in SUPPORTED_IMAGE_TYPES) throw IOException("Claude 不支持该图片格式：$mediaType")
            val decoded = runCatching { Base64.getMimeDecoder().decode(data) }
                .getOrElse { throw IOException("图片附件的 Base64 数据无效", it) }
            val normalizedData = Base64.getEncoder().encodeToString(decoded)
            buildJsonObject {
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "base64")
                    put("media_type", mediaType)
                    put("data", normalizedData)
                })
            }
        } else if (url.startsWith("https://", ignoreCase = true)) {
            buildJsonObject {
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "url")
                    put("url", url)
                })
            }
        } else {
            throw IOException("Claude 图片输入只支持 HTTPS URL 或 image/* Base64 data URL")
        }
    }

    private fun textValue(value: JsonElement): String = when (value) {
        is JsonPrimitive -> value.contentOrNull.orEmpty()
        is JsonArray -> value.mapNotNull { part ->
            ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
        }.joinToString("\n")
        is JsonObject -> value.toString()
        JsonNull -> ""
        else -> value.toString()
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull

    internal fun assistantKey(content: JsonElement?, calls: List<WireToolCall>): String = buildString {
        append(content?.toString().orEmpty())
        append('\u0000')
        calls.forEach { call ->
            append(call.id).append('\u0000')
            append(call.function.name).append('\u0000')
            append(call.function.arguments).append('\u0001')
        }
    }

    private fun normalizeEffort(value: String): String = when (value) {
        "low", "medium", "high", "xhigh", "max" -> value
        else -> "medium"
    }

    private fun isLegacyExtendedThinkingModel(model: String): Boolean =
        model.contains("opus-4-5", ignoreCase = true) ||
            model.contains("sonnet-4-5", ignoreCase = true)

    private fun legacyThinkingBudget(effort: String): Int = when (normalizeEffort(effort)) {
        "low" -> 2_048
        "medium" -> 4_096
        "high" -> 6_144
        "xhigh" -> 8_192
        "max" -> 10_240
        else -> 4_096
    }

    private val DATA_URI = Regex("^data:(image/(?:jpeg|png|gif|webp));base64,(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SUPPORTED_IMAGE_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
    const val DEFAULT_MAX_TOKENS = 8192
    private const val MIN_ANSWER_TOKENS = 1024
}
