package com.mobileagent.net

import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class OpenAiHttpHelpersTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun sanitizeBaseUrlStripsTrailingSlashesAndWhitespace() {
        assertEquals("https://api.example.com/v1", sanitizeBaseUrl("  https://api.example.com/v1///  "))
        assertEquals("https://api.example.com", sanitizeBaseUrl("https://api.example.com/"))
        assertEquals("", sanitizeBaseUrl("   "))
    }

    @Test
    fun sanitizeApiKeyRemovesBearerPrefixAndDetectsInvalidChars() {
        assertEquals("sk-test-123", sanitizeApiKey("Bearer sk-test-123"))
        assertEquals("sk-test-123", sanitizeApiKey("  bearer   sk-test-123  "))
        assertNull(findInvalidApiKeyChar("sk-test_123.abc"))
        assertNotNull(findInvalidApiKeyChar("sk-line1\nsk-line2"))
        assertNotNull(findInvalidApiKeyChar("sk-中文"))
    }

    @Test
    fun ssePayloadExtractsDataLinesAndIgnoresComments() {
        assertEquals("{\"ok\":true}", ssePayload("data: {\"ok\":true}"))
        assertEquals("{\"ok\":true}", ssePayload("data:{\"ok\":true}"))
        assertEquals("[DONE]", ssePayload("data: [DONE]"))
        assertNull(ssePayload(": keep-alive"))
        assertNull(ssePayload("event: message"))
        assertNull(ssePayload(""))
    }

    @Test
    fun streamFailureDetailExtractsErrorObjectAndMessage() {
        val detail = streamFailureDetail(
            """{"error":{"message":"rate limit exceeded","code":"429"}}""",
            json
        )
        assertNotNull(detail)
        assertTrue(detail!!.contains("rate limit exceeded"))
        assertNull(streamFailureDetail("""{"choices":[{"delta":{"content":"hi"}}]}""", json))
    }

    @Test
    fun isStreamTruncatedRecognizesDoneAndFinishReason() {
        assertFalse(isStreamTruncated(sawDone = true, finishReason = null))
        assertFalse(isStreamTruncated(sawDone = false, finishReason = "stop"))
        assertTrue(isStreamTruncated(sawDone = false, finishReason = null))
    }

    @Test
    fun readBodyAndBytesBoundedEnforceCap() {
        val req = Request.Builder().url("https://example.com/test").build()
        val smallResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("hello".toResponseBody("text/plain".toMediaType()))
            .build()
        assertEquals("hello", readBodyBounded(smallResp, 16L))

        val byteResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(byteArrayOf(1, 2, 3, 4).toResponseBody("application/octet-stream".toMediaType()))
            .build()
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), readBytesBounded(byteResp, 4L))

        val oversizedResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("0123456789".toResponseBody("text/plain".toMediaType()))
            .build()
        val threw = runCatching { readBodyBounded(oversizedResp, 5L) }.exceptionOrNull()
        assertTrue("Oversized body must throw IOException", threw is IOException)
    }
}
