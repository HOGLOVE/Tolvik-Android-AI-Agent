package com.mobileagent.agent

import com.mobileagent.data.task.TaskSnapshot
import com.mobileagent.data.task.TaskSnapshots
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.ToolCallEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskSnapshotTest {

    private fun session(id: Long = 7L, title: String = "修导航崩溃") = SessionEntity(
        id = id,
        title = title,
        createdAt = 1_000L,
        updatedAt = 5_000L
    )

    private fun message(
        id: Long,
        role: String,
        content: String,
        status: String = STATUS_OK,
        createdAt: Long = id * 10L
    ) = MessageEntity(
        id = id,
        sessionId = 7L,
        role = role,
        content = content,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = status,
        createdAt = createdAt
    )

    private fun toolCall(
        id: Long,
        messageId: Long,
        name: String,
        ok: Boolean = true,
        argsJson: String = "{\"q\":\"hi\"}",
        resultText: String = "ok",
        createdAt: Long = id * 10L
    ) = ToolCallEntity(
        id = id,
        messageId = messageId,
        name = name,
        argsJson = argsJson,
        resultText = resultText,
        ok = ok,
        elapsedMs = 5L,
        createdAt = createdAt
    )

    /** 一条被手动停止的会话：user → assistant(工具轮) → assistant(停止占位)。 */
    private fun interruptedMessages() = listOf(
        message(1, ROLE_USER, "帮我看下搜索页崩溃"),
        message(2, ROLE_ASSISTANT, "(调用工具中)"),
        message(3, ROLE_ASSISTANT, TaskSnapshots.INTERRUPTED_MARKER, status = STATUS_ERROR)
    )

    @Test
    fun `中断态判定要求最后一条是带占位符的 error assistant`() {
        assertTrue(TaskSnapshots.isInterrupted(interruptedMessages()))
    }

    @Test
    fun `空会话不是中断态`() {
        assertFalse(TaskSnapshots.isInterrupted(emptyList()))
    }

    @Test
    fun `正常收尾的会话不是中断态`() {
        val messages = listOf(
            message(1, ROLE_USER, "你好"),
            message(2, ROLE_ASSISTANT, "你好呀")
        )
        assertFalse(TaskSnapshots.isInterrupted(messages))
    }

    @Test
    fun `占位符相同但状态不是 error 也不算中断`() {
        val messages = listOf(
            message(1, ROLE_USER, "你好"),
            message(2, ROLE_ASSISTANT, TaskSnapshots.INTERRUPTED_MARKER, status = STATUS_OK)
        )
        assertFalse(TaskSnapshots.isInterrupted(messages))
    }

    @Test
    fun `停止之后用户又发了消息就不算未完成`() {
        val messages = interruptedMessages() + message(4, ROLE_USER, "算了，换个问题")
        assertFalse(TaskSnapshots.isInterrupted(messages))
    }

    @Test
    fun `快照取中断前最近一条用户消息与工具调用`() {
        val snapshot = TaskSnapshots.buildTaskSnapshot(
            session(),
            interruptedMessages(),
            listOf(
                toolCall(1, messageId = 2, name = "read_file"),
                toolCall(2, messageId = 2, name = "grep", ok = false)
            )
        )

        assertNotNull(snapshot)
        assertEquals(7L, snapshot!!.sessionId)
        assertEquals("修导航崩溃", snapshot.sessionTitle)
        assertEquals("帮我看下搜索页崩溃", snapshot.userText)
        assertEquals(2, snapshot.toolCalls.size)
        assertEquals("read_file", snapshot.toolCalls[0].name)
        assertTrue(snapshot.toolCalls[0].ok)
        assertFalse(snapshot.toolCalls[1].ok)
    }

    @Test
    fun `非中断会话没有快照`() {
        val messages = listOf(message(1, ROLE_USER, "你好"), message(2, ROLE_ASSISTANT, "在"))
        assertNull(TaskSnapshots.buildTaskSnapshot(session(), messages, emptyList()))
    }

    @Test
    fun `快照不含中断之后发生的工具调用`() {
        val messages = interruptedMessages()
        val calls = listOf(
            toolCall(1, messageId = 2, name = "read_file", createdAt = 15L),
            // 时间戳晚于中断消息（createdAt=30）：属于下一轮，不能算进这次任务
            toolCall(2, messageId = 9, name = "http_fetch", createdAt = 99L)
        )
        val snapshot = TaskSnapshots.buildTaskSnapshot(session(), messages, calls)!!
        assertEquals(1, snapshot.toolCalls.size)
        assertEquals("read_file", snapshot.toolCalls[0].name)
    }

    @Test
    fun `快照里的工具调用条数有上限`() {
        val calls = (1..40).map { toolCall(it.toLong(), messageId = 2, name = "t$it") }
        // 中断消息的时间戳必须晚于全部工具调用，否则会被「只算中断前」的过滤挡掉
        val messages = listOf(
            message(1, ROLE_USER, "帮我看下搜索页崩溃"),
            message(
                3,
                ROLE_ASSISTANT,
                TaskSnapshots.INTERRUPTED_MARKER,
                status = STATUS_ERROR,
                createdAt = 100_000L
            )
        )
        val snapshot = TaskSnapshots.buildTaskSnapshot(session(), messages, calls)!!
        assertEquals(TaskSnapshots.MAX_TOOL_CALLS, snapshot.toolCalls.size)
        // 超限时保留最近的那些
        assertEquals("t40", snapshot.toolCalls.last().name)
    }

    @Test
    fun `渲染给模型的文本包含请求与已执行步骤`() {
        val snapshot = TaskSnapshots.buildTaskSnapshot(
            session(),
            interruptedMessages(),
            listOf(toolCall(1, messageId = 2, name = "read_file", resultText = "文件内容"))
        )!!
        val text = snapshot.renderForModel()
        assertTrue(text.contains("帮我看下搜索页崩溃"))
        assertTrue(text.contains("read_file"))
        assertTrue(text.contains("尚未完成"))
    }

    @Test
    fun `预览按长度截断`() {
        val long = "x".repeat(500)
        val preview = TaskSnapshots.preview(long)
        assertTrue(preview.length < long.length)
        assertTrue(preview.endsWith("…"))
        assertEquals("abc", TaskSnapshots.preview("  abc  "))
    }

    @Test
    fun `继续类措辞在没有带入上下文时要拦一下`() {
        assertNotNull(TaskSnapshots.continuationGuard("继续", hasCarryOver = false))
        assertNotNull(TaskSnapshots.continuationGuard("接着刚才的做", hasCarryOver = false))
        assertNotNull(TaskSnapshots.continuationGuard("please resume", hasCarryOver = false))
    }

    @Test
    fun `有任务快照时不再加兜底指令`() {
        assertNull(TaskSnapshots.continuationGuard("继续", hasCarryOver = true))
    }

    @Test
    fun `普通消息不触发兜底指令`() {
        assertNull(TaskSnapshots.continuationGuard("今天天气怎么样", hasCarryOver = false))
        assertNull(TaskSnapshots.continuationGuard("", hasCarryOver = false))
    }

    @Test
    fun `兜底指令明确禁止拿工作区文件猜任务`() {
        val guard = TaskSnapshots.continuationGuard("继续", hasCarryOver = false)!!
        assertTrue(guard.contains("HANDOVER.md"))
        assertTrue(guard.contains("recall_task"))
    }

    @Test
    fun `只有 tool 消息的会话不是中断态`() {
        val messages = listOf(message(1, ROLE_TOOL, "结果"))
        assertFalse(TaskSnapshots.isInterrupted(messages))
    }

    // ---- 自动注入保鲜期 ----

    private fun snapshotAt(interruptedAt: Long) = TaskSnapshot(
        sessionId = 7L,
        sessionTitle = "修导航崩溃",
        userText = "帮我看下搜索页崩溃",
        toolCalls = emptyList(),
        interruptedAt = interruptedAt
    )

    @Test
    fun `刚中断的快照是新鲜的`() {
        val hour = 60L * 60 * 1000
        assertTrue(snapshotAt(interruptedAt = 1000L).isFreshAt(now = 1000L + hour))
    }

    @Test
    fun `超过二十四小时的快照不再自动注入`() {
        val now = 1000L + 25 * 60 * 60 * 1000
        assertFalse(snapshotAt(interruptedAt = 1000L).isFreshAt(now))
    }

    @Test
    fun `恰好二十四小时仍算新鲜`() {
        val now = 1000L + TaskSnapshot.MAX_AGE_MS
        assertTrue(snapshotAt(interruptedAt = 1000L).isFreshAt(now))
    }

    @Test
    fun `快照渲染带上与新意图冲突时的豁免句`() {
        val text = snapshotAt(interruptedAt = 1000L).renderForModel()
        assertTrue(text.contains("不要复述、核对或更正"))
    }
}
