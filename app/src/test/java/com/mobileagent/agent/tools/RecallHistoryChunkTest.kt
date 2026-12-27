package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.mobileagent.agent.InMemoryChatStore
import com.mobileagent.agent.ToolOutputClipMode
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.STATUS_OK
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class RecallHistoryChunkTest {

    @Test
    fun `chunk returns bounded slice and next offset`() {
        val source = "0123456789"
        val first = chunkHistoryContent(source, offset = 0, maxChars = 4)

        assertEquals("0123", first?.text)
        assertEquals(0, first?.start)
        assertEquals(4, first?.end)
        assertEquals(10, first?.total)
        assertEquals(4, first?.nextOffset)

        val second = chunkHistoryContent(source, offset = first!!.nextOffset!!, maxChars = 4)
        assertEquals("4567", second?.text)
        assertEquals(8, second?.nextOffset)

        val last = chunkHistoryContent(source, offset = second!!.nextOffset!!, maxChars = 4)
        assertEquals("89", last?.text)
        assertNull(last?.nextOffset)
    }

    @Test
    fun `chunk accepts exact end and empty content`() {
        assertEquals("", chunkHistoryContent("", 0, 10)?.text)
        assertEquals("tail", chunkHistoryContent("tail", 0, 4)?.text)
        assertNull(chunkHistoryContent("tail", 5, 4))
    }

    @Test
    fun `chunk does not split surrogate pairs`() {
        val source = "A😀BC"
        val first = chunkHistoryContent(source, offset = 0, maxChars = 2)
        assertEquals("A😀", first?.text)
        assertEquals(3, first?.nextOffset)
        assertTrue(first!!.text.isNotEmpty())
        assertNull(chunkHistoryContent(source, offset = 2, maxChars = 2))
    }

    @Test
    fun `chunk rejects invalid ranges`() {
        assertNull(chunkHistoryContent("abc", -1, 2))
        assertNull(chunkHistoryContent("abc", 0, 0))
        assertNull(chunkHistoryContent("abc", 4, 2))
    }
    @Test
    fun `recall tool retrieves original message in bounded chunks`() = runBlocking {
        val store = InMemoryChatStore()
        val original = "关键结果" + "x".repeat(7_000)
        store.messageDao.insert(
            MessageEntity(
                id = 41L,
                sessionId = 7L,
                role = ROLE_TOOL,
                content = original,
                toolCallsJson = null,
                toolCallId = null,
                name = "read_file",
                model = null,
                status = STATUS_OK,
                createdAt = 41L
            )
        )
        val tool = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })

        val first = tool.invoke(buildJsonObject {
            put("message_id", 41)
            put("max_chars", 6_000)
        })
        assertTrue(first.text.contains("字符 0–6000/7004"))
        assertTrue(first.text.contains("offset=6000"))
        assertTrue(first.text.contains(original.take(6_000)))

        val second = tool.invoke(buildJsonObject {
            put("message_id", 41)
            put("offset", 6_000)
            put("max_chars", 6_000)
        })
        assertTrue(second.text.contains("字符 6000–7004/7004"))
        assertTrue(second.text.contains(original.substring(6_000)))
        assertTrue(second.text.contains("已读取完毕"))
    }

    @Test
    fun `recall tool refuses message ids from another session`() = runBlocking {
        val store = InMemoryChatStore()
        store.messageDao.insert(
            MessageEntity(
                id = 51L, sessionId = 8L, role = ROLE_TOOL, content = "secret",
                toolCallsJson = null, toolCallId = null, name = null, model = null,
                status = STATUS_OK, createdAt = 51L
            )
        )
        val tool = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })
        val result = tool.invoke(buildJsonObject { put("message_id", 51) })
        assertTrue(result.isError)
        assertTrue(result.text.contains("未找到当前会话"))
    }

    @Test
    fun `recall tool declares enough prefix output budget for a full chunk`() {
        val tool = RecallHistoryTool(InMemoryChatStore().messageDao)
        assertTrue(tool.outputPolicy.maxInlineChars >= 13_000)
        assertEquals(ToolOutputClipMode.PREFIX, tool.outputPolicy.clipMode)
    }

    @Test
    fun `description carries trigger anchors for audit questions`() {
        val description = RecallHistoryTool(InMemoryChatStore().messageDao).description
        // 1.23.122：只断言触发语义关键词，不锁全文（措辞可继续迭代）
        listOf("还有什么没做", "遗漏", "待办", "承诺", "进度").forEach {
            assertTrue("工具描述缺少触发词：$it", description.contains(it))
        }
    }

    @Test
    fun `description tells model to call this tool before answering`() {
        val description = RecallHistoryTool(InMemoryChatStore().messageDao).description
        assertTrue("工具描述缺少「先调用本工具」", description.contains("先调用本工具"))
        assertTrue("工具描述缺少「检索会话历史」", description.contains("检索会话历史"))
        // 原有使用方式说明不能被锚点句挤掉
        assertTrue("工具描述缺少 message_id 用法引导", description.contains("message_id"))
    }

}

