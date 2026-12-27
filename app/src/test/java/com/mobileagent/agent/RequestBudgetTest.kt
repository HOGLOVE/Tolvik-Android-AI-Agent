package com.mobileagent.agent

import com.mobileagent.net.ChatRequest
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestBudgetTest {
    @Test
    fun `estimate counts serialized messages and detects context overflow`() {
        val request = ChatRequest(
            model = "test-model",
            messages = listOf(WireMessage(role = "user", content = JsonPrimitive("x".repeat(90_000))))
        )
        val estimate = RequestBudget.estimate(request, contextWindowTokens = 20_000, fallbackOutputReserve = 2_000)
        assertTrue(estimate.serializedChars >= 90_000)
        assertTrue(estimate.estimatedInputTokens > 20_000 - 2_000)
        assertTrue(estimate.exceeds)
    }

    @Test
    fun `unknown context window does not force a false rejection`() {
        val request = ChatRequest(model = "test-model", messages = emptyList())
        val estimate = RequestBudget.estimate(request, contextWindowTokens = 0)
        assertFalse(estimate.exceeds)
    }

    @Test
    fun `strictest history budget uses smaller fallback model input allowance`() {
        val primary = historyBudgetChars(128_000, 65_536)
        val fallback = historyBudgetChars(32_000, 8_192)
        assertTrue(fallback < primary)
        assertEquals(fallback, strictestHistoryBudgetChars(listOf(128_000 to 65_536, 32_000 to 8_192)))
    }

    @Test
    fun `strictest history budget accounts for larger fallback output reserve`() {
        val primary = historyBudgetChars(128_000, 8_192)
        val fallback = historyBudgetChars(128_000, 65_536)
        assertTrue(fallback < primary)
        assertEquals(fallback, strictestHistoryBudgetChars(listOf(128_000 to 8_192, 128_000 to 65_536)))
    }

    @Test
    fun `unknown model window conservatively uses legacy fallback budget`() {
        assertEquals(historyBudgetChars(0, 8_192), strictestHistoryBudgetChars(listOf(0 to 8_192)))
        assertEquals(historyBudgetChars(0), strictestHistoryBudgetChars(emptyList()))
    }
}
