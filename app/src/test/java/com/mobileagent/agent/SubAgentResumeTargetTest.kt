package com.mobileagent.agent

import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.SESSION_KIND_USER
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.TokenStatEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `resume` 目标会话的准入校验（1.23.108，批次 B-3）。
 *
 * ## 为什么要单独测这一段
 *
 * `resume` 的值来自**模型自由生成**——它可能填对，也可能随手填一个数字。
 * 校验写错的后果不是「功能不好用」，而是**把子代理的整段消息写进用户的会话**，
 * 属于数据污染，人工验收根本发现不了（用户只会觉得「我的会话怎么多了几段怪内容」）。
 *
 * 所以这里把 [SubAgentRunner.resolvableResumeTarget] 的三道闸门逐条钉死。
 */
class SubAgentResumeTargetTest {

    /**
     * 直接构造 [SubAgentRunner] 需要一堆依赖；这里只测纯判定逻辑，
     * 用一个最小构造的实例即可——`resolvableResumeTarget` 不碰任何其它字段。
     */
    private fun runner(): SubAgentRunner = SubAgentRunner(
        registryProvider = { ToolRegistry { emptyList() } },
        tokenStatDao = NoopTokenStatDao()
    )

    private suspend fun persistentWith(session: SessionEntity?): Pair<PersistentChatStore, Long?> {
        val mem = InMemoryChatStore()
        val id = session?.let { mem.sessionDao.insert(it) }
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, null)
        return store to id
    }

    @Test
    fun `子代理会话可续跑`() = runTest {
        val (store, id) = persistentWith(
            SessionEntity(title = "子代理", createdAt = 1L, updatedAt = 1L, kind = SESSION_KIND_SUBAGENT)
        )
        assertEquals(id, runner().resolvableResumeTarget(store, id))
    }

    @Test
    fun `用户主会话不可作为续跑目标`() = runTest {
        // 核心断言：这是防数据污染的那一条
        val (store, id) = persistentWith(
            SessionEntity(title = "我的聊天", createdAt = 1L, updatedAt = 1L, kind = SESSION_KIND_USER)
        )
        assertNull(runner().resolvableResumeTarget(store, id))
    }

    @Test
    fun `不存在的会话 id 返回 null`() = runTest {
        val (store, _) = persistentWith(null)
        assertNull(runner().resolvableResumeTarget(store, 9999L))
    }

    @Test
    fun `内存 store 一律不可续跑`() = runTest {
        // 内存版每次 run 都是新 store，目标会话不在其中
        val mem = InMemoryChatStore()
        val id = mem.sessionDao.insert(
            SessionEntity(title = "子代理", createdAt = 1L, updatedAt = 1L, kind = SESSION_KIND_SUBAGENT)
        )
        assertNull(runner().resolvableResumeTarget(mem, id))
    }

    @Test
    fun `null 与非法 id 返回 null`() = runTest {
        val (store, _) = persistentWith(null)
        val r = runner()
        assertNull(r.resolvableResumeTarget(store, null))
        assertNull(r.resolvableResumeTarget(store, 0L))
        assertNull(r.resolvableResumeTarget(store, -1L))
    }

    /** 本测试不记 token 账，全部空实现。 */
    private class NoopTokenStatDao : TokenStatDao {
        override suspend fun since(since: Long): List<TokenStatEntity> = emptyList()
        override suspend fun all(): List<TokenStatEntity> = emptyList()
        override suspend fun page(limit: Int, offset: Int): List<TokenStatEntity> = emptyList()
        override suspend fun count(): Int = 0
        override suspend fun insert(stat: TokenStatEntity): Long = 1
        override suspend fun insertAll(items: List<TokenStatEntity>) = Unit
        override suspend fun deleteById(id: Long): Int = 0
        override suspend fun deleteSince(since: Long): Int = 0
        override suspend fun deleteByModel(model: String, since: Long): Int = 0
        override suspend fun deleteByProviderKey(key: String, since: Long): Int = 0
        override suspend fun before(before: Long): List<TokenStatEntity> = emptyList()
        override suspend fun deleteBefore(before: Long): Int = 0
        override suspend fun clear() = Unit
    }
}
