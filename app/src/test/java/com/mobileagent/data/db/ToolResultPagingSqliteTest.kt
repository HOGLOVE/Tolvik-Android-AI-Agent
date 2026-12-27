package com.mobileagent.data.db

import com.mobileagent.agent.TOOL_RESULT_META_TAG
import com.mobileagent.agent.ToolResultMeta
import com.mobileagent.agent.tools.RecallHistoryTool
import com.mobileagent.agent.tools.chunkHistoryContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import kotlin.random.Random

/**
 * **真实 SQLite** 上的存储层分页验证（1.23.33 融合修订版，任务书 Batch 3：
 * 「接口返回了分页结果，不等于真正实现了存储层分页。必须检查实际 SQL 和内存读取路径」）。
 *
 * 做法：
 * - 用 JDBC 起一个真实 SQLite 库，建 messages 表；
 * - DAO 只实现 4 个分页查询，SQL 直接引用 [ToolResultPagingSql] 常量
 *   （与 Room `@Query` 同一份字符串，不存在两套口径）；
 * - 其余 DAO 方法由动态代理兜底并**直接抛异常**：分页路径一旦回退到
 *   `findById` / `bySession` 之类的全量读取，测试立刻失败；
 * - 把真实 [RecallHistoryTool] 接在这个 DAO 上跑，逐页拼回与原文比对。
 *
 * 环境说明：JVM 侧 SQLite 由 org.xerial:sqlite-jdbc 提供（测试期依赖，不进 APK）。
 * 它验证的是 SQL 语义本身；Android 设备内置 SQLite 的实机行为仍需 instrumented 验证。
 */
class ToolResultPagingSqliteTest {

    private lateinit var connection: Connection
    private val json = Json { ignoreUnknownKeys = true }

    /** 除 4 个分页查询外，任何 DAO 调用都视为「回退到全量读取」并立即失败。 */
    private val forbidden: MessageDao = Proxy.newProxyInstance(
        MessageDao::class.java.classLoader,
        arrayOf(MessageDao::class.java)
    ) { _, method, _ ->
        throw AssertionError("分页路径不得调用全量读取接口：${method.name}")
    } as MessageDao

    private inner class SqliteDao : MessageDao by forbidden {
        override suspend fun contentMeta(id: Long): MessageContentMeta? = query(
            ToolResultPagingSql.CONTENT_META, mapOf("id" to id)
        ) { rs ->
            if (!rs.next()) null else MessageContentMeta(
                id = rs.getLong("id"),
                sessionId = rs.getLong("sessionId"),
                role = rs.getString("role"),
                name = rs.getString("name"),
                status = rs.getString("status"),
                codePointTotal = rs.getInt("codePointTotal"),
                supplementaryTotal = rs.getInt("supplementaryTotal")
            )
        }

        override suspend fun prefixUtf16Length(id: Long, sessionId: Long, cpCount: Int): Int? = query(
            ToolResultPagingSql.PREFIX_UTF16_LENGTH, mapOf("cpCount" to cpCount, "id" to id, "sessionId" to sessionId)
        ) { rs -> if (!rs.next()) null else rs.getInt(1) }

        override suspend fun contentRange(id: Long, sessionId: Long, startCp: Int, cpCount: Int): String? = query(
            ToolResultPagingSql.CONTENT_RANGE, mapOf("startCp" to startCp, "cpCount" to cpCount, "id" to id, "sessionId" to sessionId)
        ) { rs -> if (!rs.next()) null else rs.getString(1) }

        override suspend fun searchSessionPreviews(
            sessionId: Long,
            pattern: String,
            needle: String,
            backoff: Int,
            windowChars: Int,
            limit: Int
        ): List<MessageSearchHit> = query(
            ToolResultPagingSql.SESSION_SEARCH_PREVIEW,
            mapOf(
                "needle" to needle, "backoff" to backoff, "windowChars" to windowChars,
                "sessionId" to sessionId, "pattern" to pattern, "limit" to limit
            )
        ) { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        MessageSearchHit(
                            id = rs.getLong("id"),
                            role = rs.getString("role"),
                            name = rs.getString("name"),
                            createdAt = rs.getLong("createdAt"),
                            codePointTotal = rs.getInt("codePointTotal"),
                            windowStartCp = rs.getInt("windowStartCp"),
                            window = rs.getString("window")
                        )
                    )
                }
            }
        }
    }

    /** 命名参数按出现顺序绑定，避免重复参数导致的错位（实测踩过这个坑）。 */
    private fun <T> query(sql: String, params: Map<String, Any>, read: (java.sql.ResultSet) -> T): T {
        val order = mutableListOf<Any>()
        val positional = Regex(":(\\w+)").replace(sql) { m ->
            order += params.getValue(m.groupValues[1])
            "?"
        }
        return connection.prepareStatement(positional).use { stmt ->
            order.forEachIndexed { i, value ->
                when (value) {
                    is Long -> stmt.setLong(i + 1, value)
                    is Int -> stmt.setInt(i + 1, value)
                    is String -> stmt.setString(i + 1, value)
                    else -> error("unsupported binding: $value")
                }
            }
            stmt.executeQuery().use(read)
        }
    }

    @Before
    fun setUp() {
        connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        connection.createStatement().use {
            it.executeUpdate(
                "CREATE TABLE messages (id INTEGER PRIMARY KEY, sessionId INTEGER, role TEXT, name TEXT, " +
                    "status TEXT, content TEXT, createdAt INTEGER)"
            )
        }
    }

    @After
    fun tearDown() {
        connection.close()
    }

    private fun insert(
        id: Long,
        sessionId: Long,
        content: String,
        name: String = "run_shell",
        createdAt: Long = id
    ) {
        connection.prepareStatement(
            "INSERT INTO messages (id, sessionId, role, name, status, content, createdAt) VALUES (?,?,?,?,?,?,?)"
        ).use {
            it.setLong(1, id); it.setLong(2, sessionId); it.setString(3, "tool")
            it.setString(4, name); it.setString(5, "ok"); it.setString(6, content); it.setLong(7, createdAt)
            it.executeUpdate()
        }
    }

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("分页结果必须带结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    /** 元数据查询：码点总数与补充平面字符数必须与 Kotlin 口径一致，且不返回正文。 */
    @Test
    fun `content meta matches kotlin code point semantics on real sqlite`() = runBlocking {
        val samples = listOf(
            "plain ascii",
            "中文与标点，混排 ASCII",
            "😀🚀🧠 补充平面字符",
            "a中😀b🚀c",
            ""
        )
        val dao = SqliteDao()
        samples.forEachIndexed { i, text ->
            val id = (i + 1).toLong()
            insert(id, 7L, text)
            val meta = dao.contentMeta(id)!!
            val cp = text.codePointCount(0, text.length)
            assertEquals("码点总数不符：$text", cp, meta.codePointTotal)
            assertEquals("补充平面字符数不符：$text", text.length - cp, meta.supplementaryTotal)
            assertEquals(text.length, meta.utf16Total)
            assertEquals(7L, meta.sessionId)
        }
    }

    /** 前缀 UTF-16 长度：对随机混排文本逐码点比对（偏移换算的基础）。 */
    @Test
    fun `prefix utf16 length matches kotlin for every code point count`() = runBlocking {
        val random = Random(20261116)
        val alphabet = listOf("a", "中", "😀", "🚀", "，", "Z", "🧠", "é")
        val text = buildString { repeat(400) { append(alphabet[random.nextInt(alphabet.size)]) } }
        insert(1L, 7L, text)
        val dao = SqliteDao()
        val totalCp = text.codePointCount(0, text.length)
        for (cp in 0..totalCp) {
            val expected = if (cp == 0) 0 else text.offsetByCodePoints(0, cp)
            assertEquals("前缀长度不符 cp=$cp", expected, dao.prefixUtf16Length(1L, 7L, cp))
        }
    }

    /** 范围读取：substr 的码点语义与 Kotlin 按码点切片一致。 */
    @Test
    fun `content range matches code point slicing on real sqlite`() = runBlocking {
        val text = "中a😀b🚀c".repeat(50)
        insert(1L, 7L, text)
        val dao = SqliteDao()
        val totalCp = text.codePointCount(0, text.length)
        for (start in listOf(1, 2, 3, 7, 20, totalCp)) {
            for (count in listOf(1, 2, 5, 12)) {
                val begin = text.offsetByCodePoints(0, start - 1)
                val remaining = text.codePointCount(begin, text.length)
                val end = text.offsetByCodePoints(begin, count.coerceAtMost(remaining))
                assertEquals("start=$start count=$count", text.substring(begin, end), dao.contentRange(1L, 7L, start, count))
            }
        }
    }

    /**
     * 端到端：真实 RecallHistoryTool + 真实 SQLite，逐页拼回必须与原文逐字一致。
     * 任何一次全量读取都会触发代理抛错，测试直接失败。
     */
    @Test
    fun `recall history pages reassemble exactly through real sqlite`() = runBlocking {
        val original = "日志行 log line 中文 😀 混排\n".repeat(1_200)
        insert(41L, 7L, original)
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val assembled = StringBuilder()
        var offset = 0
        var pages = 0
        while (pages++ < 200) {
            val page = tool.invoke(buildJsonObject {
                put("full_result_ref", "msg#41")
                put("offset", offset)
                put("max_chars", 1_000)
            })
            assertFalse("offset=$offset 被拒绝：${page.text}", page.isError)
            val meta = metaOf(page.text)
            val start = meta.currentRange!!.substringBefore('–').toInt()
            val end = meta.currentRange!!.substringAfter('–').toInt()
            assertEquals(offset, start)
            assertEquals(original.length, meta.totalCount)
            assembled.append(original, start, end)
            if (!meta.hasMore) break
            offset = meta.extensions["next_offset"]!!.toInt()
            assertTrue(offset > start)
        }
        assertEquals(original, assembled.toString())
        assertTrue("必须真的分了多页", pages > 5)
    }

    /** 游标续读在真实 SQLite 上同样成立，且跨会话/跨结果一律拒绝。 */
    @Test
    fun `cursor continuation works on real sqlite and cross session is refused`() = runBlocking {
        val original = "x中😀".repeat(3_000)
        insert(41L, 7L, original)
        insert(42L, 8L, "别的会话的机密内容")
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val first = tool.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", 2_000) })
        val cursor = metaOf(first.text).extensions["next_cursor"]!!
        val second = tool.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor); put("max_chars", 2_000) })
        assertFalse(second.isError)
        assertEquals("2000–4000", metaOf(second.text).currentRange)
        val cross = tool.invoke(buildJsonObject { put("full_result_ref", "msg#42") })
        assertTrue(cross.isError)
        assertFalse("不得泄露其他会话正文", cross.text.contains("机密内容"))
        val crossCursor = tool.invoke(buildJsonObject { put("full_result_ref", "msg#42"); put("cursor", cursor) })
        assertTrue(crossCursor.isError)
    }

    /** 大结果：单次读入量必须有界（真实 SQL 层证据，不是内存切片）。 */
    @Test
    fun `large result page read stays bounded on real sqlite`() = runBlocking {
        val huge = "巨量输出 ".repeat(200_000) // 1_000_000 字符
        insert(41L, 7L, huge)
        val dao = SqliteDao()
        val meta = dao.contentMeta(41L)!!
        assertEquals(huge.codePointCount(0, huge.length), meta.codePointTotal)
        val pageChars = 6_000
        val fetched = dao.contentRange(41L, 7L, 100_001, pageChars)!!
        assertTrue("SQL 单次读入量必须有界：${fetched.length}", fetched.length <= 2 * pageChars)
        val chunk = chunkHistoryContent(fetched, 0, pageChars)!!
        assertEquals(pageChars, chunk.text.length)
        // 与 Kotlin 参考实现逐字一致
        val begin = huge.offsetByCodePoints(0, 100_000)
        assertEquals(huge.substring(begin, begin + pageChars), chunk.text)
    }

    /** 有界预览检索：真实 SQL 只回传窗口，不回传完整正文。 */
    @Test
    fun `search preview window is bounded on real sqlite`() = runBlocking {
        val content = "前缀".repeat(30_000) + "NEEDLE" + "后缀".repeat(30_000)
        insert(41L, 7L, content)
        val dao = SqliteDao()
        val hits = dao.searchSessionPreviews(
            sessionId = 7L, pattern = "%NEEDLE%", needle = "NEEDLE",
            backoff = 100, windowChars = 600, limit = 15
        )
        assertEquals(1, hits.size)
        val hit = hits.single()
        assertTrue("窗口必须有界：${hit.window.length}", hit.window.length <= 600)
        assertTrue(hit.window.contains("NEEDLE"))
        assertTrue(hit.windowStartCp > 1)
        assertEquals(content.codePointCount(0, content.length), hit.codePointTotal)
        // 其他会话不得命中
        insert(42L, 8L, "NEEDLE 在别的会话")
        val again = dao.searchSessionPreviews(7L, "%NEEDLE%", "NEEDLE", 100, 600, 15)
        assertEquals(1, again.size)
    }

    /** 工具级搜索预览同样走有界 SQL（端到端）。 */
    @Test
    fun `recall history search returns bounded preview through real sqlite`() = runBlocking {
        insert(41L, 7L, "开头".repeat(20_000) + "关键字" + "结尾".repeat(20_000))
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val result = tool.invoke(buildJsonObject { put("query", "关键字") })
        assertFalse(result.isError)
        assertTrue(result.text.contains("msg#41"))
        assertTrue("预览必须有界：${result.text.length}", result.text.length < 2_000)
    }

    /**
     * 搜索预览语义回归（二次完善 Batch 6）：有界 SQL 预览与「全量扫描」参考实现
     * 必须同命中、同顺序、同窗口——不得因为改成 SQL 而丢命中/漏匹配/顺序错。
     * 参考实现只存在于测试里，主链路仍然只走有界 SQL。
     */
    @Test
    fun `search preview semantics match full scan reference`() = runBlocking {
        val contents = listOf(
            "Error: NEEDLE at start", "前缀 中文needle混排 后缀", "no match here",
            "needle".repeat(3) + "尾部", "NEEDLE 大写开头", "😀😀needle 在补充平面之后",
            "小写 needle 居中 " + "尾".repeat(500), "NeEdLe 混合大小写", "另一个会话不算数"
        )
        contents.forEachIndexed { i, c -> insert((i + 1).toLong(), 7L, c) }
        insert(99L, 8L, "needle 在别的会话") // 不得命中
        val dao = SqliteDao()
        for (keyword in listOf("needle", "NEEDLE", "NeEdLe")) {
            val sqlHits = dao.searchSessionPreviews(7L, "%$keyword%", keyword, 20, 120, 15)
            // 全量扫描参考：与主链路内存实现同一份语义（同码点口径、同 ASCII 折叠）
            val entities = contents.mapIndexed { i, c ->
                com.mobileagent.model.MessageEntity(
                    id = (i + 1).toLong(), sessionId = 7L, role = "tool", content = c,
                    toolCallsJson = null, toolCallId = null, name = "run_shell", model = null,
                    status = "ok", createdAt = (i + 1).toLong()
                )
            }
            val refHits = MessageContentPaging.previews(entities, 7L, "%$keyword%", keyword, 20, 120, 15)
            assertEquals("命中数量不一致 kw=$keyword", refHits.size, sqlHits.size)
            assertEquals("命中 id/顺序不一致 kw=$keyword", refHits.map { it.id }, sqlHits.map { it.id })
            refHits.zip(sqlHits).forEach { (ref, sql) ->
                assertEquals("窗口起点不一致 id=${ref.id}", ref.windowStartCp, sql.windowStartCp)
                assertEquals("窗口内容不一致 id=${ref.id}", ref.window, sql.window)
                assertEquals("码点总数不一致 id=${ref.id}", ref.codePointTotal, sql.codePointTotal)
            }
            assertTrue("必须有命中 kw=$keyword", sqlHits.isNotEmpty())
            assertFalse("其他会话不得命中", sqlHits.any { it.id == 99L })
        }
    }

    /** 中文关键词（LIKE 对非 ASCII 大小写敏感）：SQL 与参考实现同样一致。 */
    @Test
    fun `cjk search preview semantics match reference`() = runBlocking {
        insert(1L, 7L, "开头".repeat(100) + "关键字" + "结尾".repeat(100))
        insert(2L, 7L, "无关内容")
        insert(3L, 7L, "关键字在开头" + "长尾".repeat(300))
        val dao = SqliteDao()
        val sqlHits = dao.searchSessionPreviews(7L, "%关键字%", "关键字", 30, 200, 15)
        // 按时间倒序（createdAt DESC, id DESC）：id=3 的 createdAt 更大，排在前面。
        assertEquals(listOf(3L, 1L), sqlHits.map { it.id })
        assertTrue(sqlHits.all { it.window.contains("关键字") })
        assertTrue(sqlHits.all { it.window.length <= 200 })
    }

    /** 补充平面字符（𠮷 U+20BB7 等）：真实 SQLite 逐页拼回逐字一致。 */
    @Test
    fun `supplementary plane paging reassembles exactly on real sqlite`() = runBlocking {
        val original = "a𠮷中😀𝄞z".repeat(3_000) // 混合 BMP / 补充平面 / CJK
        insert(41L, 7L, original)
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val assembled = StringBuilder()
        var offset = 0
        var pages = 0
        while (true) {
            val result = tool.invoke(buildJsonObject {
                put("full_result_ref", "msg#41"); put("offset", offset); put("max_chars", 2_000)
            })
            assertFalse(result.isError)
            val meta = metaOf(result.text)
            val start = meta.currentRange!!.substringBefore('–').toInt()
            val end = meta.currentRange!!.substringAfter('–').toInt()
            // 直接校验交付正文逐字一致（不是只按 range 从原文抄）
            val body = result.text.substringAfter("）：\n").take(end - start)
            assertEquals(original.substring(start, end), body)
            assembled.append(body)
            pages++
            if (!meta.hasMore) break
            offset = meta.extensions["next_offset"]!!.toInt()
            assertTrue("页数失控", pages < 100)
        }
        assertEquals(original, assembled.toString())
        assertTrue(pages > 5)
    }

    /** 会话绑定在 SQL 层生效：错误会话的范围/前缀读取直接空手而归（与不存在一致）。 */
    @Test
    fun `range and prefix reads are session bound in sql`() = runBlocking {
        insert(41L, 7L, "机密内容".repeat(100))
        val dao = SqliteDao()
        assertEquals(null, dao.contentRange(41L, 8L, 1, 100))
        assertEquals(null, dao.prefixUtf16Length(41L, 8L, 10))
        assertEquals(null, dao.contentRange(999L, 7L, 1, 100))
        assertEquals(null, dao.prefixUtf16Length(999L, 7L, 10))
        // 正确会话照常
        assertEquals("机密内容", dao.contentRange(41L, 7L, 1, 4))
        assertEquals(4, dao.prefixUtf16Length(41L, 7L, 4))
    }

    /** 非法/超界参数：越界 offset、负 offset、超大 max_chars 都不得崩溃或全量读。 */
    @Test
    fun `illegal and oversized paging params are safe on real sqlite`() = runBlocking {
        insert(41L, 7L, "x".repeat(10_000))
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val beyond = tool.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("offset", 999_999) })
        assertTrue("越界 offset 必须拒绝", beyond.isError)
        val negative = tool.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("offset", -1) })
        assertTrue(negative.isError)
        val huge = tool.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", Int.MAX_VALUE) })
        assertFalse(huge.isError)
        val meta = metaOf(huge.text)
        assertTrue("单页上限必须生效：${meta.returnedCount}", meta.returnedCount!! <= 12_000)
    }

    /** 空消息：明确收尾而不是错误，也不得有内容。 */
    @Test
    fun `empty message paging terminates cleanly on real sqlite`() = runBlocking {
        insert(41L, 7L, "")
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val result = tool.invoke(buildJsonObject { put("full_result_ref", "msg#41") })
        assertFalse(result.isError)
        val meta = metaOf(result.text)
        assertEquals(0, meta.totalCount)
        assertFalse(meta.hasMore)
    }

    /**
     * 检索排序回归 1：命中数超过 limit 时，最新命中不得被截断丢掉。
     *
     * 旧实现 `ORDER BY id ASC LIMIT :limit` 只保留 id 最小的 N 条（且候选池曾放大到 limit*3），
     * 20 条命中 + limit=5 时 id=20 会被直接丢弃在 SQL 层。
     */
    @Test
    fun `search keeps newest hits when matches exceed candidate pool`() = runBlocking {
        for (i in 1..20) insert(i.toLong(), 7L, "命中 NEEDLE 第 $i 条", createdAt = i.toLong())
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val result = tool.invoke(buildJsonObject { put("query", "NEEDLE"); put("limit", 5) })
        assertFalse(result.isError)
        val ids = Regex("""\[msg#(\d+) """).findAll(result.text).map { it.groupValues[1].toLong() }.toList()
        assertEquals("必须返回 limit 条", 5, ids.size)
        assertTrue("最新命中（id=20）不得被候选池截断丢弃：$ids", ids.contains(20L))
        assertEquals("必须按时间倒序：$ids", listOf(20L, 19L, 18L, 17L, 16L), ids)
    }

    /**
     * 检索排序回归 2：id 与 createdAt 逆序（时钟回拨/改机）时仍按 createdAt 倒序。
     *
     * 造两条：id=1 但 createdAt=9000（更新），id=2 但 createdAt=1000（更旧）。
     * 按 id 倒序会错把 id=2 排前；正确行为是按 createdAt 倒序 → id=1 在前。
     */
    @Test
    fun `search orders by createdAt not by id when they disagree`() = runBlocking {
        insert(1L, 7L, "命中 NEEDLE 但时间较新", createdAt = 9_000L)
        insert(2L, 7L, "命中 NEEDLE 但时间较旧", createdAt = 1_000L)
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val result = tool.invoke(buildJsonObject { put("query", "NEEDLE") })
        assertFalse(result.isError)
        val ids = Regex("""\[msg#(\d+) """).findAll(result.text).map { it.groupValues[1].toLong() }.toList()
        assertEquals("必须按 createdAt 倒序（不是 id 倒序）", listOf(1L, 2L), ids)
    }

    /**
     * 检索排序回归 3：同一 createdAt 下用 id 倒序 tie-break；limit=10（MAX_LIMIT）边界。
     *
     * 造 30 条同 createdAt 命中，limit=10（MAX_LIMIT）下验证截断边界与 tie-break 均稳定。
     */
    @Test
    fun `search ties break by id desc and limit max boundary holds`() = runBlocking {
        for (i in 1..30) insert(i.toLong(), 7L, "同刻命中 NEEDLE 第 $i 条", createdAt = 5_000L)
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val result = tool.invoke(buildJsonObject { put("query", "NEEDLE"); put("limit", 10) })
        assertFalse(result.isError)
        val ids = Regex("""\[msg#(\d+) """).findAll(result.text).map { it.groupValues[1].toLong() }.toList()
        assertEquals("limit=10 必须返回 10 条", 10, ids.size)
        assertEquals("同 createdAt 按 id 倒序 tie-break", (30L downTo 21L).toList(), ids)
    }

    /**
     * 检索标注：`id <= summaryUpToId` 的命中带 `[已出上下文]` 前缀，且水位不影响排序。
     *
     * 摘要水位只用于标注（哪些消息已被摘要路径裁出回灌窗口），排序键仍是纯时间倒序：
     * 旧消息即使带标记也不得被顶到最新消息之前。
     */
    @Test
    fun `out of context marker is annotation only and never reorders hits`() = runBlocking {
        insert(1L, 7L, "命中 NEEDLE 旧消息", createdAt = 1_000L)
        insert(2L, 7L, "命中 NEEDLE 新消息", createdAt = 2_000L)
        val tool = RecallHistoryTool(
            SqliteDao(),
            sessionIdProvider = { 7L },
            summaryUpToIdProvider = { 1L }
        )
        val result = tool.invoke(buildJsonObject { put("query", "NEEDLE") })
        assertFalse(result.isError)
        val lines = result.text.lines().filter { it.startsWith("[msg#") }
        assertEquals("必须按时间倒序，水位不改变顺序", listOf(2L, 1L), lines.map {
            Regex("""^\[msg#(\d+) """).find(it)!!.groupValues[1].toLong()
        })
        assertFalse("新消息不在摘要水位内，不得带标记", lines[0].contains("[已出上下文]"))
        assertTrue("旧消息已出上下文，必须带标记：${lines[1]}", lines[1].contains("[已出上下文]"))
    }

    /** 未发生摘要压缩（summaryUpToId = null）时不得出现任何 `[已出上下文]` 标记。 */
    @Test
    fun `no out of context marker when summary watermark is absent`() = runBlocking {
        insert(1L, 7L, "命中 NEEDLE 旧消息", createdAt = 1_000L)
        val tool = RecallHistoryTool(SqliteDao(), sessionIdProvider = { 7L })
        val result = tool.invoke(buildJsonObject { put("query", "NEEDLE") })
        assertFalse(result.isError)
        assertFalse(result.text.contains("[已出上下文]"))
    }
}
