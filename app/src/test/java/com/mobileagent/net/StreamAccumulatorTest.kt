package com.mobileagent.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamAccumulatorTest {

    private fun delta(
        index: Int,
        id: String? = null,
        name: String? = null,
        args: String? = null
    ) = StreamDelta(
        toolCalls = listOf(
            StreamToolCallDelta(
                index = index,
                id = id,
                function = StreamFunctionDelta(name = name, arguments = args)
            )
        )
    )

    @Test
    fun `accumulates split tool call fragments`() {
        val acc = StreamAccumulator()

        acc.onDelta(delta(0, id = "call_1", name = "write_file"))
        acc.onDelta(delta(0, args = "{\"path\":"))
        acc.onDelta(delta(0, args = "\"a.txt\","))
        acc.onDelta(delta(0, args = "\"content\":\"hi\"}"))

        val calls = acc.build()
        assertEquals(1, calls.size)

        val call = calls.first()
        assertEquals("call_1", call.id)
        assertEquals("write_file", call.function.name)
        assertEquals("{\"path\":\"a.txt\",\"content\":\"hi\"}", call.function.arguments)
    }

    @Test
    fun `keeps multiple concurrent tool calls ordered by index`() {
        val acc = StreamAccumulator()

        acc.onDelta(delta(1, id = "call_b", name = "list_files"))
        acc.onDelta(delta(0, id = "call_a", name = "read_file"))
        acc.onDelta(delta(0, args = "{\"path\":\"x\"}"))
        acc.onDelta(delta(1, args = "{}"))

        val calls = acc.build()
        assertEquals(listOf("read_file", "list_files"), calls.map { it.function.name })
        assertEquals(listOf("call_a", "call_b"), calls.map { it.id })
    }

    @Test
    fun `ignores empty deltas`() {
        val acc = StreamAccumulator()
        acc.onDelta(StreamDelta(content = "hello"))
        assertTrue(acc.build().isEmpty())
    }

    @Test
    fun `synthesizes id when provider omits it`() {
        val acc = StreamAccumulator()
        acc.onDelta(delta(0, name = "todo", args = "{\"action\":\"list\"}"))

        val call = acc.build().single()
        assertEquals("todo", call.function.name)
        assertTrue(call.id.startsWith("call_"))
    }
}
