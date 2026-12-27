package com.mobileagent.data.linux

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class TerminalSessionTest {

    private val scope = CoroutineScope(Dispatchers.IO + Job())

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun outputLinesAppearInState() {
        val shell = FakeShell()
        val session = newSession(shell)

        shell.feed("hello")
        shell.feed("world")
        awaitUntil { session.fullText().contains("world") }

        assertEquals(listOf("hello", "world"), session.state.value.lines)
    }

    @Test
    fun cwdMarkerUpdatesCurrentDirectory() {
        val shell = FakeShell()
        val session = newSession(shell)

        shell.feed("__CWD__/workspace")
        awaitUntil { session.state.value.cwd == "/workspace" }
    }

    @Test
    fun exitMarkerClearsRunningAndReportsNonZeroCode() {
        val shell = FakeShell()
        val session = newSession(shell)

        session.send("ls")
        assertTrue(session.state.value.running)

        shell.feed("__EXIT__3")
        shell.feed("after")
        awaitUntil { session.fullText().endsWith("after") }

        assertFalse(session.state.value.running)
        assertTrue(session.fullText().contains("退出码 3"))
    }

    @Test
    fun exitCodeZeroDoesNotPrintAnErrorLine() {
        val shell = FakeShell()
        val session = newSession(shell)

        session.send("true")
        shell.feed("__EXIT__0")
        shell.feed("after")
        awaitUntil { session.fullText().endsWith("after") }

        assertFalse(session.state.value.running)
        assertFalse(session.fullText().contains("退出码"))
    }

    @Test
    fun sendEchoesPromptAndRecordsHistory() {
        val shell = FakeShell()
        val session = newSession(shell)

        session.send("ls -la")

        assertTrue(session.fullText().contains("$ ls -la"))
        assertEquals(listOf("ls -la"), session.history)
        assertTrue(shell.writtenText().contains("ls -la"))
        assertTrue(shell.writtenText().contains("__EXIT__"))
    }

    @Test
    fun blankCommandIsIgnored() {
        val shell = FakeShell()
        val session = newSession(shell)

        session.send("   ")

        assertTrue(session.history.isEmpty())
        assertTrue(session.fullText().isEmpty())
        assertFalse(session.state.value.running)
    }

    @Test
    fun processEofMarksSessionDead() {
        val shell = FakeShell()
        val session = newSession(shell)

        shell.feed("bye")
        awaitUntil { session.fullText().contains("bye") }
        shell.eof()

        awaitUntil { !session.state.value.alive }
    }

    @Test
    fun failedShellFactoryMarksSessionDead() {
        val session = TerminalSession(
            id = 9,
            index = 9,
            notices = TerminalNotices(),
            scope = scope,
            shellFactory = { null }
        )

        session.start("/")

        assertFalse(session.state.value.alive)
        assertTrue(session.fullText().contains(TerminalNotices().dead))
    }

    @Test
    fun bufferDropsOldestLinesByCharacterBudget() {
        val shell = FakeShell()
        val session = newSession(shell)
        val big = "x".repeat(60_000)

        repeat(4) { shell.feed(big) }
        shell.feed("tail")
        awaitUntil { session.fullText().endsWith("tail") }

        // MAX_CHARS=200_000：第 4 条大行进来时裁掉最旧的一条，随后追加 tail
        assertEquals(4, session.state.value.lines.size)
        assertEquals(big, session.state.value.lines.first())
        assertEquals("tail", session.state.value.lines.last())
        assertTrue(session.fullText().length <= 200_000)
    }

    @Test
    fun bufferKeepsAtMostTwoThousandLines() {
        val shell = FakeShell()
        val session = newSession(shell)

        repeat(2_010) { shell.feed("l$it") }
        awaitUntil { session.state.value.lines.lastOrNull() == "l2009" }

        assertEquals(2_000, session.state.value.lines.size)
        assertEquals("l10", session.state.value.lines.first())
    }

    @Test
    fun clearEmptiesBufferAndResetsBudget() {
        val shell = FakeShell()
        val session = newSession(shell)

        shell.feed("first")
        awaitUntil { session.fullText() == "first" }
        session.clear()

        assertTrue(session.state.value.lines.isEmpty())

        shell.feed("second")
        awaitUntil { session.fullText() == "second" }
        assertEquals(listOf("second"), session.state.value.lines)
    }

    /**
     * interrupt() 会 cancel 旧 reader 并立刻 start() 新会话。
     * 旧 reader 从阻塞的 readLine 返回后，不能再把新会话的 alive 冲成 false
     * （否则界面显示「会话已结束」，中断后终端直接不可用）。
     */
    @Test
    fun interruptKeepsRestartedSessionAliveWhenOldReaderWakesUp() {
        val first = FakeShell()
        val second = FakeShell()
        var started = 0
        val session = TerminalSession(
            id = 7,
            index = 7,
            notices = TerminalNotices(),
            scope = scope,
            shellFactory = {
                started++
                if (started == 1) first.process() else second.process()
            }
        )
        session.start("/root")
        awaitUntil { session.state.value.alive }

        session.interrupt()

        // 旧进程这时才结束：旧 reader 解除阻塞并走完退出路径
        first.eof()
        awaitUntil { session.fullText().contains(TerminalNotices().restarted) }

        // 重启后的会话必须还活着，并能继续收到新进程的输出
        assertTrue("中断后会话被旧 reader 误标记为已结束", session.state.value.alive)
        second.feed("after-restart")
        awaitUntil { session.fullText().contains("after-restart") }
    }

    private fun newSession(shell: FakeShell): TerminalSession {
        val session = TerminalSession(
            id = 1,
            index = 1,
            notices = TerminalNotices(),
            scope = scope,
            shellFactory = { shell.process() }
        )
        session.start("/root")
        return session
    }

    private fun awaitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        fail("等待条件超时")
    }

    /** 可注入输出的假 shell 进程：feed() 模拟一行输出，eof() 模拟进程结束。 */
    private class FakeShell {
        private val pipeOut = PipedOutputStream()
        private val pipeIn = PipedInputStream(pipeOut, 256 * 1024)
        private val written = StringBuilder()

        fun process(): Process = object : Process() {
            override fun getOutputStream(): OutputStream = object : OutputStream() {
                override fun write(b: Int) {
                    synchronized(written) { written.append(b.toChar()) }
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    synchronized(written) { written.append(String(b, off, len)) }
                }
            }

            override fun getInputStream(): InputStream = pipeIn

            override fun getErrorStream(): InputStream = pipeIn

            override fun waitFor(): Int = 0

            override fun exitValue(): Int = 0

            override fun destroy() {}
        }

        fun feed(line: String) {
            pipeOut.write((line + "\n").toByteArray())
            pipeOut.flush()
        }

        fun eof() {
            pipeOut.close()
        }

        fun writtenText(): String = synchronized(written) { written.toString() }
    }
}
