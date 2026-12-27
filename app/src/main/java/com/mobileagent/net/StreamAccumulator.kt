package com.mobileagent.net

import java.io.IOException

/**
 * 把流式响应里的 tool_calls 分片按 index 累积成完整的调用。
 * OpenAI 兼容服务常把 id/name/arguments 拆到多个 chunk 下发，必须拼接后才能执行。
 */
class StreamAccumulator {

    private data class Slot(
        var id: String = "",
        var name: String = "",
        val args: StringBuilder = StringBuilder()
    )

    private val slots = LinkedHashMap<Int, Slot>()
    private var totalArgsChars = 0

    fun onDelta(delta: StreamDelta) {
        delta.toolCalls?.forEach { tc ->
            val slot = slots[tc.index] ?: run {
                if (slots.size >= MAX_TOOL_SLOTS) {
                    throw IOException("Tool call slot count exceeds limit ($MAX_TOOL_SLOTS)")
                }
                Slot().also { slots[tc.index] = it }
            }
            tc.id?.takeIf { it.isNotBlank() }?.let { slot.id = it }
            tc.function?.name?.takeIf { it.isNotBlank() }?.let { slot.name = it }
            tc.function?.arguments?.let { chunk ->
                if (chunk.length > MAX_TOOL_ARGS_CHARS - totalArgsChars) {
                    throw IOException("Tool call arguments exceed ${MAX_TOOL_ARGS_CHARS / (1024 * 1024)} MiB limit")
                }
                slot.args.append(chunk)
                totalArgsChars += chunk.length
            }
        }
    }

    fun build(): List<WireToolCall> =
        slots.entries.sortedBy { it.key }.mapNotNull { (index, slot) ->
            if (slot.id.isBlank() && slot.name.isBlank()) {
                null
            } else {
                WireToolCall(
                    id = slot.id.ifBlank { "call_${slot.name}_$index" },
                    type = "function",
                    function = WireFunctionCall(
                        name = slot.name,
                        arguments = slot.args.toString()
                    )
                )
            }
        }

    fun reset() {
        slots.clear()
        totalArgsChars = 0
    }

    companion object {
        const val MAX_TOOL_ARGS_CHARS = 2 * 1024 * 1024
        const val MAX_TOOL_SLOTS = 256
    }
}
