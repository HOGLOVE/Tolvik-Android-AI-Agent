package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class FormatToolActionTest {

    @Test
    fun `extracts short command and normalizes newlines`() {
        val result = formatToolAction("run_shell", """{"command":"echo hi\necho bye"}""")
        assertEquals("run_shell: echo hi echo bye", result)
    }

    @Test
    fun `truncates long preview to 36 chars with ellipsis`() {
        val longCmd = "a".repeat(50)
        val result = formatToolAction("run_shell", """{"command":"$longCmd"}""")
        assertEquals("run_shell: " + "a".repeat(35) + "…", result)
    }

    @Test
    fun `extracts path query and url keys`() {
        assertEquals("read_file: src/Main.kt", formatToolAction("read_file", """{"path":"src/Main.kt"}"""))
        assertEquals("search: kotlin flow", formatToolAction("search", """{"query":"kotlin flow"}"""))
        assertEquals("fetch: https://example.com", formatToolAction("fetch", """{"url":"https://example.com"}"""))
    }

    @Test
    fun `falls back to bare tool name on blank malformed or missing key`() {
        assertEquals("run_shell", formatToolAction("run_shell", ""))
        assertEquals("run_shell", formatToolAction("run_shell", "{bad json"))
        assertEquals("custom", formatToolAction("custom", """{"foo":"bar"}"""))
    }
}
