package com.mobileagent.agent.tools

import com.mobileagent.data.task.ToolCallDigest
import com.mobileagent.data.task.TaskSnapshot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecallTaskToolTest {

    private fun snapshot(
        sessionId: Long,
        title: String,
        userText: String,
        tools: List<String> = emptyList()
    ) = TaskSnapshot(
        sessionId = sessionId,
        sessionTitle = title,
        userText = userText,
        toolCalls = tools.map { ToolCallDigest(it, ok = true, argsPreview = "{}", resultPreview = "ok") },
        interruptedAt = 1_000L
    )

    @Test
    fun `不带参数时列出最近的未完成任务`() = runBlocking {
        val tool = RecallTaskTool(
            recent = { limit -> listOf(snapshot(1, "修崩溃", "搜索页打不开"), snapshot(2, "发包", "出 1.10.3")).take(limit) },
            tail = { null }
        )

        val result = tool.invoke(buildJsonObject {})

        assertFalse(result.isError)
        assertTrue(result.text.contains("session_id=1"))
        assertTrue(result.text.contains("搜索页打不开"))
        assertTrue(result.text.contains("session_id=2"))
    }

    @Test
    fun `给出 session_id 时返回该任务的完整快照`() = runBlocking {
        val tool = RecallTaskTool(
            recent = { emptyList() },
            tail = { id -> if (id == 9L) snapshot(9, "改抽屉", "加未完成徽标", listOf("read_file")) else null }
        )

        val result = tool.invoke(buildJsonObject { put("session_id", 9) })

        assertFalse(result.isError)
        assertTrue(result.text.contains("加未完成徽标"))
        assertTrue(result.text.contains("read_file"))
    }

    @Test
    fun `session_id 对应的会话没有未完成任务时报错`() = runBlocking {
        val tool = RecallTaskTool(recent = { emptyList() }, tail = { null })

        val result = tool.invoke(buildJsonObject { put("session_id", 42) })

        assertTrue(result.isError)
        assertTrue(result.text.contains("没有未完成的任务"))
    }

    @Test
    fun `没有任何未完成任务时明确告知`() = runBlocking {
        val tool = RecallTaskTool(recent = { emptyList() }, tail = { null })

        val result = tool.invoke(buildJsonObject {})

        assertFalse(result.isError)
        assertTrue(result.text.contains("没有"))
    }

    @Test
    fun `limit 被限制在 1 到 20 之间`() = runBlocking {
        var seen = -1
        val tool = RecallTaskTool(
            recent = { limit -> seen = limit; emptyList() },
            tail = { null }
        )

        tool.invoke(buildJsonObject { put("limit", 999) })
        assertEquals(20, seen)

        tool.invoke(buildJsonObject { put("limit", 0) })
        assertEquals(1, seen)

        tool.invoke(buildJsonObject {})
        assertEquals(5, seen)
    }

    @Test
    fun `工具是只读且可并行的`() {
        val tool = RecallTaskTool(recent = { emptyList() }, tail = { null })
        assertTrue(tool.isReadOnly)
        assertTrue(tool.parallelSafe)
        assertTrue(tool.parametersSchema().toString().contains("session_id"))
    }

    private fun assertEquals(expected: Int, actual: Int) {
        org.junit.Assert.assertEquals(expected.toLong(), actual.toLong())
    }
}
