package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompressorTest {

    private fun message(id: Long, text: String, role: String = ROLE_USER) = MessageEntity(
        id = id,
        sessionId = 1,
        role = role,
        content = text,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id
    )

    @Test
    fun skipsWhenFewMessages() {
        val messages = (1L..5L).map { message(it, "x".repeat(5000)) }

        assertTrue(ContextCompressor.compressible(messages, null).isEmpty())
    }

    @Test
    fun skipsWhenBelowThreshold() {
        val messages = (1L..30L).map { message(it, "short") }

        assertTrue(ContextCompressor.compressible(messages, null).isEmpty())
    }

    @Test
    fun compressesOlderMessagesWhenOverThreshold() {
        // 40 条 × 2000 字符 = 80_000 > 阈值 40_000；保留最近 KEEP_RECENT(20) 条
        val messages = (1L..40L).map { message(it, "x".repeat(2000)) }

        val older = ContextCompressor.compressible(messages, null)

        assertEquals(20, older.size)
        assertEquals(1L, older.first().id)
        assertEquals(20L, older.last().id)
    }

    @Test
    fun skipsAlreadySummarizedMessages() {
        val messages = (1L..40L).map { message(it, "x".repeat(2000)) }

        // 前 18 条已被摘要覆盖，只剩 19、20 两条可压
        val older = ContextCompressor.compressible(messages, summaryUpToId = 18L)

        assertEquals(listOf(19L, 20L), older.map { it.id })
    }

    /** 阈值必须小于历史裁剪预算，否则裁剪先发生、压缩永不触发，等于跳过摘要直接丢历史。 */
    @Test
    fun thresholdIsBelowHistoryBudget() {
        assertTrue(
            "DEFAULT_THRESHOLD_CHARS 必须小于历史裁剪预算",
            ContextCompressor.DEFAULT_THRESHOLD_CHARS < 48_000
        )
    }

    @Test
    fun compressesWhenTokenThresholdReachedBelowCharThreshold() {
        // 30 条 × 500 汉字 = 15_000 字符（未到 40_000 字符阈值），但 ≈5_000 tokens > 1_000
        val messages = (1L..30L).map { message(it, "上".repeat(500)) }

        val older = ContextCompressor.compressible(
            messages, null, thresholdChars = 40_000, thresholdTokens = 1_000
        )

        assertEquals(10, older.size)
        assertEquals(1L, older.first().id)
    }

    @Test
    fun zeroTokenThresholdKeepsCharOnlyBehaviour() {
        val messages = (1L..30L).map { message(it, "上".repeat(500)) }

        assertTrue(
            ContextCompressor.compressible(
                messages, null, thresholdChars = 40_000, thresholdTokens = 0
            ).isEmpty()
        )
    }

    @Test
    fun buildPromptIncludesPreviousSummaryAndTranscript() {
        val prompt = ContextCompressor.buildPrompt(
            previousSummary = "用户在做 Android 项目",
            newMessages = listOf(message(1, "帮我改登录"), message(2, "好的", ROLE_ASSISTANT))
        )

        assertTrue(prompt.contains("用户在做 Android 项目"))
        assertTrue(prompt.contains("帮我改登录"))
        assertTrue(prompt.contains("助手: 好的"))
    }

    @Test
    fun buildPromptListsAllSectionsInOrder() {
        val prompt = ContextCompressor.buildPrompt(
            previousSummary = null,
            newMessages = listOf(message(1, "帮我改登录"))
        )

        assertEquals(7, ContextCompressor.SUMMARY_SECTIONS.size)
        var cursor = -1
        ContextCompressor.SUMMARY_SECTIONS.forEach { section ->
            val index = prompt.indexOf("## $section")
            assertTrue("缺小节标题：$section", index > cursor)
            cursor = index
        }
    }

    @Test
    fun buildPromptOmitsSummaryBlockWhenBlank() {
        val blank = ContextCompressor.buildPrompt(
            previousSummary = "   ",
            newMessages = listOf(message(1, "继续"))
        )

        assertFalse(blank.contains("【已有摘要】"))
        assertFalse(blank.contains("合并重写"))
    }
}
