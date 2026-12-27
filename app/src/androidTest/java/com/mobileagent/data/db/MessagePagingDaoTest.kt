package com.mobileagent.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.agent.TOOL_RESULT_META_TAG
import com.mobileagent.agent.ToolResultMeta
import com.mobileagent.agent.tools.RecallHistoryTool
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 1.23.33 二次完善 Batch 3 / Batch 6：真实设备 SQLite（Room）上的存储层分页。
 *
 * 吸收自融合修订版 A 包的 MessagePagingDaoTest，按 B 主线 DAO 契约重写：
 * - B 的元数据是 [MessageContentMeta]（码点口径），范围读取是
 *   `contentRange(id, sessionId, startCp, cpCount)`（1-based，SQL 层绑定会话）；
 * - 搜索预览参数为 backoff/windowChars，命中窗口字段为 window/windowStartCp；
 * - 额外验证真实 RecallHistoryTool 在设备 SQLite 上逐页拼回逐字一致、
 *   游标续读可用、跨会话拒绝。
 *
 * JVM 侧 ToolResultPagingSqliteTest 验证同一份 SQL 常量的语义；本测试验证
 * Android 内置 SQLite 的实机行为。运行方式：
 * `./gradlew :app:connectedDebugAndroidTest --tests com.mobileagent.data.db.MessagePagingDaoTest`
 */
@RunWith(AndroidJUnit4::class)
class MessagePagingDaoTest {

    private lateinit var db: AgentDatabase
    private lateinit var dao: MessageDao
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        // messages.sessionId 有指向 sessions.id 的外键，真机 SQLite 默认启用外键约束。
        val writable = db.openHelper.writableDatabase
        listOf(7L, 8L, 9L, 21L, 22L, 23L, 99L).forEach { sid ->
            writable.execSQL(
                "INSERT INTO sessions (id, title, createdAt, updatedAt, personaId) " +
                    "VALUES (?, '测试会话', 1000, 1000, -1)",
                arrayOf<Any>(sid)
            )
        }
        dao = db.messageDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insert(content: String, sessionId: Long = 7L, id: Long = 0L): Long = dao.insert(
        MessageEntity(
            id = id, sessionId = sessionId, role = ROLE_TOOL, content = content,
            toolCallsJson = null, toolCallId = null, name = "run_shell", model = null,
            status = STATUS_OK, createdAt = 1_000L
        )
    )

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("分页结果必须带结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    /** 元数据查询只回长度，不物化正文；范围读取只回当前页。 */
    @Test
    fun metadataAndRangeDoNotLoadFullContent() = runBlocking {
        val huge = "头".repeat(1_000) + "x".repeat(198_000) + "尾"
        val id = insert(huge)
        val meta = dao.contentMeta(id)
        assertNotNull(meta)
        assertEquals(huge.codePointCount(0, huge.length), meta!!.codePointTotal)
        val page = dao.contentRange(id, 7L, startCp = 1_001, cpCount = 500)
        assertNotNull(page)
        assertEquals(500, page!!.length)
        assertTrue("页内容必须是请求范围", page.all { it == 'x' })
    }

    /** 中文与 Emoji：SQL 的 length/substr 按码点计，代理对不会被拆碎。 */
    @Test
    fun pagingNeverSplitsSurrogatePairs() = runBlocking {
        val content = "中文😀表情🚀混排".repeat(2_000)
        val total = content.codePointCount(0, content.length)
        val id = insert(content)
        assertEquals(total, dao.contentMeta(id)!!.codePointTotal)
        val page = dao.contentRange(id, 7L, startCp = 2, cpCount = 999)
        assertNotNull(page)
        val text = page!!
        assertTrue("页首不应是孤立低代理项", text.isEmpty() || !text[0].isLowSurrogate())
        assertTrue("页尾不应留下高位代理项", text.isEmpty() || !text.last().isHighSurrogate())
        assertTrue("页面内容必须是原文子串（按码点对齐）", content.contains(text))
        // 前缀 UTF-16 长度换算与 Kotlin 口径一致
        assertEquals(content.offsetByCodePoints(0, 999), dao.prefixUtf16Length(id, 7L, 999))
    }

    /** 跨会话读取在 SQL 层就返回 null（与不存在一致），无需先取正文再判断。 */
    @Test
    fun rangeAndPrefixQueriesBindSession() = runBlocking {
        val id = insert("机密结果", sessionId = 8L)
        assertNotNull(dao.contentRange(id, 8L, 1, 100))
        assertNull(dao.contentRange(id, 7L, 1, 100))
        assertNull(dao.prefixUtf16Length(id, 7L, 2))
        assertNull(dao.contentRange(999_999L, 8L, 1, 100))
    }

    /** 空页：起点越过末尾时返回空正文；元数据保留总长度。 */
    @Test
    fun emptyRangeAtEndKeepsTotalLength() = runBlocking {
        val content = "abc中文"
        val total = content.codePointCount(0, content.length)
        val id = insert(content)
        val page = dao.contentRange(id, 7L, total + 1, 100)
        assertNotNull(page)
        assertEquals("", page)
        assertEquals(total, dao.contentMeta(id)!!.codePointTotal)
    }

    /** 搜索预览只回命中窗口，不把整条大结果读进内存。 */
    @Test
    fun searchPreviewReturnsWindowNotFullContent() = runBlocking {
        val huge = "a".repeat(50_000) + "NEEDLE" + "b".repeat(50_000)
        val id = insert(huge, sessionId = 9L)
        val hits = dao.searchSessionPreviews(
            sessionId = 9L, pattern = "%NEEDLE%", needle = "NEEDLE",
            backoff = 100, windowChars = 300, limit = 5
        )
        assertEquals(1, hits.size)
        val hit = hits.first()
        assertEquals(id, hit.id)
        assertEquals(huge.codePointCount(0, huge.length), hit.codePointTotal)
        assertTrue("命中位置必须定位到关键词", hit.windowStartCp > 1)
        assertTrue("预览长度必须远小于全文", hit.window.length <= 300)
        assertTrue(hit.window.contains("NEEDLE"))
        assertTrue(dao.searchSessionPreviews(10L, "%NEEDLE%", "NEEDLE", 100, 300, 5).isEmpty())
    }

    /** 端到端：真实 RecallHistoryTool 在设备 SQLite 上逐页拼回逐字一致，游标续读可用。 */
    @Test
    fun recallHistoryReassemblesExactlyOnDeviceSqlite() = runBlocking {
        val original = "日志 log 中文 😀 𠮷 混排\n".repeat(1_500)
        val id = insert(original)
        val tool = RecallHistoryTool(dao, sessionIdProvider = { 7L })
        val assembled = StringBuilder()
        var offset = 0
        var pages = 0
        var cursor: String? = null
        while (pages++ < 200) {
            val page = tool.invoke(buildJsonObject {
                put("full_result_ref", "msg#$id")
                if (cursor != null) put("cursor", cursor!!) else put("offset", offset)
                put("max_chars", 1_000)
            })
            assertFalse("offset=$offset 被拒绝：${page.text}", page.isError)
            val meta = metaOf(page.text)
            val start = meta.currentRange!!.substringBefore('–').toInt()
            val end = meta.currentRange!!.substringAfter('–').toInt()
            assertEquals(offset, start)
            assembled.append(original, start, end)
            if (!meta.hasMore) break
            offset = meta.extensions["next_offset"]!!.toInt()
            cursor = meta.extensions["next_cursor"]
        }
        assertEquals(original, assembled.toString())
        assertTrue("必须真的分了多页", pages > 5)
        // 跨会话拒绝
        val other = RecallHistoryTool(dao, sessionIdProvider = { 8L })
        assertTrue(other.invoke(buildJsonObject { put("full_result_ref", "msg#$id") }).isError)
    }

    // ---------- 会话导出分页 bySessionPage（真实 SQLite 游标语义） ----------

    private suspend fun insertAt(
        id: Long,
        sessionId: Long,
        createdAt: Long,
        content: String
    ) = dao.insert(
        MessageEntity(
            id = id, sessionId = sessionId, role = ROLE_USER, content = content,
            toolCallsJson = null, toolCallId = null, name = null, model = null,
            status = STATUS_OK, createdAt = createdAt
        )
    )

    /**
     * 逐页 limit=2 遍历，拼回顺序必须与 bySession 一致、无重无漏。
     * 特意插入 createdAt 相同的多条消息，验证 (createdAt,id) 复合游标不漏行——
     * 若只按 createdAt 比较，同时间戳的行会被整页跳过。
     */
    @Test
    fun bySessionPageWalksAllRowsInOrder() = runBlocking {
        val sid = 21L
        // id、createdAt 故意错开：同 createdAt=2000 有三条，考验 id 次级排序。
        insertAt(1, sid, 1_000L, "m1")
        insertAt(2, sid, 2_000L, "m2")
        insertAt(5, sid, 2_000L, "m5")
        insertAt(3, sid, 2_000L, "m3")
        insertAt(9, sid, 3_000L, "m9")
        insertAt(7, sid, 4_000L, "m7")

        val expected = dao.bySession(sid).map { it.content }
        // 程序内的正序基准：createdAt 相同时按 id
        assertEquals(listOf("m1", "m2", "m3", "m5", "m9", "m7"), expected)

        val collected = mutableListOf<String>()
        var afterId = 0L
        var pages = 0
        while (pages++ < 20) {
            val page = dao.bySessionPage(sid, afterId, 2)
            if (page.isEmpty()) break
            collected += page.map { it.content }
            afterId = page.last().id
        }
        assertEquals("逐页拼回必须与正序全量一致", expected, collected)
        assertEquals("本例应分 3 页", 3, pages - 1)
    }

    /** afterId=0 从头；不存在的 afterId 返回空；同样 createdAt 时用上一页最后一条 id 续读不漏。 */
    @Test
    fun bySessionPageCursorBoundaryAndMissingCursor() = runBlocking {
        val sid = 22L
        insertAt(10, sid, 5_000L, "a")
        insertAt(11, sid, 5_000L, "b")
        insertAt(12, sid, 5_000L, "c")

        // afterId=0 从头，limit=2
        assertEquals(listOf("a", "b"), dao.bySessionPage(sid, 0L, 2).map { it.content })
        // 游标用上一页最后一条的 id（11），同 createdAt 下一条应是 c，不漏不重
        assertEquals(listOf("c"), dao.bySessionPage(sid, 11L, 2).map { it.content })
        // 不存在的游标返回空
        assertTrue(dao.bySessionPage(sid, 999_999L, 10).isEmpty())
    }

    /** 分页只在会话内取，绝不跨会话串数据。 */
    @Test
    fun bySessionPageBindsSession() = runBlocking {
        val sid = 23L
        insertAt(20, sid, 1_000L, "mine1")
        insertAt(21, sid, 2_000L, "mine2")
        insertAt(30, 99L, 1_000L, "other1")
        insertAt(31, 99L, 2_000L, "other2")

        val all = mutableListOf<String>()
        var afterId = 0L
        repeat(10) {
            val page = dao.bySessionPage(sid, afterId, 1)
            if (page.isEmpty()) return@repeat
            all += page.map { it.content }
            afterId = page.last().id
        }
        assertEquals(listOf("mine1", "mine2"), all)
        assertFalse("不得混入其他会话", all.any { it.startsWith("other") })
    }
}