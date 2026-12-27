package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpFetchRequestTest {

    @Test
    fun getHasNoBody() {
        val request = buildHttpRequest("GET", "https://example.com/a", "", "", "application/json")

        assertEquals("GET", request.method)
        assertNull(request.body)
    }

    @Test
    fun headHasNoBodyEvenWithBodyArg() {
        val request = buildHttpRequest("HEAD", "https://example.com/a", "", "ignored", "application/json")

        assertEquals("HEAD", request.method)
        assertNull(request.body)
    }

    @Test
    fun postCarriesBodyAndHeaders() {
        val request = buildHttpRequest(
            method = "POST",
            url = "https://example.com/a",
            headers = "X-Test: 1\nBadLineWithoutColon\n\nX-Two: v2",
            body = """{"a":1}""",
            contentType = "application/json"
        )

        assertEquals("POST", request.method)
        assertEquals("1", request.header("X-Test"))
        assertEquals("v2", request.header("X-Two"))
        assertNotNull(request.body)
        assertTrue(request.body!!.contentType().toString().contains("application/json"))
    }

    @Test
    fun lowerCaseMethodIsNormalized() {
        val request = buildHttpRequest("delete", "https://example.com/a", "", "", "application/json")

        assertEquals("DELETE", request.method)
    }
}
