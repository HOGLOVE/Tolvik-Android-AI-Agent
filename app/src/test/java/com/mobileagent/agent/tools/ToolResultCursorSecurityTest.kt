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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 游标内容版本绑定与拒绝口径（二次完善任务书 Batch 2 / Batch 3）。
 *
 * 核心不变式：
 * - 游标绑定 messageId + sessionId + **全文内容哈希** + offset；
 *   等长替换（"abcdef"→"uvwxyz"）也必须让旧游标失效——长度对指纹做不到这一点；
 * - 内容未变时续读必须照常工作（不能因噎废食把正常续读也拒了）；
 * - 篡改任一字段、伪造、过期（消息删除）一律安全拒绝；
 * - **跨会话引用与不存在引用返回完全相同的外部拒绝文案**（除 id 本身），
 *   不得成为「该 id 是否存在于别的会话」的探测口。
 */
class ToolResultCursorSecurityTest {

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

    private fun tool(dao: MessageDao, sessionId: Long = 7L) =
        RecallHistoryTool(dao, sessionIdProvider = { sessionId })

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("分页结果必须带结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    private fun firstPageCursor(dao: MessageDao, sessionId: Long = 7L): String {
        val first = runBlocking {
            tool(dao, sessionId).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("max_chars", 3_000) })
        }
        assertFalse(first.isError)
        return metaOf(first.text).extensions["next_cursor"]!!
    }

    private fun decodeRaw(cursor: String): String =
        String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8)

    private fun encodeRaw(raw: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray(Charsets.UTF_8))

    /** 等长纯 ASCII 替换（长度对指纹的盲区）：旧游标必须失效，新首页必须可用。 */
    @Test
    fun `equal length ascii replacement invalidates old cursor`() = runBlocking {
        val store = storeWith("abcdef".repeat(1_500)) // 9000
        val t = tool(store.messageDao)
        val cursor = firstPageCursor(store.messageDao)
        val entity = store.messageDao.findById(41L)!!
        store.messageDao.update(entity.copy(content = "uvwxyz".repeat(1_500))) // 长度完全相同
        val stale = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) })
        assertTrue("等长 ASCII 替换后旧游标必须失效", stale.isError)
        assertTrue(stale.text.contains("cursor"))
        // 修改后的内容重新首页 → 新游标续读必须正常
        val fresh = firstPageCursor(store.messageDao)
        val ok = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", fresh) })
        assertFalse(ok.isError)
        assertTrue(ok.text.contains("3000–9000"))
    }

    /** 变长修改同样失效；且 offset 直读不受影响（内容版本只约束游标）。 */
    @Test
    fun `different length modification invalidates cursor but offset reads still work`() = runBlocking {
        val store = storeWith("abcdef".repeat(1_500))
        val t = tool(store.messageDao)
        val cursor = firstPageCursor(store.messageDao)
        val entity = store.messageDao.findById(41L)!!
        store.messageDao.update(entity.copy(content = "abcdefg".repeat(1_500)))
        val stale = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) })
        assertTrue(stale.isError)
        val byOffset = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("offset", 3_000); put("max_chars", 1_000) })
        assertFalse("offset 直读是显式重定位，不依赖旧内容版本", byOffset.isError)
    }

    /** 内容未变、其他消息被改动：本页游标必须照常续读。 */
    @Test
    fun `unchanged content continues after unrelated message edits`() = runBlocking {
        val store = storeWith("w".repeat(9_000))
        val cursor = firstPageCursor(store.messageDao)
        store.messageDao.insert(
            MessageEntity(
                id = 42L, sessionId = 7L, role = ROLE_TOOL, content = "别的结果".repeat(3_000),
                toolCallsJson = null, toolCallId = null, name = "x", model = null, status = STATUS_OK, createdAt = 42L
            )
        )
        val other = store.messageDao.findById(42L)!!
        store.messageDao.update(other.copy(content = "改来改去"))
        val ok = tool(store.messageDao).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) })
        assertFalse("无关消息变化不得影响本页续读", ok.isError)
        assertTrue(ok.text.contains("3000–9000"))
    }

    /** 篡改任一绑定字段（messageId / sessionId / hash / offset / 版本头）都必须拒绝。 */
    @Test
    fun `tampered cursor fields are all rejected`() = runBlocking {
        val store = storeWith("w".repeat(9_000))
        val t = tool(store.messageDao)
        val cursor = firstPageCursor(store.messageDao)
        val parts = decodeRaw(cursor).split("|")
        assertEquals("trc3", parts[0])
        val tampered = listOf(
            listOf("trc4", parts[1], parts[2], parts[3], parts[4]),          // 未知版本头
            listOf(parts[0], "42", parts[2], parts[3], parts[4]),            // 篡改 messageId
            listOf(parts[0], parts[1], "8", parts[3], parts[4]),             // 篡改 sessionId
            listOf(parts[0], parts[1], parts[2], ToolResultCursor.contentHash("forged"), parts[4]), // 篡改内容版本
            listOf(parts[0], parts[1], parts[2], parts[3], "-5"),            // 负偏移
            listOf(parts[0], parts[1], parts[2], parts[3], "abc"),           // 非数字偏移
            listOf(parts[0], parts[1], parts[2], "ZZ" + parts[3].drop(2), parts[4]), // 非法哈希格式
            listOf(parts[0], parts[1], parts[2], parts[3])                   // 缺字段
        )
        for (variant in tampered) {
            val forged = encodeRaw(variant.joinToString("|"))
            val result = t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", forged) })
            assertTrue("篡改游标必须拒绝：$variant", result.isError)
        }
        // 完全伪造（结构正确、哈希格式合法但内容对不上）
        val forged = ToolResultCursor.encode(41L, 3_000, 7L, ToolResultCursor.contentHash("not the content"))
        assertTrue(t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", forged) }).isError)
        // 非 base64 垃圾
        assertTrue(t.invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", "!!!not-base64!!!") }).isError)
    }

    /** 过期：消息删除后旧游标明确报过期，而不是静默空页。 */
    @Test
    fun `cursor expires when the message is deleted`() = runBlocking {
        val store = storeWith("w".repeat(9_000))
        val cursor = firstPageCursor(store.messageDao)
        store.messageDao.deleteFrom(7L, 41L)
        val result = tool(store.messageDao).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) })
        assertTrue(result.isError)
        assertTrue(result.text.contains("已过期或不存在"))
    }

    /** 跨会话引用与不存在引用：外部拒绝文案除 id 外必须逐字相同（无存在性探测口）。 */
    @Test
    fun `cross session and nonexistent refs produce identical rejection`() = runBlocking {
        val store = storeWith("别的会话的机密内容", sessionId = 8L, id = 41L)
        val t = tool(store.messageDao, sessionId = 7L)
        val crossSession = t.invoke(buildJsonObject { put("full_result_ref", "msg#41") })
        val nonexistent = t.invoke(buildJsonObject { put("full_result_ref", "msg#999") })
        assertTrue(crossSession.isError)
        assertTrue(nonexistent.isError)
        assertEquals(
            "拒绝文案不得区分「存在于别的会话」与「不存在」",
            crossSession.text.replace("41", "<id>"),
            nonexistent.text.replace("999", "<id>")
        )
        assertFalse(crossSession.text.contains("机密内容"))
    }

    /** 旧 message_id 入口的跨会话访问同样拒绝，且不回显正文。 */
    @Test
    fun `legacy message id path rejects cross session access`() = runBlocking {
        val store = storeWith("别的会话的机密内容", sessionId = 8L)
        val result = tool(store.messageDao, sessionId = 7L).invoke(buildJsonObject { put("message_id", 41) })
        assertTrue(result.isError)
        assertTrue(result.text.contains("未找到当前会话中的"))
        assertFalse(result.text.contains("机密内容"))
    }

    /**
     * 分页途中内容被并发修改：在第二页的 meta 读取之后、正文读取之前改写内容
     * （等长替换），游标校验必须发现版本不一致并拒绝，不得错位续读。
     */
    @Test
    fun `concurrent modification between meta and body read is rejected`() = runBlocking {
        val store = storeWith("w".repeat(9_000))
        val cursor = firstPageCursor(store.messageDao)
        var metaSeen = 0
        var mutated = false
        val racing = object : MessageDao by store.messageDao {
            override suspend fun contentMeta(id: Long): MessageContentMeta? {
                metaSeen++
                return store.messageDao.contentMeta(id)
            }

            override suspend fun contentRange(id: Long, sessionId: Long, startCp: Int, cpCount: Int): String? {
                if (metaSeen >= 1 && !mutated) {
                    mutated = true
                    val entity = store.messageDao.findById(41L)!!
                    store.messageDao.update(entity.copy(content = "v".repeat(9_000))) // 等长替换
                }
                return store.messageDao.contentRange(id, sessionId, startCp, cpCount)
            }

            override suspend fun searchSessionPreviews(
                sessionId: Long, pattern: String, needle: String, backoff: Int, windowChars: Int, limit: Int
            ): List<MessageSearchHit> = store.messageDao.searchSessionPreviews(sessionId, pattern, needle, backoff, windowChars, limit)
        }
        val result = tool(racing).invoke(buildJsonObject { put("full_result_ref", "msg#41"); put("cursor", cursor) })
        assertTrue("读途中内容被改写必须拒绝，不得错位续读", result.isError)
        assertTrue(mutated)
    }

    /** meta 与正文读取的会话口径一致：meta 归属校验失败时绝不发生正文读取。 */
    @Test
    fun `meta ownership failure prevents any body read`() = runBlocking {
        val store = storeWith("机密".repeat(5_000), sessionId = 8L)
        var bodyReads = 0
        val guarded = object : MessageDao by store.messageDao {
            override suspend fun contentRange(id: Long, sessionId: Long, startCp: Int, cpCount: Int): String? {
                bodyReads++
                return store.messageDao.contentRange(id, sessionId, startCp, cpCount)
            }

            override suspend fun prefixUtf16Length(id: Long, sessionId: Long, cpCount: Int): Int? {
                bodyReads++
                return store.messageDao.prefixUtf16Length(id, sessionId, cpCount)
            }
        }
        val result = tool(guarded, sessionId = 7L).invoke(buildJsonObject { put("full_result_ref", "msg#41") })
        assertTrue(result.isError)
        assertEquals("归属校验失败前不得读正文", 0, bodyReads)
    }
}