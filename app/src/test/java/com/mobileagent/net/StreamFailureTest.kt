package com.mobileagent.net

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamFailureTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Test
    fun `object error message is extracted`() {
        val data = """{"error":{"message":"insufficient quota","type":"rate_limit"}}"""
        assertEquals("insufficient quota", streamFailureDetail(data, json))
    }

    @Test
    fun `plain string error is extracted`() {
        assertEquals("上下文超长", streamFailureDetail("""{"error":"上下文超长"}""", json))
    }

    @Test
    fun `falls back to type when message missing`() {
        val data = """{"error":{"type":"content_filter"}}"""
        assertEquals("content_filter", streamFailureDetail(data, json))
    }

    @Test
    fun `error without readable text still counts as failure`() {
        assertEquals("服务端返回错误（未提供原因）", streamFailureDetail("""{"error":{}}""", json))
    }

    @Test
    fun `null error is not a failure`() {
        assertNull(streamFailureDetail("""{"error":null,"choices":[]}""", json))
    }

    @Test
    fun `normal chunk is not a failure`() {
        assertNull(streamFailureDetail("""{"choices":[{"delta":{"content":"hi"}}]}""", json))
    }

    @Test
    fun `non json payload is not a failure`() {
        assertNull(streamFailureDetail("keep-alive", json))
    }

    @Test
    fun `blank message falls back instead of empty string`() {
        assertEquals(
            "服务端返回错误（未提供原因）",
            streamFailureDetail("""{"error":{"message":"   ","type":"   "}}""", json)
        )
    }
}
