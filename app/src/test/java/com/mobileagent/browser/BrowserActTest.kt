package com.mobileagent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** browser_act 返回解析与 JS 字面量转义的纯 JVM 单测（1.21.25）。 */
class BrowserActTest {

    @Test
    fun parsesSuccessfulOutcome() {
        val outcome = BrowserActParser.parse(
            """{"ok":true,"code":"clicked","message":"已点按","target":"e12","href":"https://a.com"}"""
        )
        assertTrue(outcome.ok)
        assertEquals("clicked", outcome.code)
        assertEquals("e12", outcome.target)
        assertEquals("https://a.com", outcome.href)
        assertTrue(outcome.valueMatches)
    }

    @Test
    fun parsesObstructedFailureKeepsBlocker() {
        val outcome = BrowserActParser.parse(
            """{"ok":false,"code":"obstructed","message":"被遮挡","target":"e3","blocker":"div.cookie-banner"}"""
        )
        assertFalse(outcome.ok)
        assertEquals("obstructed", outcome.code)
        assertEquals("div.cookie-banner", outcome.blocker)
        assertTrue(outcome.summary().contains("遮挡者"))
    }

    @Test
    fun unparsableInputYieldsStructuredFailure() {
        listOf(null, "", "   ", "undefined", "[1,2]", "not json {").forEach { raw ->
            val outcome = BrowserActParser.parse(raw)
            assertFalse("raw=$raw", outcome.ok)
            assertEquals("unparsable", outcome.code)
        }
    }

    @Test
    fun defaultsWhenFieldsMissing() {
        val okOutcome = BrowserActParser.parse("""{"ok":true}""")
        assertEquals("ok", okOutcome.code)
        assertEquals("已完成", okOutcome.message)

        val badOutcome = BrowserActParser.parse("""{"ok":false}""")
        assertFalse(badOutcome.ok)
        assertEquals("failed", badOutcome.code)
        assertEquals("未完成", badOutcome.message)
    }

    @Test
    fun valueMismatchAndSubmittedFlagsSurvive() {
        val outcome = BrowserActParser.parse(
            """{"ok":true,"code":"typed","message":"已输入","value":"abc","submitted":true,"valueMatches":false}"""
        )
        assertEquals("abc", outcome.value)
        assertTrue(outcome.submitted)
        assertFalse(outcome.valueMatches)
        assertTrue(outcome.summary().contains("读回值与输入不一致"))
    }

    @Test
    fun jsLiteralEscapesDangerousChars() {
        assertEquals("\"a\\\\b\"", BrowserScripts.jsLiteral("a\\b"))
        assertEquals("\"a\\\"b\"", BrowserScripts.jsLiteral("a\"b"))
        assertEquals("\"a\\nb\\tc\"", BrowserScripts.jsLiteral("a\nb\tc"))
        assertEquals("\"\\u003c/script\\u003e\"", BrowserScripts.jsLiteral("</script>"))
        assertEquals("\"\\u2028\\u2029\"", BrowserScripts.jsLiteral("\u2028\u2029"))
        assertEquals("\"\\u0001\"", BrowserScripts.jsLiteral("\u0001"))
        assertEquals("\"中文\"", BrowserScripts.jsLiteral("中文"))
    }
}
