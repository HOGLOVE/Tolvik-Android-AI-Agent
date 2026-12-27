package com.mobileagent.data.linux

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalProtocolTest {

    @Test
    fun parsesMarkersAndOutput() {
        assertEquals(TerminalMarkers.Line.Exit(0), TerminalMarkers.parse("__EXIT__0"))
        assertEquals(TerminalMarkers.Line.Exit(127), TerminalMarkers.parse("__EXIT__127"))
        assertEquals(TerminalMarkers.Line.Cwd("/root"), TerminalMarkers.parse("__CWD__/root"))
        assertEquals(TerminalMarkers.Line.Output("hello"), TerminalMarkers.parse("hello"))
        // 畸形标记（退出码不可解析）当 0 以外的未知码处理
        assertEquals(TerminalMarkers.Line.Exit(-1), TerminalMarkers.parse("__EXIT__x"))
    }

    @Test
    fun trailerEchoesExitCodeAndCwd() {
        assertEquals(
            listOf("echo __EXIT__${'$'}?", "echo __CWD__${'$'}PWD"),
            TerminalMarkers.trailer()
        )
    }

    @Test
    fun historyWalksFromNewestToOldest() {
        val history = listOf("ls", "pwd", "whoami")

        // 首次向上：取最新的 whoami
        assertEquals(0 to "whoami", TerminalHistory.move(history, -1, up = true, current = "draft"))
        // 继续向上：更旧的一条
        assertEquals(1 to "pwd", TerminalHistory.move(history, 0, up = true, current = "whoami"))
        assertEquals(2 to "ls", TerminalHistory.move(history, 1, up = true, current = "pwd"))
        // 到顶后停在最旧的一条
        assertEquals(2 to "ls", TerminalHistory.move(history, 2, up = true, current = "ls"))
        // 向下回到更新的
        assertEquals(1 to "pwd", TerminalHistory.move(history, 2, up = false, current = "ls"))
        // 再向下回到"正在编辑"
        assertEquals(-1 to "", TerminalHistory.move(history, 0, up = false, current = "whoami"))
    }

    @Test
    fun historyHandlesEmptyList() {
        assertEquals(-1 to "draft", TerminalHistory.move(emptyList(), -1, up = true, current = "draft"))
    }

    @Test
    fun historyRecordSkipsBlankAndRepeats() {
        assertEquals(listOf("ls"), TerminalHistory.record(emptyList(), "ls"))
        assertEquals(listOf("ls"), TerminalHistory.record(listOf("ls"), "ls"))
        assertEquals(listOf("ls", "pwd"), TerminalHistory.record(listOf("ls"), "pwd"))
        assertEquals(listOf("ls"), TerminalHistory.record(listOf("ls"), "  "))
    }
}
