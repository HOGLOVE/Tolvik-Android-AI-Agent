package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogRedactTest {

    @Test
    fun masksBearerTokens() {
        val redacted = redact("Authorization: Bearer sk-abc1234567890")

        assertFalse(redacted.contains("abc1234567890"))
        assertTrue(redacted.contains("Bearer ***"))
    }

    @Test
    fun masksApiKeys() {
        assertFalse(redact("key=sk-abcdefghijklmn").contains("abcdefghijklmn"))
        assertTrue(redact("api_key: \"secret-value\"").contains("***"))
        assertFalse(redact("api_key: \"secret-value\"").contains("secret-value"))
    }

    @Test
    fun keepsOrdinaryText() {
        assertEquals("HTTP 401: invalid token", redact("HTTP 401: invalid token"))
    }
}
