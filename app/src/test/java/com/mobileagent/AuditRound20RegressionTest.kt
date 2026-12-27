package com.mobileagent

import com.mobileagent.agent.plugin.js.HostBridge
import com.mobileagent.agent.plugin.js.JsRuntime
import com.mobileagent.browser.AuthBridgeResults
import com.mobileagent.browser.BrowserSecurity
import com.mobileagent.data.stats.StatsRange
import com.mobileagent.data.stats.TokenStats
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.net.AnthropicMessageMapper
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.maxOutputOverrideOf
import com.mobileagent.net.upsertMaxOutputOverride
import com.mobileagent.util.humanizeError
import com.mobileagent.util.lineDiff
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Calendar
import java.util.TimeZone

/** 第 17 轮深度审计回归测试。 */
class AuditRound20RegressionTest {

    @Test
    fun `JsRuntime hasGlobal blocks getter sandbox escape and infinite loop`() {
        val bridge = object : HostBridge {
            override fun http(method: String, url: String, headers: String, body: String): String = "{}"
            override fun kvGet(key: String): String? = null
            override fun kvSet(key: String, value: String) = Unit
            override fun kvDel(key: String) = Unit
            override fun log(message: String) = Unit
            override fun workspaceList(path: String): String = "[]"
            override fun workspaceRead(path: String): String = ""
            override fun workspaceWrite(path: String, content: String): String = "ok"
            override fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String = "{}"
        }
        val scope = requireNotNull(
            JsRuntime.load(
                """
                Object.defineProperty(this, "evilLoop", {
                    get: function() { while (true) {} }
                });
                function safeFn() { return 1; }
                """.trimIndent(),
                bridge
            )
        )
        assertTrue(JsRuntime.hasGlobal(scope, "safeFn", timeoutMs = 500L))
        assertFalse(JsRuntime.hasGlobal(scope, "evilLoop", timeoutMs = 150L))
    }

    @Test
    fun `BrowserSecurity blocks uppercase hex IPv4 host forms`() {
        assertFalse(BrowserSecurity.check("http://0X7f000001/admin").allowed)
        assertFalse(BrowserSecurity.check("http://0X7f.0.0.1/admin").allowed)
        assertFalse(BrowserSecurity.check("https://0x7F000001/").allowed)
    }

    @Test
    fun `AuthBridgeResults put with verifiedHost ignores spoofed payload host`() {
        AuthBridgeResults.clear()
        AuthBridgeResults.put(
            bridge = "AuthAlias",
            state = "st1",
            payloadJson = """{"type":"success","host":"victim.example.com","accessToken":"tk"}""",
            verifiedHost = "attacker.example.com"
        )
        val victimRead = AuthBridgeResults.take("https://victim.example.com/cb?state=st1", """["AuthAlias"]""")
        assertTrue(victimRead.contains(""""status":"pending""""))

        val ownerRead = AuthBridgeResults.take("https://attacker.example.com/cb?state=st1", """["AuthAlias"]""")
        assertTrue(ownerRead.contains(""""status":"ok""""))

        AuthBridgeResults.put(
            bridge = "AuthAlias",
            state = "st2",
            payloadJson = """{"type":"success","accessToken":"tk"}""",
            verifiedHost = ""
        )
        val emptyRead = AuthBridgeResults.take("https://any.example.com/cb?state=st2", """["AuthAlias"]""")
        assertTrue(emptyRead.contains(""""status":"pending""""))
        AuthBridgeResults.clear()
    }

    @Test
    fun `humanizeError does not leak raw JSON without message field`() {
        val raw = """{"secret":"sk-secret-1234567890","dump":"sensitive-body"}"""
        val out = humanizeError(IOException(raw))
        assertFalse(out.contains("sk-secret-1234567890"))
        assertFalse(out.contains("sensitive-body"))
        assertEquals("IOException", out)
    }

    @Test
    fun `TokenStats estimateCost guards NaN and negative prices and formatCsv escapes formula prefixes`() {
        assertNull(TokenStats.estimateCost(1000, 1000, Double.NaN, 1.0))
        assertNull(TokenStats.estimateCost(1000, 1000, -1.0, 1.0))
        assertNull(TokenStats.estimateCost(1000, 1000, Double.POSITIVE_INFINITY, 1.0))

        val row = TokenStatEntity(
            providerId = "custom",
            providerName = "=HYPERLINK(\"http://evil\")",
            model = "+cmd|'/C calc'!A0",
            promptTokens = 10,
            completionTokens = 20,
            createdAt = 1_700_000_000_000L
        )
        val csv = TokenStats.formatCsv(listOf(row))
        assertTrue(csv.contains("'=HYPERLINK"))
        assertTrue(csv.contains("'+cmd"))
    }

    @Test
    fun `TokenStats series places post-DST fall-back row into correct calendar day bucket`() {
        val zone = TimeZone.getTimeZone("America/Los_Angeles")
        val rowCal = Calendar.getInstance(zone).apply {
            set(2026, Calendar.NOVEMBER, 2, 0, 15, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val nowCal = Calendar.getInstance(zone).apply {
            set(2026, Calendar.NOVEMBER, 3, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val row = TokenStatEntity(
            providerId = "openai",
            providerName = "OpenAI",
            model = "gpt-4o",
            promptTokens = 123,
            completionTokens = 45,
            createdAt = rowCal.timeInMillis
        )
        val points = TokenStats.series(listOf(row), StatsRange.WEEK, nowCal.timeInMillis, zone)
        val nov2 = points.firstOrNull { it.label == "11/2" }
        assertNotNull(nov2)
        assertEquals(123L, nov2!!.promptTokens)
    }

    @Test
    fun `AnthropicMessageMapper omits empty text block on assistant tool call turn`() {
        val request = ChatRequest(
            model = "claude-3-7-sonnet-20250219",
            messages = listOf(
                WireMessage(role = "user", content = JsonPrimitive("hi")),
                WireMessage(
                    role = "assistant",
                    content = JsonPrimitive(""),
                    toolCalls = listOf(
                        WireToolCall(
                            id = "call_1",
                            function = WireFunctionCall(name = "get_time", arguments = "{}")
                        )
                    )
                )
            ),
            tools = emptyList(),
            maxTokens = 1024
        )
        val payload = AnthropicMessageMapper.requestBody(
            request = request,
            stream = false,
            enableCacheControl = false
        )
        val messages = payload["messages"] as JsonArray
        val assistant = messages[1].jsonObject
        val content = assistant["content"] as JsonArray
        assertEquals(1, content.size)
        assertEquals("tool_use", content[0].jsonObject["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `lineDiff trims common prefix and suffix and splits hunks beyond 2x context`() {
        val oldLines = (1..20).map { "line $it" }
        val newLines = oldLines.toMutableList().apply {
            this[1] = "line 2 edited"
            this[15] = "line 16 edited"
        }
        val diff = lineDiff(oldLines.joinToString("\n"), newLines.joinToString("\n"), context = 2)
        assertEquals(2, diff.hunks.size)
    }

    @Test
    fun `ModelCapabilityResolver alias lookup is consistent across read and upsert`() {
        val raw = upsertMaxOutputOverride("", "gpt-4o", 4096)
        assertEquals(4096, maxOutputOverrideOf(raw, "GPT4O"))
        val updated = upsertMaxOutputOverride(raw, "GPT4O", 8192)
        assertEquals(8192, maxOutputOverrideOf(updated, "gpt-4o"))
    }
}
