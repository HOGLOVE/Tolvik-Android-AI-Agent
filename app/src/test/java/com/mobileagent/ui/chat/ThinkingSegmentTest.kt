package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 思考段状态位（[ChatUiState.thinkingStreaming] / [ChatUiState.thinkingMs]）的转移。
 *
 * 这组状态位决定思考卡片是铺开显示「思考中…」还是收成一行「思考了 X 秒」，
 * 所以每个转移都单独钉住，避免以后改动 ChatViewModel 时又让卡片卡在展开态。
 */
class ThinkingSegmentTest {

    @Test
    fun `startThinkingSegment 置为流式并清掉旧耗时`() {
        val before = ChatUiState(thinkingDraft = "先想一下", thinkingMs = 900L)
        val after = before.startThinkingSegment()
        assertTrue("新思考段应标记为流式中: ${after.thinkingStreaming}", after.thinkingStreaming)
        assertNull("新思考段的耗时必须清空: ${after.thinkingMs}", after.thinkingMs)
        assertEquals("起止状态位不应动草稿文本", "先想一下", after.thinkingDraft)
    }

    @Test
    fun `finishThinkingSegment 收束并记下耗时`() {
        val before = ChatUiState(thinkingDraft = "想了三段", thinkingStreaming = true, thinkingMs = null)
        val after = before.finishThinkingSegment(1500L)
        assertFalse("思考段已结束: ${after.thinkingStreaming}", after.thinkingStreaming)
        assertEquals("耗时按毫秒记下", 1500L, after.thinkingMs ?: -1L)
        assertEquals("结束不清草稿，界面还要能点开看内容", "想了三段", after.thinkingDraft)
    }

    @Test
    fun `finishThinkingSegment 无起点时耗时保持 null`() {
        val after = ChatUiState(thinkingDraft = "没记起点", thinkingStreaming = true)
            .finishThinkingSegment(null)
        assertFalse(after.thinkingStreaming)
        assertNull("没有可算的起点时不该编一个耗时: ${after.thinkingMs}", after.thinkingMs)
        assertEquals("没记起点", after.thinkingDraft)
    }

    @Test
    fun `连续 start finish start 回到流式且毫秒清空`() {
        // 第一段：想过 800ms 收束
        val first = ChatUiState(thinkingDraft = "第一段").startThinkingSegment()
        val stopped = first.finishThinkingSegment(800L)
        assertEquals(800L, stopped.thinkingMs ?: -1L)
        assertFalse(stopped.thinkingStreaming)

        // 第二段：同一气泡内重新开一段，必须重新算流式、毫秒归零
        val second = stopped.startThinkingSegment()
        assertTrue("第二轮思考应重新标记为流式中", second.thinkingStreaming)
        assertNull("上一段的耗时不能带到新一段: ${second.thinkingMs}", second.thinkingMs)
        assertEquals("草稿文本由调用方累积，状态位不负责清空", "第一段", second.thinkingDraft)
    }
}