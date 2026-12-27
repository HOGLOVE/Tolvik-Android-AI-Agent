package com.mobileagent.net

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class NativeServerToolRoundTripTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    @Test
    fun `server tool calls and annotations survive decode encode round trip`() {
        val raw = """{"role":"assistant","content":"Found sources","server_tool_calls":[{"index":0,"calls":[{"id":"srv_1","type":"deepseek_web_search","action":{"type":"search","queries":["Tolvik"]},"signature":"opaque-signature"}]}],"annotations":[{"type":"url_citation","url":"https://example.com","title":"Example"}]}"""
        val decoded = json.decodeFromString(WireMessage.serializer(), raw)
        assertNotNull(decoded.serverToolCalls)
        assertNotNull(decoded.annotations)
        val encoded = json.encodeToString(WireMessage.serializer(), decoded)
        assertEquals(decoded.serverToolCalls, json.decodeFromString(WireMessage.serializer(), encoded).serverToolCalls)
        assertEquals(decoded.annotations, json.decodeFromString(WireMessage.serializer(), encoded).annotations)
        org.junit.Assert.assertTrue(encoded.contains("opaque-signature"))
    }
}
