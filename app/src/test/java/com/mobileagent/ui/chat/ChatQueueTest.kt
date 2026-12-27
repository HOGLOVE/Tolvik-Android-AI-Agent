package com.mobileagent.ui.chat

import com.mobileagent.model.Attachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatQueueTest {

    private fun msg(sessionId: Long, text: String) = QueuedMessage(sessionId, text)

    @Test
    fun `head returns null for empty queue`() {
        assertNull(ChatQueue.head(emptyList()))
    }

    @Test
    fun `append keeps FIFO order`() {
        var q = emptyList<QueuedMessage>()
        q = ChatQueue.append(q, msg(1, "a"))
        q = ChatQueue.append(q, msg(1, "b"))
        q = ChatQueue.append(q, msg(2, "c"))
        assertEquals(listOf("a", "b", "c"), q.map { it.text })
        assertEquals("a", ChatQueue.head(q)?.text)
    }

    @Test
    fun `dropHead removes only the first entry`() {
        val q = listOf(msg(1, "a"), msg(1, "b"))
        assertEquals(listOf("b"), ChatQueue.dropHead(q).map { it.text })
    }

    @Test
    fun `dropHead on empty queue stays empty`() {
        assertTrue(ChatQueue.dropHead(emptyList()).isEmpty())
    }

    @Test
    fun `removeAt removes the requested index`() {
        val q = listOf(msg(1, "a"), msg(1, "b"), msg(1, "c"))
        assertEquals(listOf("a", "c"), ChatQueue.removeAt(q, 1).map { it.text })
    }

    @Test
    fun `removeAt ignores out of range index`() {
        val q = listOf(msg(1, "a"))
        assertEquals(q, ChatQueue.removeAt(q, 5))
        assertEquals(q, ChatQueue.removeAt(q, -1))
    }

    @Test
    fun `removeAt to empty makes shouldDrain false`() {
        var q = listOf(msg(1, "a"))
        q = ChatQueue.removeAt(q, 0)
        assertFalse(ChatQueue.shouldDrain(q))
    }

    @Test
    fun `needsSessionSwitch is false when head belongs to current session`() {
        val q = listOf(msg(7, "a"))
        assertFalse(ChatQueue.needsSessionSwitch(q, 7))
    }

    @Test
    fun `needsSessionSwitch is true when head belongs to another session`() {
        val q = listOf(msg(7, "a"))
        assertTrue(ChatQueue.needsSessionSwitch(q, 9))
    }

    @Test
    fun `needsSessionSwitch is false for empty queue`() {
        assertFalse(ChatQueue.needsSessionSwitch(emptyList(), null))
    }

    @Test
    fun `shouldDrain is true only when queue is non-empty`() {
        assertFalse(ChatQueue.shouldDrain(emptyList()))
        assertTrue(ChatQueue.shouldDrain(listOf(msg(1, "a"))))
    }

    @Test
    fun `queued message freezes attachments and quote snapshot`() {
        val attachments = listOf(
            Attachment(path = "/a.png", name = "a.png", mime = "image/png", kind = Attachment.KIND_IMAGE)
        )
        val quoted = QuotedMessage(id = 3, role = "assistant", summary = "hello")
        val q = QueuedMessage(sessionId = 1, text = "next", attachments = attachments, quoted = quoted)
        // 快照是 data class，字段值在入队那一刻定死，外部改动不影响队列条目
        assertEquals(attachments, q.attachments)
        assertEquals(quoted, q.quoted)
        assertEquals("next", q.text)
    }

    // ---- 排队续发不能回读输入框（回归：纯文本排队消息曾静默丢失） ----

    @Test
    fun `buildSendPayload carries text from the queue entry not from the input box`() {
        val payload = buildSendPayload(42L, "  排队的一句话  ", emptyList(), null)
        assertEquals(42L, payload.sessionId)
        assertEquals("排队的一句话", payload.typedText)
        assertEquals("排队的一句话", payload.text)
        assertEquals(42L, payload.sessionId)
        assertFalse(payload.isEmpty())
    }

    @Test
    fun `buildSendPayload keeps attachments from the queue entry`() {
        val attachments = listOf(
            Attachment(path = "/b.jpg", name = "b.jpg", mime = "image/jpeg", kind = Attachment.KIND_IMAGE)
        )
        val payload = buildSendPayload(1L, "", attachments, null)
        assertEquals(attachments, payload.attachments)
        // 只有附件没有正文也算有效消息
        assertFalse(payload.isEmpty())
    }

    @Test
    fun `buildSendPayload injects quote prefix into text but keeps typedText clean`() {
        val quoted = QuotedMessage(id = 9, role = "assistant", summary = "原回答")
        val payload = buildSendPayload(1L, "追问", emptyList(), quoted)
        assertEquals("追问", payload.typedText)
        assertTrue(payload.text.contains("追问"))
        assertTrue(payload.text.length > payload.typedText.length)
        assertEquals(quoted, payload.quoted)
    }

    @Test
    fun `buildSendPayload treats blank text without attachments as empty`() {
        assertTrue(buildSendPayload(1L, "   ", emptyList(), null).isEmpty())
    }

    @Test
    fun `two queued payloads do not share text`() {
        val first = buildSendPayload(1L, "first", emptyList(), null)
        val second = buildSendPayload(1L, "second", emptyList(), null)
        assertEquals("first", first.text)
        assertEquals("second", second.text)
    }

    @Test
    fun `canSend is false when api key missing`() {
        assertFalse(ChatQueue.canSend(false))
        assertTrue(ChatQueue.canSend(true))
    }

    @Test
    fun `head is kept when sending is not allowed so it can retry later`() {
        // 未配 Key 时 launchDispatch 会提前 return 且不 dropHead：
        // 用纯逻辑复现「队列原样保留」
        val q = listOf(msg(1, "a"), msg(1, "b"))
        val stillQueued = if (ChatQueue.canSend(false)) ChatQueue.dropHead(q) else q
        assertEquals(2, stillQueued.size)
        assertEquals("a", ChatQueue.head(stillQueued)?.text)
    }

    @Test
    fun `head is dropped only when sending is allowed`() {
        val q = listOf(msg(1, "a"), msg(1, "b"))
        val after = if (ChatQueue.canSend(true)) ChatQueue.dropHead(q) else q
        assertEquals(listOf("b"), after.map { it.text })
    }

    // ---- 按会话续发（回归：续发曾取全局队首，会话 A 的任务会把会话 B 的排队消息发出去） ----

    @Test
    fun `headFor picks the first entry of the same session and ignores others ahead`() {
        // 全局队首属于会话 1，续发会话 2 时必须跳过它
        val q = listOf(msg(1, "a"), msg(2, "b"), msg(2, "c"), msg(1, "d"))
        assertEquals("b", ChatQueue.headFor(q, 2)?.text)
        assertEquals("a", ChatQueue.headFor(q, 1)?.text)
        // 不影响全局队首本身（head 签名未变）
        assertEquals("a", ChatQueue.head(q)?.text)
    }

    @Test
    fun `headFor returns null when no entry matches the session`() {
        val q = listOf(msg(1, "a"), msg(1, "b"))
        assertNull(ChatQueue.headFor(q, 2))
        assertNull(ChatQueue.headFor(emptyList(), 1))
    }

    @Test
    fun `dropItem removes the requested entry and keeps the rest in order`() {
        val q = listOf(msg(1, "a"), msg(2, "b"), msg(1, "c"), msg(2, "d"))
        val target = q[1]
        val after = ChatQueue.dropItem(q, target)
        assertEquals(listOf("a", "c", "d"), after.map { it.text })
        assertEquals(listOf(1L, 1L, 2L), after.map { it.sessionId })
        // 只移除一条，其余条目数量正确
        assertEquals(3, after.size)
    }

    @Test
    fun `dropItem keeps the queue untouched when the entry is absent`() {
        val q = listOf(msg(1, "a"), msg(1, "b"))
        val absent = msg(9, "zzz")
        assertEquals(q, ChatQueue.dropItem(q, absent))
        assertTrue(ChatQueue.dropItem(emptyList(), absent).isEmpty())
    }
}
