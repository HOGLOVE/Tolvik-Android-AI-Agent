package com.mobileagent.agent

import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.SESSION_KIND_USER
import com.mobileagent.model.SessionEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 子代理会话保底清理（1.23.108，批次 B-4）。
 *
 * ## 为什么必须测「不碰用户会话」
 *
 * 清理是**自动执行**的（每次子代理跑完在 finally 里触发），用户没有任何确认机会。
 * 一旦过滤条件写漏，就是「用户的聊天记录在后台被静默删掉」——
 * 这种缺陷上线后极难追查，所以边界必须在这里钉死。
 */
class SubAgentSessionPrunerTest {

    private suspend fun seedSubAgents(store: InMemoryChatStore, count: Int): List<Long> =
        (1..count).map { i ->
            store.sessionDao.insert(
                SessionEntity(
                    title = "子代理$i", createdAt = i.toLong(), updatedAt = i.toLong(),
                    kind = SESSION_KIND_SUBAGENT
                )
            )
        }

    @Test
    fun `超过保留数时删掉最旧的`() = runTest {
        val store = InMemoryChatStore()
        val ids = seedSubAgents(store, 10)
        val pruner = SubAgentSessionPruner(store.sessionDao, store.messageDao, keep = 3)

        val (sessions, _) = pruner.prune()

        assertEquals(7, sessions)
        // 保留末尾 3 条（最新的）
        assertEquals(ids.takeLast(3), store.sessionDao.idsOfKind(SESSION_KIND_SUBAGENT))
    }

    @Test
    fun `未超过保留数时什么都不做`() = runTest {
        val store = InMemoryChatStore()
        seedSubAgents(store, 2)
        val pruner = SubAgentSessionPruner(store.sessionDao, store.messageDao, keep = 5)

        assertEquals(0 to 0, pruner.prune())
        assertEquals(2, store.sessionDao.countOfKind(SESSION_KIND_SUBAGENT))
    }

    @Test
    fun `绝不删用户主会话`() = runTest {
        // 最关键的一条：清理是自动的，删错就是静默丢用户数据
        val store = InMemoryChatStore()
        val userIds = (1..5).map { i ->
            store.sessionDao.insert(
                SessionEntity(
                    title = "我的聊天$i", createdAt = i.toLong(), updatedAt = i.toLong(),
                    kind = SESSION_KIND_USER
                )
            )
        }
        seedSubAgents(store, 5)
        val pruner = SubAgentSessionPruner(store.sessionDao, store.messageDao, keep = 1)

        pruner.prune()

        // 用户会话一条不少
        userIds.forEach { id ->
            assertTrue("用户会话 $id 被误删", store.sessionDao.findById(id) != null)
        }
        assertEquals(5, store.sessionDao.countOfKind(SESSION_KIND_USER))
        assertEquals(1, store.sessionDao.countOfKind(SESSION_KIND_SUBAGENT))
    }

    @Test
    fun `删除会话时连带删掉其消息`() = runTest {
        // messages 虽有 ON DELETE CASCADE，但 Room 默认不开启外键强制，
        // 不显式删就会留下永远查不到的孤儿行
        val store = InMemoryChatStore()
        val ids = seedSubAgents(store, 4)
        val oldId = ids.first()
        store.messageDao.insert(
            com.mobileagent.model.MessageEntity(
                sessionId = oldId, role = "user", content = "旧消息",
                toolCallsJson = null, toolCallId = null, name = null, model = null,
                status = "ok", createdAt = 1L
            )
        )

        SubAgentSessionPruner(store.sessionDao, store.messageDao, keep = 1).prune()

        assertEquals(0, store.messageDao.bySession(oldId).size)
    }

    @Test
    fun `空库调用不报错`() = runTest {
        val store = InMemoryChatStore()
        assertEquals(0 to 0, SubAgentSessionPruner(store.sessionDao, store.messageDao, keep = 5).prune())
    }

    @Test
    fun `默认保留条数是 50`() {
        assertEquals(50, SubAgentSessionPruner.DEFAULT_KEEP)
    }
}
