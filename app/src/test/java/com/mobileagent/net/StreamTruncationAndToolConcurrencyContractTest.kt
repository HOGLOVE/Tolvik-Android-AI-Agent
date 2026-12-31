package com.mobileagent.net

import com.mobileagent.agent.LoopDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class StreamTruncationAndToolConcurrencyContractTest {

    @Test
    fun interleavedOutOfOrderToolChunksAssembleDeterministicallyByIndex() {
        val acc = StreamAccumulator()
        acc.onDelta(
            StreamDelta(
                toolCalls = listOf(
                    StreamToolCallDelta(index = 2, id = "call_c", function = StreamFunctionDelta(name = "write_file", arguments = "{\"path\":")),
                    StreamToolCallDelta(index = 0, id = "call_a", function = StreamFunctionDelta(name = "read_file", arguments = "{\"path\":\"a.kt\"}")),
                    StreamToolCallDelta(index = 1, id = null, function = StreamFunctionDelta(name = "search", arguments = "{\"q\":\"foo"))
                )
            )
        )
        acc.onDelta(
            StreamDelta(
                toolCalls = listOf(
                    StreamToolCallDelta(index = 2, function = StreamFunctionDelta(arguments = "\"c.kt\"}")),
                    StreamToolCallDelta(index = 1, function = StreamFunctionDelta(arguments = "\"}"))
                )
            )
        )

        val built = acc.build()
        assertEquals(3, built.size)
        assertEquals("call_a", built[0].id)
        assertEquals("read_file", built[0].function.name)
        assertEquals("call_search_1", built[1].id)
        assertEquals("{\"q\":\"foo\"}", built[1].function.arguments)
        assertEquals("call_c", built[2].id)
        assertEquals("{\"path\":\"c.kt\"}", built[2].function.arguments)
    }

    @Test
    fun truncatedJsonArgumentsAndBlankSlotsSurviveWithoutCrashing() {
        val acc = StreamAccumulator()
        acc.onDelta(
            StreamDelta(
                toolCalls = listOf(
                    StreamToolCallDelta(index = 0, id = "", function = StreamFunctionDelta(name = "", arguments = "")),
                    StreamToolCallDelta(index = 1, id = "call_trunc", function = StreamFunctionDelta(name = "run_shell", arguments = "{\"cmd\":\"echo hel"))
                )
            )
        )

        val built = acc.build()
        assertEquals(1, built.size)
        assertEquals("call_trunc", built[0].id)
        assertEquals("{\"cmd\":\"echo hel", built[0].function.arguments)
    }

    @Test
    fun exceedingMaxToolSlotsOrArgsSizeThrowsIoExceptionGuardrail() {
        val slotAcc = StreamAccumulator()
        var slotError: Throwable? = null
        try {
            for (i in 0..StreamAccumulator.MAX_TOOL_SLOTS) {
                slotAcc.onDelta(
                    StreamDelta(
                        toolCalls = listOf(
                            StreamToolCallDelta(index = i, id = "call_$i", function = StreamFunctionDelta(name = "noop", arguments = "{}"))
                        )
                    )
                )
            }
        } catch (e: IOException) {
            slotError = e
        }
        assertTrue("Expected IOException when exceeding MAX_TOOL_SLOTS", slotError is IOException)

        val sizeAcc = StreamAccumulator()
        val bigChunk = "a".repeat(1024 * 1024 + 1)
        sizeAcc.onDelta(
            StreamDelta(toolCalls = listOf(StreamToolCallDelta(index = 0, id = "c0", function = StreamFunctionDelta(name = "w", arguments = bigChunk))))
        )
        val sizeError = runCatching {
            sizeAcc.onDelta(
                StreamDelta(toolCalls = listOf(StreamToolCallDelta(index = 0, function = StreamFunctionDelta(arguments = bigChunk))))
            )
        }.exceptionOrNull()
        assertTrue("Expected IOException when exceeding MAX_TOOL_ARGS_CHARS", sizeError is IOException)
    }

    @Test
    fun loopDetectorAllowsEvolvingAsyncPollingLongerThanStuckIdenticalCalls() {
        val evolvingDetector = LoopDetector()
        var lastSignal: LoopDetector.Signal? = null
        repeat(7) { idx ->
            evolvingDetector.onCall("video_status", """{"id":"v1"}""", "status=running progress=${(idx + 1) * 10}%", ok = true)
            lastSignal = evolvingDetector.evaluate(readOnlyNames = emptySet())
        }
        assertNotEquals("Evolving async polling at 7 calls should not ForceStop", LoopDetector.Signal.FORCE_STOP, lastSignal)

        val stuckDetector = LoopDetector()
        var stuckSignal: LoopDetector.Signal? = null
        repeat(5) {
            stuckDetector.onCall("video_status", """{"id":"v1"}""", "status=running progress=10%", ok = true)
            stuckSignal = stuckDetector.evaluate(readOnlyNames = emptySet())
        }
        assertEquals("Identical stuck polling at 5 calls must ForceStop", LoopDetector.Signal.FORCE_STOP, stuckSignal)
    }
}
