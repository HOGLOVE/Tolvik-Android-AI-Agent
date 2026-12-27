package com.mobileagent.agent.tools

import com.mobileagent.agent.InMemoryChatStore
import com.mobileagent.agent.TOOL_RESULT_META_TAG
import com.mobileagent.agent.ToolResultCursor
import com.mobileagent.agent.ToolResultMeta
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.STATUS_OK
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.33 完整结果分页续读（任务书 3.3/3.4，走真实 RecallHistoryTool + DAO 路径）。
 * 覆盖测试清单：5 引用读第一页、6 连续多页、7 边界无重复、8 边界无遗漏、
 * 9 offset 异常、10 cursor 异常、11 单页大小限制、12 无效引用、13 过期引用、14 跨会话拒绝。
 */
class ToolResultPagingTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun storeWith(content: String, sessionId: Long = 7L, id: Long = 41L): InMemoryChatStore {
        val store = InMemoryChatStore()
        runBlocking {
            store.messageDao.insert(
                MessageEntity(
                    id = id, sessionId = sessionId, role = ROLE_TOOL, content = content,
                    toolCallsJson = null, toolCallId = null, name = "run_shell", model = null,
                    status = STATUS_OK, createdAt = id
                )
            )
        }
        return store
    }

    private fun tool(store: InMemoryChatStore, sessionId: Long = 7L) =
        RecallHistoryTool(store.messageDao, sessionIdProvider = { sessionId })

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("分块结果必须带结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    /** 5. 根据完整结果引用读取第一页。 */
    @Test
    fun `first page can be read via full result ref`() = runBlocking {
        val original = "关键结果" + "x".repeat(7_000)
        val store = storeWith(original)
        val result = tool(store).invoke(buildJsonObject {
            put("full_result_ref", "msg#41")
            put("max_chars", 6_000)
        })
        assertFalse(result.isError)
        assertTrue(result.text.contains(original.take(6_000)))
        val meta = metaOf(result.text)
        assertEquals("msg#41", meta.fullResultRef)
        assertEquals(original.length, meta.totalCount)
        assertEquals("0–6000", meta.currentRange)
        assertTrue(meta.hasMore)
        assertEquals("6000", meta.extensions["next_offset"])
        assertNotNull(meta.extensions["next_cursor"])
    }

    /** 6. 连续读取多页：offset 与 cursor 两条续读路径都走通。 */
    @Test
    fun `consecutive pages via next offset and next cursor`() = runBlocking {
        val original = "y".repeat(15_000)
        val store = storeWith(original)
        val t = tool(store)
        val p1 = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", 6_000) })
        val m1 = metaOf(p1.text)
        // offset 路径
        val p2 = t.invoke(buildJsonObject {
            put("full_result_ref", "msg#41")
            put("offset", m1.extensions["next_offset"]!!.toInt())
            put("max_chars", 6_000)
        })
        val m2 = metaOf(p2.text)
        assertEquals("6000–12000", m2.currentRange)
        // cursor 路径
        val p3 = t.invoke(buildJsonObject {
            put("full_result_ref", "msg#41")
            put("cursor", m2.extensions["next_cursor"]!!)
            put("max_chars", 6_000)
        })
        val m3 = metaOf(p3.text)
        assertEquals("12000–15000", m3.currentRange)
        assertFalse(m3.hasMore)
        assertNull(m3.extensions["next_cursor"])
        assertTrue(p3.text.contains("已读取完毕"))
    }

    /** 7+8. 分页边界无重复、无遗漏：逐页拼回必须与原文完全一致（含 emoji 代理项边界）。 */
    @Test
    fun `pages reassemble to original without duplication or omission across surrogate boundary`() = runBlocking {
        val original = "a".repeat(5_999) + "😀" + "b".repeat(5_000)
        val store = storeWith(original)
        val t = tool(store)
        val assembled = StringBuilder()
        var offset = 0
        var pages = 0
        while (true) {
            val page = t.invoke(buildJsonObject {
                put("full_result_ref", "msg#41")
                put("offset", offset)
                put("max_chars", 6_000)
            })
            assertFalse(page.isError)
            val meta = metaOf(page.text)
            val start = meta.currentRange!!.substringBefore('–').toInt()
            val end = meta.currentRange!!.substringAfter('–').toInt()
            assertEquals("页起点必须衔接上一页终点", offset, start)
            assembled.append(original, start, end)
            pages++
            if (!meta.hasMore) break
            offset = meta.extensions["next_offset"]!!.toInt()
            assertTrue("分页必须前进", offset > start)
            assertTrue(pages < 10)
        }
        assertEquals(original, assembled.toString())
        assertTrue("emoji 边界应产生不止一页", pages >= 2)
    }

    /** 9. offset 参数异常：负数与越界都给明确错误。 */
    @Test
    fun `invalid offset is rejected with clear error`() = runBlocking {
        val store = storeWith("z".repeat(1_000))
        val t = tool(store)
        val negative = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("offset", -5) })
        assertTrue(negative.isError)
        assertTrue(negative.text.contains("offset 不能为负"))
        val beyond = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("offset", 2_000) })
        assertTrue(beyond.isError)
        assertTrue(beyond.text.contains("offset 超出消息长度"))
    }

    /** 10. cursor 参数异常：非法编码、跨消息串用、与 offset 冲突都拒绝。 */
    @Test
    fun `invalid or conflicting cursor is rejected`() = runBlocking {
        val store = storeWith("w".repeat(9_000))
        val t = tool(store)
        val garbage = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", "!!!not-a-cursor!!!") })
        assertTrue(garbage.isError)
        assertTrue(garbage.text.contains("cursor 非法"))
        val foreign = t.invoke(buildJsonObject {
            put("full_result_ref", "msg#41")
            put("cursor", ToolResultCursor.encode(999L, 0, 7L, ToolResultCursor.contentHash("w".repeat(9_000))))
        })
        assertTrue(foreign.isError)
        val conflict = t.invoke(buildJsonObject {
            put("full_result_ref", "msg#41")
            put("cursor", ToolResultCursor.encode(41L, 6_000, 7L, ToolResultCursor.contentHash("w".repeat(9_000))))
            put("offset", 0)
        })
        assertTrue(conflict.isError)
        assertTrue(conflict.text.contains("冲突"))
        val cursorWithoutRef = t.invoke(buildJsonObject { put("cursor", ToolResultCursor.encode(41L, 0, 7L, ToolResultCursor.contentHash("w".repeat(9_000)))) })
        assertTrue(cursorWithoutRef.isError)
    }

    /** 11. 单页读取大小限制：超大 max_chars 被钳制到上限。 */
    @Test
    fun `single page size is capped`() = runBlocking {
        val store = storeWith("v".repeat(40_000))
        val result = tool(store).invoke(buildJsonObject {
            put("full_result_ref", "msg#41")
            put("max_chars", 999_999)
        })
        assertFalse(result.isError)
        val meta = metaOf(result.text)
        assertTrue("单页不得超过 12000：${meta.returnedCount}", meta.returnedCount!! <= 12_000)
        assertEquals("0–12000", meta.currentRange)
    }

    /** 12. 无效引用：格式非法明确报错。 */
    @Test
    fun `malformed ref is rejected`() = runBlocking {
        val t = tool(storeWith("anything"))
        for (bad in listOf("msg#", "msg#abc", "41", "../secret", "msg#0")) {
            val result = t.invoke(buildJsonObject { put("full_result_ref", bad) })
            assertTrue("应拒绝：$bad", result.isError)
            assertTrue(result.text.contains("引用格式非法"))
        }
    }

    /** 13. 过期引用：消息已删除/不存在时明确报错，而不是静默返回空。 */
    @Test
    fun `expired ref is rejected with clear error`() = runBlocking {
        val store = storeWith("will be deleted")
        store.messageDao.deleteFrom(7L, 41L)
        val result = tool(store).invoke(buildJsonObject { put("full_result_ref", "msg#41") })
        assertTrue(result.isError)
        assertTrue(result.text.contains("已过期或不存在"))
    }

    /** 14. 跨会话引用读取被拒绝。 */
    @Test
    fun `cross session ref read is refused`() = runBlocking {
        val store = storeWith("别的会话的机密结果", sessionId = 8L)
        val result = tool(store, sessionId = 7L).invoke(buildJsonObject { put("full_result_ref", "msg#41") })
        assertTrue(result.isError)
        assertTrue("统一拒绝文案：${result.text}", result.text.contains("已过期或不存在"))
        assertFalse(result.text.contains("机密结果"))
    }

    /** 引用与 message_id 冲突时拒绝；旧 message_id 路径行为保持兼容。 */
    @Test
    fun `ref and message id conflict rejected and legacy path preserved`() = runBlocking {
        val store = storeWith("compat")
        val t = tool(store)
        val conflict = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("message_id", 42) })
        assertTrue(conflict.isError)
        val legacy = t.invoke(buildJsonObject { put("message_id", 41) })
        assertFalse(legacy.isError)
        assertTrue(legacy.text.contains("compat"))
        assertTrue(legacy.text.contains(TOOL_RESULT_META_TAG))
    }
}
