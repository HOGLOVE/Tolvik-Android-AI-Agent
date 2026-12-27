package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 口径①：Composer 只显示当前会话的待发送条。
 *
 * 队列本身仍是跨会话全量 FIFO（[ChatQueue.head] / `drain` 不变），这里只测「展示过滤」，
 * 防止再次出现「别的会话排队的条目挂在本会话输入框上方」。
 */
class ChatQueueVisibleTest {

    private fun msg(sessionId: Long, text: String) = QueuedMessage(sessionId, text)

    @Test
    fun `visible keeps only current session entries`() {
        val q = listOf(msg(1, "a"), msg(2, "b"), msg(1, "c"))
        assertEquals(listOf("a", "c"), ChatQueue.visible(q, 1).map { it.text })
        assertEquals(listOf("b"), ChatQueue.visible(q, 2).map { it.text })
    }

    @Test
    fun `visible returns empty when no session is open`() {
        val q = listOf(msg(1, "a"))
        assertTrue(ChatQueue.visible(q, null).isEmpty())
    }

    @Test
    fun `visible returns empty for session without queued items`() {
        val q = listOf(msg(1, "a"))
        assertTrue(ChatQueue.visible(q, 9).isEmpty())
    }

    @Test
    fun `visible does not mutate the source queue`() {
        val q = listOf(msg(1, "a"), msg(2, "b"))
        ChatQueue.visible(q, 1)
        assertEquals(2, q.size)
    }
}
