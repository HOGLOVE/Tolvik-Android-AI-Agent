package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LogParserTest {

    private val file = File("/tmp/logs/error/agent-2026-03-02.log")

    private fun parse(text: String) =
        LogParser.parse(text.toByteArray(Charsets.UTF_8), file, "agent", "2026-03-02")

    @Test fun `header line opens entry and stack lines continue it`() {
        val text = buildString {
            append("03-02 10:00:01 [ERROR] agent: boom\n")
            append("java.lang.IllegalStateException: boom\n")
            append("\tat a.b.C(C.kt:1)\n")
            append("03-02 10:00:02 [INFO] runner: ok\n")
        }
        val entries = parse(text)
        assertEquals(2, entries.size)

        val first = entries[0]
        assertEquals("ERROR", first.level)
        assertEquals("agent", first.module)
        assertEquals("2026-03-02", first.date)
        assertEquals("03-02 10:00:01", first.time)
        assertEquals("agent", first.tag)
        assertTrue(first.message.startsWith("boom"))
        assertTrue(first.message.contains("\tat a.b.C(C.kt:1)"))
        assertEquals("${file.name}#0", first.id)
        assertEquals(0L, first.start)

        val second = entries[1]
        assertEquals("INFO", second.level)
        assertEquals("runner", second.tag)
        assertEquals("ok", second.message)
        assertEquals(text.indexOf("03-02 10:00:02").toLong(), second.start)
        assertEquals(text.toByteArray().size.toLong(), second.end)
    }

    @Test fun `WARN header is parsed as its own level not an UNKNOWN continuation`() {
        val text = buildString {
            append("03-02 10:00:01 [WARN] JsPlugin: [wb] 参数错误原地降级 field=cache_retention\n")
            append("03-02 10:00:02 [INFO] runner: ok\n")
        }
        val entries = parse(text)
        assertEquals(2, entries.size)
        assertEquals("WARN", entries[0].level)
        assertEquals("JsPlugin", entries[0].tag)
        assertEquals("参数错误原地降级 field=cache_retention", entries[0].message.substringAfter("[wb] ").trim())
        assertEquals("INFO", entries[1].level)
    }

    @Test fun `orphan continuation at file head becomes UNKNOWN entry`() {
        val text = "   at orphan(C.kt:9)\n03-02 10:00:00 [ERROR] x: y\n"
        val entries = parse(text)
        assertEquals(2, entries.size)
        assertEquals(LogEntry.LEVEL_UNKNOWN, entries[0].level)
        assertEquals("   at orphan(C.kt:9)", entries[0].message)
        assertEquals("ERROR", entries[1].level)
        assertEquals("y", entries[1].message)
    }

    @Test fun `blank and empty input produce no entries`() {
        assertTrue(parse("").isEmpty())
        assertTrue(parse("\n\n").isEmpty())
    }

    @Test fun `removeRange removes exactly the entry bytes`() {
        val a = "03-02 10:00:01 [ERROR] t: a\n"
        val b = "03-02 10:00:02 [ERROR] t: b\n"
        val bytes = (a + b).toByteArray()
        val out = LogParser.removeRange(bytes, 0, a.toByteArray().size.toLong())
        assertEquals(b, String(out))
        assertEquals(a + b, String(LogParser.removeRange(bytes, -1, 5)))
        assertEquals(a + b, String(LogParser.removeRange(bytes, 5, 5)))
        assertEquals(a + b, String(LogParser.removeRange(bytes, 0, bytes.size + 10L)))
    }

    @Test fun `matchesEntryAt rejects shifted or changed content`() {
        val text = "03-02 10:00:01 [ERROR] t: a\n03-02 10:00:02 [ERROR] t: b\n"
        val bytes = text.toByteArray()
        val entries = parse(text)
        val second = entries[1]
        assertTrue(LogParser.matchesEntryAt(bytes, second))
        assertFalse(LogParser.matchesEntryAt(bytes, second.copy(start = 0)))
        assertFalse(LogParser.matchesEntryAt(bytes, second.copy(tag = "other")))
        assertFalse(LogParser.matchesEntryAt(bytes, second.copy(level = "INFO")))
        assertFalse(LogParser.matchesEntryAt(bytes, second.copy(start = bytes.size.toLong())))
    }
}
