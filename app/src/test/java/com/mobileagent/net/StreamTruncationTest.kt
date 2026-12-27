package com.mobileagent.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 流式截断判定（1.20.0）：中转站/弱网干净断流（FIN）不抛异常，只能靠
 * 「[DONE] 与 finish_reason 双缺失」识别，否则半截回复被当完整回复落库。
 */
class StreamTruncationTest {

    @Test
    fun `正常结束_见DONE_不判截断`() {
        assertFalse(isStreamTruncated(sawDone = true, finishReason = null))
    }

    @Test
    fun `不发DONE但发finish_reason的服务端_不判截断`() {
        assertFalse(isStreamTruncated(sawDone = false, finishReason = "stop"))
        assertFalse(isStreamTruncated(sawDone = false, finishReason = "tool_calls"))
        assertFalse(isStreamTruncated(sawDone = false, finishReason = "length"))
    }

    @Test
    fun `双缺失_判截断`() {
        assertTrue(isStreamTruncated(sawDone = false, finishReason = null))
    }

    @Test
    fun `见DONE且有finish_reason_不判截断`() {
        assertFalse(isStreamTruncated(sawDone = true, finishReason = "stop"))
    }
}
