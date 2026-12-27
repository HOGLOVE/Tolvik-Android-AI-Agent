package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.net.WireMessage
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Exact server-side tool traces cannot be rewritten by an LLM summary. Keep them in a compact,
 * opaque envelope inside the existing contextSummary column, then restore them as assistant
 * protocol messages when building the next request. This avoids a Room migration while keeping
 * the provider-neutral message DTO intact.
 */
internal object NativeToolTraceArchive {
    private const val PREFIX = "<!--TOLVIK_NATIVE_TOOL_TRACE_ARCHIVE_V1:"
    private const val SUFFIX = "-->"
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = false
    }

    @Serializable
    private data class Entry(
        val messageId: Long,
        val wireMessage: WireMessage
    )

    fun visibleSummary(summary: String?): String =
        // 1.23.118：水位注释块与归档块同属「给程序读」的元数据，进系统提示词前必须剥离。
        stripHistoryDegradeWatermark(stripArchive(summary.orEmpty())).trim()

    fun attach(
        summary: String,
        previousSummary: String?,
        newlySummarized: List<MessageEntity>,
        outputPolicyFor: (String?) -> ToolOutputPolicy
    ): String {
        val existing = decode(previousSummary)
        val added = newlySummarized.asSequence()
            .filter { it.role == "assistant" && !it.serverToolCallsJson.isNullOrBlank() }
            .mapNotNull { message ->
                val wireMessage = message.toWireMessage(
                    replayReasoning = true,
                    outputPolicy = outputPolicyFor(message.name)
                )
                wireMessage.serverToolCalls?.let { Entry(message.id, wireMessage) }
            }
            .toList()
        val merged = (existing + added)
            .distinctBy { it.messageId }
            .sortedBy { it.messageId }
        val visible = visibleSummary(summary)
        if (merged.isEmpty()) return visible
        val encodedJson = json.encodeToString(ListSerializer(Entry.serializer()), merged)
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(encodedJson.toByteArray(Charsets.UTF_8))
        return "$visible\n$PREFIX$encoded$SUFFIX"
    }

    fun restore(summary: String?, replayReasoning: Boolean): List<WireMessage> =
        decode(summary).map { entry ->
            if (replayReasoning) entry.wireMessage
            else entry.wireMessage.copy(reasoningContent = null)
        }

    /**
     * 摘要提示词用的归档轨迹可读行（1.23.32 补齐 1.23.31 补丁说明承诺的行为）：
     * 保留工具类型/动作/查询词/URL 等可读上下文，剥离 signature / authorization /
     * api_key 等不透明认证字段——这些只用于协议回传，不应进入摘要模型提示词。
     */
    fun readableActions(summary: String?): String {
        val entries = decode(summary)
        if (entries.isEmpty()) return ""
        return entries.joinToString("\n") { entry ->
            val calls = entry.wireMessage.serverToolCalls ?: return@joinToString ""
            "[服务端原生工具调用(归档)\n${redactOpaqueFields(calls)}\n]"
        }.trim()
    }

    private fun redactOpaqueFields(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.entries
            .filterNot { (key, _) -> key.equals("signature", true) || key.equals("authorization", true) || key.equals("api_key", true) }
            .associate { (key, value) -> key to redactOpaqueFields(value) })
        is JsonArray -> JsonArray(element.map(::redactOpaqueFields))
        else -> element
    }

    /** Approximate serialized character cost so normal history receives only the remaining budget. */
    fun estimatedChars(summary: String?, replayReasoning: Boolean): Int =
        restore(summary, replayReasoning).sumOf { message ->
            json.encodeToString(WireMessage.serializer(), message).length
        }

    private fun decode(summary: String?): List<Entry> {
        val raw = summary ?: return emptyList()
        val start = raw.lastIndexOf(PREFIX)
        if (start < 0) return emptyList()
        val valueStart = start + PREFIX.length
        val end = raw.indexOf(SUFFIX, valueStart)
        if (end < 0) return emptyList()
        val bytes = runCatching { Base64.getUrlDecoder().decode(raw.substring(valueStart, end)) }
            .getOrNull() ?: return emptyList()
        val decoded = runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(Entry.serializer()), decoded)
        }.getOrDefault(emptyList())
    }

    private fun stripArchive(summary: String): String {
        var result = summary
        while (true) {
            val start = result.lastIndexOf(PREFIX)
            if (start < 0) return result
            val end = result.indexOf(SUFFIX, start + PREFIX.length)
            if (end < 0) return result.substring(0, start).trimEnd()
            result = result.removeRange(start, end + SUFFIX.length)
        }
    }
}
