package com.mobileagent.agent.tools

import com.mobileagent.agent.InMemoryChatStore
import com.mobileagent.agent.TOOL_RESULT_META_TAG
import com.mobileagent.agent.ToolResultCursor
import com.mobileagent.agent.ToolResultMeta
import com.mobileagent.data.db.MessageContentMeta
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.MessageSearchHit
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
 * 存储层分页的边界与安全（1.23.33 融合修订版，任务书 Batch 3 / Batch 4 /
 * 测试清单「分页」「中文与 Emoji 跨页」「游标」「会话安全」「存储性能」）。
 *
 * 与既有 ToolResultPagingTest 的分工：那边覆盖基本续读链路，这里覆盖
 * 首页/中间页/末页/空消息/非法页、代理对边界、游标失效、跨会话拒绝，
 * 以及「分页不得把完整正文读进内存」的**调用路径证据**。
 */
class ToolResultPagingEdgeTest {

    private val json = Json { ignoreUnknownKeys = true }

    /** 记录分页路径实际调用了哪些 DAO 方法：全量读取一律视为违规。 */
    private class TrackingDao(private val delegate: MessageDao) : MessageDao by delegate {
        val calls = mutableListOf<String>()
        var maxRangeChars = 0
        /** 分页页读取的单次读入量（排除内容版本哈希校验的固定 65_536 码点分块读）。 */
        var maxPageRangeChars = 0

        override suspend fun contentMeta(id: Long): MessageContentMeta? {
            calls += "contentMeta"
            return delegate.contentMeta(id)
        }

        override suspend fun prefixUtf16Length(id: Long, sessionId: Long, cpCount: Int): Int? {
            calls += "prefixUtf16Length"
            return delegate.prefixUtf16Length(id, sessionId, cpCount)
        }

        override suspend fun contentRange(id: Long, sessionId: Long, startCp: Int, cpCount: Int): String? {
            calls += "contentRange"
            maxRangeChars = maxOf(maxRangeChars, cpCount)
            if (cpCount < 65_536) maxPageRangeChars = maxOf(maxPageRangeChars, cpCount)
            return delegate.contentRange(id, sessionId, startCp, cpCount)
        }

        override suspend fun searchSessionPreviews(
            sessionId: Long,
            pattern: String,
            needle: String,
            backoff: Int,
            windowChars: Int,
            limit: Int
        ): List<MessageSearchHit> {
            calls += "searchSessionPreviews"
            return delegate.searchSessionPreviews(sessionId, pattern, needle, backoff, windowChars, limit)
        }

        override suspend fun findById(id: Long): MessageEntity? {
            calls += "findById"
            return delegate.findById(id)
        }

        override suspend fun bySession(sessionId: Long): List<MessageEntity> {
            calls += "bySession"
            return delegate.bySession(sessionId)
        }

    }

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

    private fun tool(dao: MessageDao, sessionId: Long = 7L) =
        RecallHistoryTool(dao, sessionIdProvider = { sessionId })

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("分页结果必须带结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    private fun page(dao: MessageDao, offset: Int, maxChars: Int = 6_000, sessionId: Long = 7L) =
        runBlocking {
            tool(dao, sessionId).invoke(buildJsonObject {
                put("full_result_ref", "msg#41")
                put("offset", offset)
                put("max_chars", maxChars)
            })
        }

    /** 首页 / 中间页 / 末页：范围精确、末页明确收尾、无重复无遗漏。 */
    @Test
    fun `first middle and last pages have exact ranges`() {
        val original = "0123456789".repeat(2_000) // 20000
        val dao = storeWith(original).messageDao
        val first = metaOf(page(dao, 0).text)
        assertEquals("0–6000", first.currentRange)
        assertTrue(first.hasMore)
        val middle = metaOf(page(dao, 12_000).text)
        assertEquals("12000–18000", middle.currentRange)
        assertTrue(middle.hasMore)
        val last = metaOf(page(dao, 18_000).text)
        assertEquals("18000–20000", last.currentRange)
        assertFalse(last.hasMore)
        assertNull(last.extensions["next_cursor"])
        assertTrue(page(dao, 18_000).text.contains("已读取完毕"))
        // 正文逐字正确
        assertTrue(page(dao, 12_000).text.contains(original.substring(12_000, 18_000)))
    }

    /** 空消息：不报错、不伪造内容，范围为 0–0。 */
    @Test
    fun `empty message yields an empty first page without error`() {
        val dao = storeWith("").messageDao
        val result = page(dao, 0)
        assertFalse(result.isError)
        val meta = metaOf(result.text)
        assertEquals(0, meta.totalCount)
        assertEquals("0–0", meta.currentRange)
        assertFalse(meta.hasMore)
    }

    /** 非法页：负偏移、越界偏移、非法 max_chars 都给明确错误而不是空结果。 */
    @Test
    fun `illegal pages are rejected explicitly`() {
        val dao = storeWith("x".repeat(1_000)).messageDao
        assertTrue(page(dao, -1).isError)
        val beyond = page(dao, 1_001)
        assertTrue(beyond.isError)
        assertTrue(beyond.text.contains("offset 超出消息长度"))
        // offset == total 是合法边界（空页），不得报错
        assertFalse(page(dao, 1_000).isError)
        val zeroChars = runBlocking {
            tool(dao).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", 0) })
        }
        assertFalse("max_chars=0 被钳到 1，不应报错", zeroChars.isError)
        assertTrue(metaOf(zeroChars.text).returnedCount!! <= 1)
    }

    /** 中文跨页：逐页拼回必须与原文逐字一致（UTF-16 口径）。 */
    @Test
    fun `cjk text reassembles exactly across pages`() {
        val original = "中文测试内容，含标点符号。".repeat(1_500)
        val dao = storeWith(original).messageDao
        val assembled = StringBuilder()
        var offset = 0
        var guard = 0
        while (guard++ < 50) {
            val meta = metaOf(page(dao, offset, 1_000).text)
            val start = meta.currentRange!!.substringBefore('–').toInt()
            val end = meta.currentRange!!.substringAfter('–').toInt()
            assertEquals(offset, start)
            assembled.append(original, start, end)
            if (!meta.hasMore) break
            offset = meta.extensions["next_offset"]!!.toInt()
        }
        assertEquals(original, assembled.toString())
    }

    /** Emoji/代理对跨页：偏移不得落在代理对中间，页边界不得拆字。 */
    @Test
    fun `emoji surrogate pairs are never split across pages`() {
        val original = "a".repeat(999) + "😀😀😀" + "b".repeat(5_000) + "🚀".repeat(500)
        val dao = storeWith(original).messageDao
        val assembled = StringBuilder()
        var offset = 0
        var guard = 0
        while (guard++ < 50) {
            val result = page(dao, offset, 1_000)
            assertFalse("偏移 $offset 不应被拒绝：${result.text}", result.isError)
            val meta = metaOf(result.text)
            val start = meta.currentRange!!.substringBefore('–').toInt()
            val end = meta.currentRange!!.substringAfter('–').toInt()
            assembled.append(original, start, end)
            // 页文本本身不得以半个代理对开头或结尾
            val body = result.text.substringAfter("）：\n").substringBefore("\n\n[")
            assertFalse("页首不得是低代理项", body.isNotEmpty() && body.first().isLowSurrogate())
            assertFalse("页尾不得是高代理项", body.isNotEmpty() && body.last().isHighSurrogate())
            if (!meta.hasMore) break
            offset = meta.extensions["next_offset"]!!.toInt()
        }
        assertEquals(original, assembled.toString())
    }

    /** 直接请求落在代理对中间的偏移：明确拒绝并指引使用 next_offset。 */
    @Test
    fun `offset inside a surrogate pair is rejected with guidance`() {
        val dao = storeWith("ab😀cd").messageDao
        val result = page(dao, 3) // '😀' 占 index 2..3，offset=3 落在中间
        assertTrue(result.isError)
        assertTrue(result.text.contains("next_offset") || result.text.contains("next_cursor"))
    }

    /** 单页上限在读取执行层生效：请求再大也只读一页。 */
    @Test
    fun `page size cap is enforced at the read layer`() {
        val dao = TrackingDao(storeWith("z".repeat(200_000)).messageDao)
        val result = runBlocking {
            tool(dao).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", 999_999) })
        }
        assertFalse(result.isError)
        val meta = metaOf(result.text)
        assertTrue(meta.returnedCount!! <= 12_000)
        assertTrue("页读取单次读入量必须受限：${dao.maxPageRangeChars}", dao.maxPageRangeChars <= 12_000)
        assertTrue("哈希校验分块也必须有界：${dao.maxRangeChars}", dao.maxRangeChars <= 65_536)
    }

    /** 存储性能证据：分页全程不得调用任何全量读取接口。 */
    @Test
    fun `paging never loads the full message body`() {
        val dao = TrackingDao(storeWith("q".repeat(500_000)).messageDao)
        runBlocking {
            tool(dao).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", 6_000) })
            tool(dao).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("offset", 250_000); put("max_chars", 6_000) })
        }
        assertFalse("不得调用 findById：${dao.calls}", dao.calls.contains("findById"))
        assertFalse("不得调用 bySession：${dao.calls}", dao.calls.contains("bySession"))
        assertTrue(dao.calls.contains("contentMeta"))
        assertTrue(dao.calls.contains("contentRange"))
        assertTrue("页读取单次读入量必须 ≤ 页大小：${dao.maxPageRangeChars}", dao.maxPageRangeChars <= 6_000)
        assertTrue("哈希校验分块也必须有界：${dao.maxRangeChars}", dao.maxRangeChars <= 65_536)
    }

    /** 旧 message_id 入口同样走存储层范围读取（兼容不降级为全量读）。 */
    @Test
    fun `legacy message id entry also uses range reads`() {
        val dao = TrackingDao(storeWith("legacy".repeat(20_000)).messageDao)
        val result = runBlocking {
            tool(dao).invoke(buildJsonObject { put("message_id", 41); put("offset", 12_000); put("max_chars", 6_000) })
        }
        assertFalse(result.isError)
        assertTrue(result.text.contains("12000–18000"))
        assertFalse("旧入口不得全量读：${dao.calls}", dao.calls.contains("findById"))
        assertTrue(dao.calls.contains("contentRange"))
    }

    /** 搜索预览同样不得全量读：只走有界窗口查询。 */
    @Test
    fun `search previews use bounded window query only`() {
        val store = storeWith("前缀".repeat(50_000) + "needle" + "后缀".repeat(50_000))
        val dao = TrackingDao(store.messageDao)
        val result = runBlocking { tool(dao).invoke(buildJsonObject { put("query", "needle") }) }
        assertFalse(result.isError)
        assertTrue(result.text.contains("msg#41"))
        assertTrue(dao.calls.contains("searchSessionPreviews"))
        assertFalse(dao.calls.contains("bySession"))
        // 预览必须有界：不能把 20 万字符塞回上下文
        assertTrue("预览过长：${result.text.length}", result.text.length < 2_000)
    }

    /** 游标：跨结果、跨会话、内容被替换（指纹变化）都必须失效。 */
    @Test
    fun `cursor is bound to result session and content version hash`() {
        val store = storeWith("w".repeat(9_000))
        val t = tool(store.messageDao)
        val first = runBlocking { t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", 3_000) }) }
        val cursor = metaOf(first.text).extensions["next_cursor"]!!
        // 正常续读
        val ok = runBlocking { t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) }) }
        assertFalse(ok.isError)
        assertTrue("续读默认页大小 6000：${ok.text.take(120)}", ok.text.contains("3000–9000"))
        // 跨结果串用
        runBlocking {
            store.messageDao.insert(
                MessageEntity(
                    id = 42L, sessionId = 7L, role = ROLE_TOOL, content = "别的结果".repeat(2_000),
                    toolCallsJson = null, toolCallId = null, name = "x", model = null, status = STATUS_OK, createdAt = 42L
                )
            )
        }
        val crossResult = runBlocking { t.invoke(buildJsonObject { put("full_result_ref", "msg#42"); put("cursor", cursor) }) }
        assertTrue(crossResult.isError)
        // 跨会话串用
        val crossSession = runBlocking {
            tool(store.messageDao, sessionId = 8L).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) })
        }
        assertTrue(crossSession.isError)
        // 正文被替换（长度变化）→ 旧游标必须失效
        runBlocking {
            val entity = store.messageDao.findById(41L)!!
            store.messageDao.update(entity.copy(content = "w".repeat(9_500)))
        }
        val stale = runBlocking { t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) }) }
        assertTrue("正文变化后旧游标必须失效", stale.isError)
        assertTrue(stale.text.contains("cursor"))
    }

    /** 等长替换（UTF-16 长度相同但码点数不同）同样必须让旧游标失效。 */
    @Test
    fun `cursor content hash detects equal length content replacement`() {
        val store = storeWith("a".repeat(6_000))
        val t = tool(store.messageDao)
        val first = runBlocking { t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", 3_000) }) }
        val cursor = metaOf(first.text).extensions["next_cursor"]!!
        runBlocking {
            val entity = store.messageDao.findById(41L)!!
            // 用一个 Emoji（2 个 UTF-16 码元、1 个码点）替换两个 ASCII：总长不变、码点数变化
            store.messageDao.update(entity.copy(content = "😀" + "a".repeat(5_998)))
        }
        val stale = runBlocking { t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) }) }
        assertTrue("等长替换也必须失效", stale.isError)
    }

    /** 会话安全：先校验归属再读正文；错误文案不得泄露其他会话内容。 */
    @Test
    fun `session ownership is validated before any body read`() {
        val secret = "别的会话的机密内容".repeat(500)
        val store = storeWith(secret, sessionId = 8L)
        val dao = TrackingDao(store.messageDao)
        val result = runBlocking {
            tool(dao, sessionId = 7L).invoke(buildJsonObject { put("full_result_ref", "msg#41") })
        }
        assertTrue(result.isError)
        assertTrue("统一拒绝文案：${result.text}", result.text.contains("已过期或不存在"))
        assertFalse("错误文案不得回显其他会话正文", result.text.contains("机密内容"))
        assertFalse("归属校验前不得读正文：${dao.calls}", dao.calls.contains("contentRange"))
        assertTrue(dao.calls.contains("contentMeta"))
    }

    /** 已删除引用：明确报过期，而不是静默返回空页。 */
    @Test
    fun `deleted ref reports expiry and cursor is invalidated`() {
        val store = storeWith("will vanish".repeat(1_000))
        val t = tool(store.messageDao)
        val first = runBlocking { t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", 3_000) }) }
        val cursor = metaOf(first.text).extensions["next_cursor"]!!
        runBlocking { store.messageDao.deleteFrom(7L, 41L) }
        val gone = runBlocking { t.invoke(buildJsonObject { put("full_result_ref", "msg#41") }) }
        assertTrue(gone.isError)
        assertTrue(gone.text.contains("已过期或不存在"))
        val goneCursor = runBlocking { t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) }) }
        assertTrue(goneCursor.isError)
    }

    /** 无会话上下文时一律拒绝读取（不得退化成「读任意消息」）。 */
    @Test
    fun `no session context refuses body reads`() {
        val dao = storeWith("x".repeat(1_000)).messageDao
        val result = runBlocking {
            tool(dao, sessionId = 0L).invoke(buildJsonObject { put("full_result_ref", "msg#41") })
        }
        assertFalse(result.isError)
        assertTrue(result.text.contains("无会话上下文"))
        assertFalse(result.text.contains("xxxx"))
    }

    /** 偏移单位必须显式声明为 utf16，且 next_cursor 可无损续读。 */
    @Test
    fun `offset unit is declared and cursor round trips`() {
        val dao = storeWith("混合 content 与 😀".repeat(2_000)).messageDao
        val first = metaOf(page(dao, 0, 2_000).text)
        assertEquals("utf16", first.extensions["offset_unit"])
        val cursor = first.extensions["next_cursor"]
        assertNotNull(cursor)
        val next = runBlocking {
            tool(dao).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor!!); put("max_chars", 2_000) })
        }
        assertFalse(next.isError)
        val nextMeta = metaOf(next.text)
        assertEquals(first.extensions["next_offset"], nextMeta.currentRange!!.substringBefore('–'))
    }

    /** 游标编码本身拒绝非法绑定（单元级护栏，补充工具级行为测试）。 */
    @Test
    fun `cursor encode rejects invalid bindings`() {
        val fp = ToolResultCursor.contentHash("x")
        for (bad in listOf(
            { ToolResultCursor.encode(1L, -1, 7L, fp) },
            { ToolResultCursor.encode(1L, 0, -3L, fp) },
            { ToolResultCursor.encode(1L, 0, 7L, "not-a-hash") }
        )) {
            var threw = false
            try { bad() } catch (e: IllegalArgumentException) { threw = true }
            assertTrue(threw)
        }
    }
}