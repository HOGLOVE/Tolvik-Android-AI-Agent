package com.mobileagent.data.backup

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.ToolCallEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [reconcileToolCalls] 的契约测试：恢复回写 tool_calls 前必须把
 * 「messageId 在 messages 里找不到」的行剔掉，否则外键约束会让整个恢复失败。
 */
class ReconcileToolCallsTest {

    private fun message(id: Long) = MessageEntity(
        id = id,
        sessionId = 1,
        role = "assistant",
        content = "回复 $id",
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id
    )

    private fun call(id: Long, messageId: Long) = ToolCallEntity(
        id = id,
        messageId = messageId,
        name = "read_file",
        argsJson = "{}",
        resultText = "ok",
        ok = true,
        elapsedMs = 1,
        createdAt = id
    )

    @Test
    fun keepsCallsWhoseMessageExists() {
        val messages = listOf(message(1), message(2))
        val calls = listOf(call(10, 1), call(11, 2))

        assertEquals(listOf(10L, 11L), reconcileToolCalls(messages, calls).map { it.id })
    }

    @Test
    fun dropsCallsPointingAtMissingMessage() {
        // 老版本导出 / 手工编辑过的备份里可能出现这种悬空行
        val messages = listOf(message(1))
        val calls = listOf(call(10, 1), call(11, 99), call(12, 0))

        val kept = reconcileToolCalls(messages, calls)

        assertEquals(listOf(10L), kept.map { it.id })
    }

    @Test
    fun emptyMessagesDropsEveryCall() {
        val calls = listOf(call(10, 1), call(11, 2))

        assertTrue(reconcileToolCalls(emptyList(), calls).isEmpty())
    }

    @Test
    fun emptyCallsStaysEmpty() {
        assertTrue(reconcileToolCalls(listOf(message(1)), emptyList()).isEmpty())
    }

    @Test
    fun preservesOrderAndDoesNotDuplicate() {
        val messages = listOf(message(3), message(1), message(2))
        val calls = listOf(call(10, 2), call(11, 3), call(12, 1))

        val kept = reconcileToolCalls(messages, calls)

        assertEquals(listOf(10L, 11L, 12L), kept.map { it.id })
    }

    @Test
    fun messageIdZeroIsNotTreatedAsPresentWhenNoSuchMessage() {
        // id=0 是 Room 的「未插入」哨兵，绝不能凭空匹配上
        val messages = listOf(message(5))
        val calls = listOf(call(10, 0), call(11, 5))

        assertEquals(listOf(11L), reconcileToolCalls(messages, calls).map { it.id })
    }
}
