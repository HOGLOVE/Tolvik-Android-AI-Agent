package com.mobileagent.agent.tools

import com.mobileagent.agent.ToolTrust
import com.mobileagent.util.AppLog
import com.mobileagent.util.LogLevel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ReadAppLogToolTest {

    private lateinit var root: File

    @Before fun setUp() {
        root = Files.createTempDirectory("read-applog-tool-test").toFile()
        AppLog.setRootForTest(root)
    }

    @After fun tearDown() {
        AppLog.clear()
        root.deleteRecursively()
    }

    @Test fun `dump without filters reads all three levels`() {
        AppLog.error("agent", "E1")
        AppLog.info("chat", "I1")
        AppLog.trace("trace", "T1")
        // 入队是异步的，先触发一次 flush 再落盘检查
        AppLog.entries()

        val text = AppLog.dump(null, null, 60_000)
        assertTrue(text.contains("E1"))
        assertTrue(text.contains("I1"))
        assertTrue(text.contains("T1"))
    }

    @Test fun `dump with level filter reads only that level`() {
        AppLog.error("agent", "E1")
        AppLog.info("chat", "I1")
        AppLog.trace("trace", "T1")
        AppLog.entries()

        val text = AppLog.dump(LogLevel.ERROR, null, 60_000)
        assertTrue(text.contains("E1"))
        assertFalse(text.contains("I1"))
        assertFalse(text.contains("T1"))
    }

    @Test fun `dump with unmatched date returns empty`() {
        AppLog.error("agent", "E1")
        AppLog.entries()

        assertEquals("", AppLog.dump(null, "2000-01-01", 60_000))
    }

    @Test fun `dump respects limit and starts at a full line`() {
        AppLog.error("agent", "0123456789-early")
        AppLog.error("agent", "ABCDEFGHIJ-mid")
        AppLog.error("agent", "Z-last")
        AppLog.entries()

        val text = AppLog.dump(null, null, 40)
        assertTrue("截断长度应受控: ${text.length}", text.length <= 100)
        // tailFromLineBoundary 语义：超限时从 cut 之后的第一个换行后开始（完整行），保留尾部最新行
        assertTrue("应保留尾部最新内容: $text", text.contains("Z-last"))
        assertFalse("不应从半行开头: $text", text.startsWith("FGHIJ-mid"))
    }

    @Test fun `tool metadata and invoke`() = runBlocking {
        AppLog.error("agent", "E1")
        AppLog.info("chat", "I1")
        AppLog.entries()

        val tool = ReadAppLogTool()
        assertEquals("read_app_log", tool.name)
        assertTrue(tool.isReadOnly)
        assertEquals(ToolTrust.UNTRUSTED, tool.trust)

        val result = tool.invoke(buildJsonObject { put("level", "ERROR") })
        assertFalse(result.isError)
        assertTrue(result.text.contains("E1"))
        assertFalse(result.text.contains("I1"))
    }
}
