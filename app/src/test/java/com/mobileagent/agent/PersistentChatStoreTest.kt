package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.ToolCallEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PersistentChatStore] 的行为测试（1.23.108，批次 B-1）。
 *
 * ## 为什么用 [InMemoryChatStore] 当 DAO 替身
 *
 * [PersistentChatStore] 的价值是「接真实 DAO」，但真实 DAO 是 Room 生成的、JVM 侧起不来
 * （需要 instrumentation 或 Robolectric，本项目两者都没有）。而 [InMemoryChatStore] 的
 * 三个匿名 DAO 已经**完整实现了同一组接口**，行为与 Room 版对齐（见其类内逐方法注释）。
 *
 * 于是这里做的是：把 InMemory 的 DAO 灌进 Persistent，验证 Persistent 自己的逻辑
 * ——会话绑定、快照缓存、取消路径的同步读取。**不宣称这等价于真 Room 集成测试**，
 * 那是 `androidTest` 的职责（见 HANDOVER §6.8）。
 */
class PersistentChatStoreTest {

    /** 造一个带数据的 store：1 个会话 + 1 条助手消息 + 2 次工具调用。 */
    private suspend fun seeded(): Pair<InMemoryChatStore, Long> {
        val mem = InMemoryChatStore()
        val sessionId = mem.sessionDao.insert(SessionEntity(title = "子代理会话", createdAt = 1L, updatedAt = 1L))
        val messageId = mem.messageDao.insert(
            MessageEntity(
                sessionId = sessionId, role = ROLE_ASSISTANT, content = "结论",
                toolCallsJson = null, toolCallId = null, name = null, model = null,
                status = STATUS_OK, createdAt = 1L
            )
        )
        mem.toolCallDao.insert(
            ToolCallEntity(
                messageId = messageId, toolCallId = "c1", name = "read_file",
                argsJson = "{}", resultText = "", ok = true, elapsedMs = 12, createdAt = 1L
            )
        )
        mem.toolCallDao.insert(
            ToolCallEntity(
                messageId = messageId, toolCallId = "c2", name = "write_file",
                argsJson = "{}", resultText = "", ok = false, elapsedMs = 7, createdAt = 2L
            )
        )
        return mem to sessionId
    }

    @Test
    fun `sessionId 返回绑定的会话`() = runTest {
        val (mem, sessionId) = seeded()
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, sessionId)
        assertEquals(sessionId, store.sessionId())
    }

    @Test
    fun `未绑定会话时 sessionId 为 null`() = runTest {
        val (mem, _) = seeded()
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, null)
        assertNull(store.sessionId())
    }

    @Test
    fun `未绑定会话时 recordedToolCalls 为空且不查库`() = runTest {
        val (mem, _) = seeded()
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, null)
        assertTrue(store.recordedToolCalls().isEmpty())
    }

    @Test
    fun `recordedToolCalls 按会话查出全部调用且保持顺序`() = runTest {
        val (mem, sessionId) = seeded()
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, sessionId)
        val calls = store.recordedToolCalls()
        assertEquals(2, calls.size)
        assertEquals(listOf("read_file", "write_file"), calls.map { it.name })
    }

    @Test
    fun `recordedToolCalls 只返回本会话的调用`() = runTest {
        val (mem, sessionId) = seeded()
        // 另起一个会话并写调用，验证不会串会话
        val other = mem.sessionDao.insert(SessionEntity(title = "别人的会话", createdAt = 2L, updatedAt = 2L))
        val otherMsg = mem.messageDao.insert(
            MessageEntity(
                sessionId = other, role = ROLE_ASSISTANT, content = "x",
                toolCallsJson = null, toolCallId = null, name = null, model = null,
                status = STATUS_OK, createdAt = 2L
            )
        )
        mem.toolCallDao.insert(
            ToolCallEntity(
                messageId = otherMsg, toolCallId = "c3", name = "run_shell",
                argsJson = "{}", resultText = "", ok = true, elapsedMs = 3, createdAt = 3L
            )
        )

        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, sessionId)
        assertEquals(2, store.recordedToolCalls().size)
    }

    @Test
    fun `recordedToolCallsNow 在读取前返回空列表`() = runTest {
        val (mem, sessionId) = seeded()
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, sessionId)
        // 还没调用过 suspend 版，缓存应为空——取消路径拿不到数据是预期行为
        assertTrue(store.recordedToolCallsNow().isEmpty())
    }

    @Test
    fun `recordedToolCallsNow 返回最近一次读取的快照`() = runTest {
        val (mem, sessionId) = seeded()
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, sessionId)
        val calls = store.recordedToolCalls()
        assertEquals(2, store.recordedToolCallsNow().size)
        // 缓存与本次读取内容一致（元素逐个相同）
        assertEquals(calls.map { it.id }, store.recordedToolCallsNow().map { it.id })
    }

    @Test
    fun `未绑定会话时 recordedToolCallsNow 恒为空`() = runTest {
        val (mem, _) = seeded()
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, null)
        assertTrue(store.recordedToolCallsNow().isEmpty())
    }

    // ---- 1.23.108（批次 B-2）：建会话后绑定 ----

    @Test
    fun `bind 后 sessionId 才可见`() = runTest {
        val (mem, sessionId) = seeded()
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, null)
        assertNull(store.sessionId())
        store.bind(sessionId)
        assertEquals(sessionId, store.sessionId())
    }

    @Test
    fun `bind 前 recordedToolCalls 为空 bind 后能查到`() = runTest {
        val (mem, sessionId) = seeded()
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, null)
        assertTrue(store.recordedToolCalls().isEmpty())
        store.bind(sessionId)
        assertEquals(2, store.recordedToolCalls().size)
    }

    @Test
    fun `重复 bind 不会改绑到另一个会话`() = runTest {
        val (mem, sessionId) = seeded()
        val other = mem.sessionDao.insert(
            SessionEntity(title = "别的会话", createdAt = 9L, updatedAt = 9L)
        )
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, null)
        store.bind(sessionId)
        // 第二次 bind 应被忽略：否则会静默串到别的会话的数据
        store.bind(other)
        assertEquals(sessionId, store.sessionId())
    }

    @Test
    fun `构造时已带 sessionId 则 bind 无效`() = runTest {
        val (mem, sessionId) = seeded()
        val other = mem.sessionDao.insert(
            SessionEntity(title = "别的会话", createdAt = 9L, updatedAt = 9L)
        )
        val store = PersistentChatStore(mem.sessionDao, mem.messageDao, mem.toolCallDao, sessionId)
        store.bind(other)
        assertEquals(sessionId, store.sessionId())
    }
}
