package com.mobileagent

import com.mobileagent.agent.InMemoryChatStore
import com.mobileagent.agent.SubAgentSessionPruner
import com.mobileagent.data.export.EXPORT_REDACTED
import com.mobileagent.data.export.redactExportSecrets
import com.mobileagent.model.QuickPrompt
import com.mobileagent.ui.settings.screens.QuickPromptListSaver
import androidx.compose.runtime.saveable.SaverScope
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.util.CacheCleaner
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第五轮深度审计回归测试：
 * 1. 会话导出脱敏覆盖现代 sk-proj- / sk-ant- / Bearer 令牌且幂等；
 * 2. ChatRepository 删除会话/子代理/截断消息及 SubAgentSessionPruner 同步清理 tool_calls，不留孤儿行；
 * 3. SubAgentSessionPruner 透传 CancellationException；
 * 4. CacheCleaner.clear 返回值恒为非负。
 */
class AuditRound5RegressionTest {

    @Test
    fun `redactExportSecrets masks modern OpenAI Anthropic keys and Bearer tokens idempotently`() {
        val openAiProj = "sk-proj-AbCdEf1234567890_xyz-9876543210"
        val anthropic = "sk-ant-api03-AbCdEf1234567890-xyz_9876543210"
        val bearer = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig"
        val raw = "OpenAI=$openAiProj\nAnthropic=$anthropic\nAuthorization: Bearer $bearer\nheader: bearer $bearer"

        val redacted = redactExportSecrets(raw)

        assertFalse(redacted.contains("sk-proj-"))
        assertFalse(redacted.contains("sk-ant-"))
        assertFalse(redacted.contains("eyJhbGci"))
        assertTrue(redacted.contains("OpenAI=$EXPORT_REDACTED"))
        assertTrue(redacted.contains("Anthropic=$EXPORT_REDACTED"))
        assertTrue(redacted.contains("Authorization: Bearer $EXPORT_REDACTED"))
        assertTrue(redacted.contains("header: bearer $EXPORT_REDACTED"))
        // 幂等：二次脱敏结果完全一致
        assertEquals(redacted, redactExportSecrets(redacted))
    }

    @Test
    fun `deleteSession and deleteMessages remove associated tool calls and purgeOrphanToolCalls cleans leftovers`() = runBlocking {
        val store = InMemoryChatStore()
        val repo = ChatRepository(store.sessionDao, store.messageDao, store.toolCallDao)

        val parentId = store.sessionDao.insert(SessionEntity(title = "Parent", createdAt = 1L, updatedAt = 1L))
        val childId = store.sessionDao.insert(
            SessionEntity(
                title = "Sub",
                createdAt = 2L,
                updatedAt = 2L,
                kind = SESSION_KIND_SUBAGENT,
                parentSessionId = parentId
            )
        )
        val keeperId = store.sessionDao.insert(SessionEntity(title = "Keeper", createdAt = 3L, updatedAt = 3L))

        val parentMsg = store.messageDao.insert(msg(parentId, "p"))
        val childMsg = store.messageDao.insert(msg(childId, "c"))
        val keepMsg1 = store.messageDao.insert(msg(keeperId, "k1"))
        val keepMsg2 = store.messageDao.insert(msg(keeperId, "k2"))
        val keepMsg3 = store.messageDao.insert(msg(keeperId, "k3"))

        store.toolCallDao.insert(call(parentMsg, "t_parent"))
        store.toolCallDao.insert(call(childMsg, "t_child"))
        store.toolCallDao.insert(call(keepMsg1, "t_k1"))
        store.toolCallDao.insert(call(keepMsg2, "t_k2"))
        store.toolCallDao.insert(call(keepMsg3, "t_k3"))
        // 人工塞一条指向不存在消息的孤儿 tool_call
        store.toolCallDao.insert(call(99999L, "t_orphan"))

        repo.deleteSession(parentId)
        val afterParentDelete = store.toolCallDao.all().map { it.name }.toSet()
        assertFalse("t_parent" in afterParentDelete)
        assertFalse("t_child" in afterParentDelete)
        assertTrue("t_k1" in afterParentDelete)

        // deleteMessagesAfter(keeperId, keepMsg2) 应清掉 keepMsg3 对应的 t_k3
        repo.deleteMessagesAfter(keeperId, keepMsg2)
        val afterTruncateAfter = store.toolCallDao.all().map { it.name }.toSet()
        assertFalse("t_k3" in afterTruncateAfter)
        assertTrue("t_k2" in afterTruncateAfter)

        // deleteMessagesFrom(keeperId, keepMsg2) 应清掉 keepMsg2 对应的 t_k2，保留 t_k1
        repo.deleteMessagesFrom(keeperId, keepMsg2)
        val afterTruncateFrom = store.toolCallDao.all().map { it.name }.toSet()
        assertFalse("t_k2" in afterTruncateFrom)
        assertTrue("t_k1" in afterTruncateFrom)

        // 启动对账清孤儿
        assertEquals(1, repo.purgeOrphanToolCalls())
        assertEquals(listOf("t_k1"), store.toolCallDao.all().map { it.name })
    }

    @Test
    fun `SubAgentSessionPruner removes tool calls of pruned subagents and rethrows CancellationException`() = runBlocking {
        val store = InMemoryChatStore()
        val s1 = store.sessionDao.insert(SessionEntity(title = "S1", createdAt = 1L, updatedAt = 1L, kind = SESSION_KIND_SUBAGENT))
        val s2 = store.sessionDao.insert(SessionEntity(title = "S2", createdAt = 2L, updatedAt = 2L, kind = SESSION_KIND_SUBAGENT))
        val m1 = store.messageDao.insert(msg(s1, "m1"))
        val m2 = store.messageDao.insert(msg(s2, "m2"))
        store.toolCallDao.insert(call(m1, "old_call"))
        store.toolCallDao.insert(call(m2, "new_call"))

        val pruner = SubAgentSessionPruner(store.sessionDao, store.messageDao, keep = 1, toolCallDao = store.toolCallDao)
        val (deletedSessions, deletedMessages) = pruner.prune()

        assertEquals(1, deletedSessions)
        assertEquals(1, deletedMessages)
        assertEquals(listOf("new_call"), store.toolCallDao.all().map { it.name })

        // 验证 CancellationException 不被吞掉
        val cancellingPruner = SubAgentSessionPruner(
            sessionDao = object : com.mobileagent.data.db.SessionDao by store.sessionDao {
                override suspend fun countOfKind(kind: String): Int = throw CancellationException("cancelled")
            },
            messageDao = store.messageDao,
            keep = 1,
            toolCallDao = store.toolCallDao
        )
        var caughtCancellation = false
        try {
            cancellingPruner.prune()
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
    }

    @Test
    fun `CacheCleaner clear cleans files and never returns negative bytes`() {
        val tempDir = Files.createTempDirectory("cache_cleaner_r5").toFile()
        try {
            val file = File(tempDir, "temp.bin").apply { writeBytes(ByteArray(128)) }
            assertTrue(file.exists())
            val freed = CacheCleaner.clear(listOf(tempDir))
            assertEquals(128L, freed)
            assertFalse(file.exists())
            // 空目录再次清理返回 0，绝不为负
            assertEquals(0L, CacheCleaner.clear(listOf(tempDir)))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `QuickPromptListSaver round trips non-empty prompt list without Parcelable`() {
        val prompts = listOf(
            QuickPrompt(title = "检查bug", body = "# 任务\n对 /workspace 的 Tolvik 做一轮审查"),
            QuickPrompt(title = "同步", body = "更新工作区并发 apk 包和源码包")
        )
        val saved = with(QuickPromptListSaver) { SaverScope { true }.save(prompts) }
        val restored = QuickPromptListSaver.restore(saved!!)
        assertEquals(prompts, restored)
    }

    private fun msg(sessionId: Long, content: String) = MessageEntity(
        sessionId = sessionId,
        role = ROLE_ASSISTANT,
        content = content,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = 1L
    )

    private fun call(messageId: Long, name: String) = ToolCallEntity(
        messageId = messageId,
        name = name,
        argsJson = "{}",
        resultText = "ok",
        ok = true,
        elapsedMs = 10L,
        createdAt = 1L
    )
}
