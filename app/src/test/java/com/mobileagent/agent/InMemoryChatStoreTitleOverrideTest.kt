package com.mobileagent.agent

import com.mobileagent.model.SESSION_TITLE_SOURCE_AUTO
import com.mobileagent.model.SESSION_TITLE_SOURCE_DEFAULT
import com.mobileagent.model.SESSION_TITLE_STATE_DONE
import com.mobileagent.model.SESSION_TITLE_STATE_PENDING
import com.mobileagent.model.SESSION_TITLE_STATE_USER
import com.mobileagent.model.SessionEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * 人工标题的「显式覆盖开关」（1.23.x 重新生成标题二次确认）语义测试。
 *
 * 测的是生产 DAO 的内存等价实现 [InMemoryChatStore.sessionDao]，因为两边 WHERE 条件必须一致：
 * 默认 [allowUserOverride]=false 时人工标题完全锁死，只有用户在确认弹窗里点了覆盖才放行。
 * 真实 SQL 的等价性由 SessionDao 的 KDoc + Room schema 保证，这里不跑 Gradle（主会话统一构建）。
 */
class InMemoryChatStoreTitleOverrideTest {

    /** 造一条「用户手动改过名」的会话：titleSource = "user"、titleState = "user"、已消耗过 3 次自动命名。 */
    private suspend fun newUserNamedSession(
        store: InMemoryChatStore,
        title: String = "我手动改的标题"
    ): Long = store.sessionDao.insert(
        SessionEntity(
            title = title,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            titleState = SESSION_TITLE_STATE_USER,
            titleSource = "user",
            titleAttempts = 3
        )
    )

    /** 造一条普通的自动命名候选会话（默认来源、pending、0 次）。 */
    private suspend fun newPendingSession(store: InMemoryChatStore): Long = store.sessionDao.insert(
        SessionEntity(
            title = "新会话",
            createdAt = 2_000L,
            updatedAt = 2_000L,
            titleState = SESSION_TITLE_STATE_PENDING,
            titleSource = SESSION_TITLE_SOURCE_DEFAULT,
            titleAttempts = 0
        )
    )

    @Test
    fun `人工标题默认拒绝重置且状态不变`() = runTest {
        val store = InMemoryChatStore()
        val id = newUserNamedSession(store)

        // 默认参数就是 allowUserOverride = false：长按菜单点了但没在弹窗里确认的情形
        val reset = store.sessionDao.resetTitleForRegeneration(id)

        assertEquals(0, reset)
        val after = store.sessionDao.findById(id)
        assertNotNull(after)
        assertEquals("我手动改的标题", after!!.title)
        assertEquals(SESSION_TITLE_STATE_USER, after.titleState)
        assertEquals("user", after.titleSource)
        assertEquals(3, after.titleAttempts)
    }

    @Test
    fun `显式覆盖时才允许重置人工标题`() = runTest {
        val store = InMemoryChatStore()
        val id = newUserNamedSession(store)

        val reset = store.sessionDao.resetTitleForRegeneration(id, allowUserOverride = true)

        assertEquals(1, reset)
        val after = store.sessionDao.findById(id)!!
        // 重置只动状态与次数，标题与来源保持原样（来源要等 commit 时才知道）
        assertEquals("我手动改的标题", after.title)
        assertEquals(SESSION_TITLE_STATE_PENDING, after.titleState)
        assertEquals("user", after.titleSource)
        assertEquals(0, after.titleAttempts)
    }

    @Test
    fun `人工标题默认拒绝提交_显式覆盖时才写入新标题`() = runTest {
        val store = InMemoryChatStore()
        val id = newUserNamedSession(store)

        // ① 默认 false：自动命名链路走的就是这条，必须一粒字节都不改
        val rejected = store.sessionDao.commitAutoTitle(
            id = id,
            title = "模型起的标题",
            source = SESSION_TITLE_SOURCE_AUTO,
            now = 3_000L
        )
        assertEquals(0, rejected)
        val untouched = store.sessionDao.findById(id)!!
        assertEquals("我手动改的标题", untouched.title)
        assertEquals(SESSION_TITLE_STATE_USER, untouched.titleState)
        assertEquals("user", untouched.titleSource)

        // ② 用户确认覆盖后：标题、状态、来源都换成新值，attempts 不动
        val committed = store.sessionDao.commitAutoTitle(
            id = id,
            title = "模型起的标题",
            source = SESSION_TITLE_SOURCE_AUTO,
            now = 3_000L,
            allowUserOverride = true
        )
        assertEquals(1, committed)
        val after = store.sessionDao.findById(id)!!
        assertEquals("模型起的标题", after.title)
        assertEquals(SESSION_TITLE_STATE_DONE, after.titleState)
        assertEquals(SESSION_TITLE_SOURCE_AUTO, after.titleSource)
        assertEquals(3_000L, after.updatedAt)
        assertEquals(3, after.titleAttempts)
    }

    @Test
    fun `自动链路对普通会话仍然照常提交`() = runTest {
        val store = InMemoryChatStore()
        val id = newPendingSession(store)

        // 这次改动没有把闸门开得更大：非人工会话的默认路径行为与改动前完全一致
        assertEquals(1, store.sessionDao.resetTitleForRegeneration(id))
        assertEquals(1, store.sessionDao.commitAutoTitle(id, "自动标题", SESSION_TITLE_SOURCE_AUTO, 4_000L))
        val after = store.sessionDao.findById(id)!!
        assertEquals("自动标题", after.title)
        assertEquals(SESSION_TITLE_STATE_DONE, after.titleState)
        assertEquals(SESSION_TITLE_SOURCE_AUTO, after.titleSource)
    }

    @Test
    fun `不存在的会话两种入口都返回 0`() = runTest {
        val store = InMemoryChatStore()
        assertEquals(0, store.sessionDao.resetTitleForRegeneration(999L))
        assertEquals(0, store.sessionDao.resetTitleForRegeneration(999L, allowUserOverride = true))
        assertEquals(0, store.sessionDao.commitAutoTitle(999L, "x", SESSION_TITLE_SOURCE_AUTO, 1L, true))
    }
}