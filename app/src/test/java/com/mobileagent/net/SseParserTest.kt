package com.mobileagent.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SseParserTest {

    @Test
    fun `extracts data payload`() {
        assertEquals("{\"a\":1}", ssePayload("data: {\"a\":1}"))
        assertEquals("{\"a\":1}", ssePayload("data:{\"a\":1}"))
    }

    @Test
    fun `passes through done marker`() {
        assertEquals("[DONE]", ssePayload("data: [DONE]"))
    }

    @Test
    fun `ignores non data lines`() {
        assertNull(ssePayload(": keep-alive"))
        assertNull(ssePayload("event: message"))
        assertNull(ssePayload(""))
    }

    @Test
    fun `ignores empty payload`() {
        assertNull(ssePayload("data:"))
        assertNull(ssePayload("data:   "))
    }
}
