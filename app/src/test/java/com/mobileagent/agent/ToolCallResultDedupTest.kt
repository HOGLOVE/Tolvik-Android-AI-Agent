package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ToolCallEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 工具结果去双写（1.23.45）的读取侧约定。
 *
 * 写入侧现在只把正文写进 messages，`tool_calls.resultText` 留空并用 `toolCallId`
 * 指回那条 tool 消息。真实库靠 ToolCallDao 里的 COALESCE 子查询还原；
 * 内存替身（子代理用）走 [InMemoryChatStore] 的同名回填逻辑，两者语义必须一致，
 * 否则子代理读到的工具结果会静默变成空串。
 */
class ToolCallResultDedupTest {

    private fun call(id: Long, toolCallId: String, resultText: String = "") = ToolCallEntity(
        id = id,
        messageId = 10L,
        name = "read_file",
        argsJson = """{"path":"a.txt"}""",
        resultText = resultText,
        ok = true,
        elapsedMs = 12L,
        createdAt = 100L + id,
        toolCallId = toolCallId
    )

    @Test
    fun `新写入的行正文从 tool 消息回填`() = runTest {
        val store = InMemoryChatStore()
        store.toolCallDao.insert(call(1, toolCallId = "call_abc"))
        store.messageDao.insert(
            MessageEntity(
                sessionId = 1L,
                role = ROLE_TOOL,
                content = "文件正文：hello",
                toolCallsJson = null,
                toolCallId = "call_abc",
                name = "read_file",
                model = null,
                status = "ok",
                createdAt = 101L
            )
        )

        val rows = store.toolCallDao.observeByMessage(10L).first()

        assertEquals(1, rows.size)
        assertEquals("文件正文：hello", rows[0].resultText)
        // 存储侧仍是空的：证明没有把正文又写回去
        assertEquals("", store.recordedToolCalls.single().resultText)
    }

    @Test
    fun `旧行保留自己的 resultText，不查消息表`() = runTest {
        val store = InMemoryChatStore()
        // 升级前的数据：有正文、没有 toolCallId
        store.toolCallDao.insert(call(2, toolCallId = "", resultText = "历史输出"))

        val rows = store.toolCallDao.observeByMessage(10L).first()
        assertEquals("历史输出", rows[0].resultText)
    }

    @Test
    fun `找不到对应 tool 消息时降级为空串而不是抛错`() = runTest {
        val store = InMemoryChatStore()
        store.toolCallDao.insert(call(3, toolCallId = "call_missing"))

        val rows = store.toolCallDao.observeByMessage(10L).first()
        assertEquals("", rows[0].resultText)
    }

    @Test
    fun `all 与记录页查询同样回填`() = runTest {
        val store = InMemoryChatStore()
        store.toolCallDao.insert(call(4, toolCallId = "call_x"))
        store.messageDao.insert(
            MessageEntity(
                sessionId = 1L,
                role = ROLE_TOOL,
                content = "输出 X",
                toolCallsJson = null,
                toolCallId = "call_x",
                name = "read_file",
                model = null,
                status = "ok",
                createdAt = 105L
            )
        )

        assertEquals("输出 X", store.toolCallDao.all().single().resultText)
        assertEquals(
            "输出 X",
            store.toolCallDao.observeRecentWithSession(10).first().single().call.resultText
        )
    }
}
