package com.mobileagent.ui.chat

import com.mobileagent.agent.FixtureMessageDao
import com.mobileagent.agent.FixtureSessionDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.data.db.ToolCallRecordRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BranchDiffTest {

    private fun message(id: Long, text: String, role: String = ROLE_USER) = MessageEntity(
        id = id,
        sessionId = 1,
        role = role,
        content = text,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id
    )

    @Test
    fun detectsCommonPrefixAndBranchOnlyTail() {
        val base = listOf(
            message(1, "问题 A"),
            message(2, "回答 A", ROLE_ASSISTANT),
            message(3, "继续问")
        )
        val branch = listOf(
            message(1, "问题 A"),
            message(2, "回答 A", ROLE_ASSISTANT),
            message(9, "分支里改问别的")
        )

        val diff = diffMessages(base, branch)

        assertEquals(2, diff.commonCount)
        assertEquals(listOf("继续问"), diff.baseOnly.map { it.content })
        assertEquals(listOf("分支里改问别的"), diff.branchOnly.map { it.content })
        assertTrue(diff.hasDifference)
    }

    @Test
    fun identicalSessionsHaveNoDifference() {
        val messages = listOf(message(1, "hi"), message(2, "hello", ROLE_ASSISTANT))

        val diff = diffMessages(messages, messages)

        assertEquals(2, diff.commonCount)
        assertFalse(diff.hasDifference)
    }

    @Test
    fun longerBranchKeepsTailOnly() {
        val base = listOf(message(1, "起点"))
        val branch = listOf(message(1, "起点"), message(2, "新增"))

        val diff = diffMessages(base, branch)

        assertEquals(1, diff.commonCount)
        assertTrue(diff.baseOnly.isEmpty())
        assertEquals(listOf("新增"), diff.branchOnly.map { it.content })
    }

    // ---- ChatBranchController 的清空行为 ----

    private class NoopToolCallDao : ToolCallDao {
        override fun observeByMessage(messageId: Long): Flow<List<ToolCallEntity>> = kotlinx.coroutines.flow.emptyFlow()
        override fun observeBySession(sessionId: Long): Flow<List<ToolCallEntity>> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun insert(call: ToolCallEntity): Long = 0L
        override suspend fun insertAll(calls: List<ToolCallEntity>) {}
        override suspend fun all(): List<ToolCallEntity> = emptyList()
        override suspend fun clear() {}
        override fun observeRecentWithSession(limit: Int): Flow<List<ToolCallRecordRow>> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun deleteByIds(ids: List<Long>): Int = 0
        override suspend fun deleteBySessionIds(sessionIds: List<Long>): Int = 0
        override suspend fun deleteAfterMessage(sessionId: Long, messageId: Long): Int = 0
        override suspend fun deleteFromMessage(sessionId: Long, messageId: Long): Int = 0
        override suspend fun deleteOrphans(): Int = 0
    }

    private fun session(id: Long, branchFrom: Long? = null) = SessionEntity(
        id = id, title = "会话 $id", createdAt = id, updatedAt = id, branchFromId = branchFrom
    )

    private fun sessionMessage(id: Long, text: String, sessionId: Long) = MessageEntity(
        id = id, sessionId = sessionId, role = ROLE_USER, content = text,
        toolCallsJson = null, toolCallId = null, name = null, model = null,
        status = STATUS_OK, createdAt = id
    )

    private fun controller(sessionDao: FixtureSessionDao, messageDao: FixtureMessageDao, scope: CoroutineScope) =
        ChatBranchController(
            repository = ChatRepository(sessionDao, messageDao, NoopToolCallDao()),
            scope = scope,
            fallbackTitle = "新会话",
            branchTitle = { "分支 of $it" },
            onSwitchSession = {}
        )

    @Test
    fun switchingToNonBranchSessionClearsDiff() = runTest {
        val sessionDao = FixtureSessionDao()
        val messageDao = FixtureMessageDao()
        val ctl = controller(sessionDao, messageDao, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

        sessionDao.sessions.add(session(1))
        sessionDao.sessions.add(session(2, branchFrom = 1L))
        sessionDao.sessions.add(session(3))
        messageDao.messages.add(sessionMessage(1, "共同起点", 1))
        messageDao.messages.add(sessionMessage(2, "共同起点", 2))
        messageDao.messages.add(sessionMessage(3, "分支独有", 2))

        ctl.load(2L)
        val loaded = ctl.diff.value
        assertNotNull("分支会话应载入 diff", loaded)
        assertTrue("分支应带出独有消息", loaded!!.diff.hasDifference)

        // 切到普通会话（没有来源）——面板必须清空，不能再显示上一次的 diff。
        ctl.load(3L)
        assertNull("切到非分支会话必须清空 diff", ctl.diff.value)
    }

    @Test
    fun loadingMissingSessionClearsDiff() = runTest {
        val sessionDao = FixtureSessionDao()
        val messageDao = FixtureMessageDao()
        val ctl = controller(sessionDao, messageDao, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

        sessionDao.sessions.add(session(1))
        sessionDao.sessions.add(session(2, branchFrom = 1L))
        messageDao.messages.add(sessionMessage(1, "起点", 1))
        messageDao.messages.add(sessionMessage(2, "起点", 2))
        messageDao.messages.add(sessionMessage(3, "新增", 2))

        ctl.load(2L)
        assertNotNull(ctl.diff.value)

        // 加载不存在的会话——必须清空，不能残留旧面板。
        ctl.load(999L)
        assertNull("加载不存在的会话必须清空 diff", ctl.diff.value)
    }

    @Test
    fun loadingBranchWithMissingBaseClearsDiff() = runTest {
        val sessionDao = FixtureSessionDao()
        val messageDao = FixtureMessageDao()
        val ctl = controller(sessionDao, messageDao, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

        sessionDao.sessions.add(session(1))
        sessionDao.sessions.add(session(2, branchFrom = 1L))
        messageDao.messages.add(sessionMessage(1, "起点", 1))
        messageDao.messages.add(sessionMessage(2, "起点", 2))

        ctl.load(2L)
        assertNotNull(ctl.diff.value)

        // 删掉来源会话，使 branchFromId 指向不存在的会话。
        sessionDao.sessions.removeAll { it.id == 1L }
        ctl.load(2L)
        assertNull("来源会话缺失必须清空 diff", ctl.diff.value)
    }
}
