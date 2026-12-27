package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.STATUS_OK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.jsonPrimitive

class NativeToolTraceArchiveTest {
    private fun summary(goal: String = "继续完成 Tolvik 长上下文能力") = buildString {
        ContextCompressor.SUMMARY_SECTIONS.forEach { section ->
            append("## ").append(section).append('\n')
            append(if (section == "用户目标") goal else "保留已确认的关键事实与状态").append("\n\n")
        }
    }

    private fun trace(id: Long, query: String, reasoning: String? = "private reasoning") = MessageEntity(
        id = id,
        sessionId = 7,
        role = ROLE_ASSISTANT,
        content = "已完成联网检索：$query",
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = "deepseek-flash",
        status = STATUS_OK,
        createdAt = id,
        reasoningContent = reasoning,
        serverToolCallsJson = """[{"index":0,"calls":[{"id":"srv_$id","type":"deepseek_web_search","action":{"type":"search","queries":["$query"]},"signature":"opaque-secret-$id"}]}]""",
        annotationsJson = """[{"type":"url_citation","url_citation":{"url":"https://example.com/$id","title":"Source $id"}}]"""
    )

    @Test
    fun `archive keeps exact native server trace across rolling summaries`() {
        val first = NativeToolTraceArchive.attach(
            summary(), null, listOf(trace(10, "first query"))
        ) { ToolOutputPolicy.DEFAULT }
        val second = NativeToolTraceArchive.attach(
            summary("继续完成同一任务"), first, listOf(trace(20, "second query"))
        ) { ToolOutputPolicy.DEFAULT }

        assertTrue(NativeToolTraceArchive.visibleSummary(second).contains("## 用户目标"))
        assertTrue(ContextCompressor.validateSummary(second))
        assertFalse(NativeToolTraceArchive.visibleSummary(second).contains("TOLVIK_NATIVE_TOOL_TRACE"))
        val restored = NativeToolTraceArchive.restore(second, replayReasoning = true)
        assertEquals(listOf("assistant", "assistant"), restored.map { it.role })
        assertEquals("private reasoning", restored.first().reasoningContent)
        assertEquals("已完成联网检索：first query", restored.first().content?.jsonPrimitive?.content)
        val firstCalls = restored.first().serverToolCalls!!.toString()
        assertTrue(firstCalls.contains("opaque-secret-10"))
        assertTrue(restored.last().serverToolCalls.toString().contains("opaque-secret-20"))
        assertTrue(restored.first().annotations.toString().contains("https://example.com/10"))
    }

    @Test
    fun `archive deduplicates message ids and can omit reasoning on replay`() {
        val withDuplicate = NativeToolTraceArchive.attach(
            summary(), null, listOf(trace(11, "same"), trace(11, "same"))
        ) { ToolOutputPolicy.DEFAULT }
        val restored = NativeToolTraceArchive.restore(withDuplicate, replayReasoning = false)
        assertEquals(1, restored.size)
        assertNull(restored.single().reasoningContent)
        assertTrue(restored.single().serverToolCalls.toString().contains("opaque-secret-11"))
    }

    @Test
    fun `summary prompt sees native tool action but not opaque signature or archive payload`() {
        val archived = NativeToolTraceArchive.attach(
            summary(), null, listOf(trace(12, "Tolvik official docs"))
        ) { ToolOutputPolicy.DEFAULT }
        val prompt = ContextCompressor.buildPrompt(
            previousSummary = archived,
            newMessages = listOf(trace(13, "new query"))
        )
        assertTrue(prompt.contains("Tolvik official docs"))
        assertTrue(prompt.contains("new query"))
        assertFalse(prompt.contains("opaque-secret"))
        assertFalse(prompt.contains("TOLVIK_NATIVE_TOOL_TRACE_ARCHIVE"))
    }

    @Test
    fun `structured summary transcript records native calls without exposing signatures`() {
        val text = ContextCompressor.structuredCallText(trace(14, "latest docs"))
        assertTrue(text.contains("deepseek_web_search"))
        assertTrue(text.contains("latest docs"))
        assertFalse(text.contains("opaque-secret-14"))
    }
    @Test
    fun `archive cost is included in the remaining context allocation`() {
        val archived = NativeToolTraceArchive.attach(
            summary(), null, listOf(trace(15, "budgeted query"))
        ) { ToolOutputPolicy.DEFAULT }
        val cost = NativeToolTraceArchive.estimatedChars(archived, replayReasoning = false)
        assertTrue(cost > 0)
        assertEquals(cost, NativeToolTraceArchive.estimatedChars(archived, replayReasoning = false))
        assertTrue(NativeToolTraceArchive.estimatedChars(archived, replayReasoning = true) > cost)
    }

    @Test
    fun `history budget counts native trace and citation payloads`() {
        val message = trace(16, "budget query")
        val expectedMinimum = message.content.length + message.serverToolCallsJson!!.length + message.annotationsJson!!.length
        assertTrue(wireCharCount(message) >= expectedMinimum)
    }

}
