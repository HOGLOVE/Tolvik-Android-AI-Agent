package com.mobileagent.ui.settings

import com.mobileagent.ui.settings.components.canExpandMessage
import com.mobileagent.ui.settings.screens.filterLogEntries
import com.mobileagent.util.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 错误日志页的逻辑级测试。
 *
 * 分层验证：
 * 1. 把筛选与「可展开」判断抽成纯函数，直接 JVM 单测；
 * 2. Composable 的筛选、搜索与删除/清空确认由
 *    [com.mobileagent.ui.settings.screens.LogScreenInstrumentedTest] 在设备上真实交互验证，
 *    不再使用读源码字符串的守卫式断言。
 */
class LogScreenLogicTest {

    private fun entry(level: String, module: String, message: String = "m", tag: String = "t"): LogEntry =
        LogEntry(
            id = "$module-$level-$message",
            level = level,
            module = module,
            date = "2026-03-10",
            time = "10:00:00",
            tag = tag,
            message = message,
            file = File("unused.log"),
            start = 0L,
            end = 0L
        )

    private val sample = listOf(
        entry("ERROR", "agent", "boom"),
        entry("INFO", "system", "ok"),
        entry("ERROR", "chat", "chat boom"),
        entry("WARN", "plugin", "400/11133 降级 cache_retention", tag = "JsPlugin")
    )

    // ---- 1. 纯函数：筛选 ----

    @Test
    fun `errorsOnly keeps only ERROR entries`() {
        val visible = filterLogEntries(sample, errorsOnly = true, module = null)
        assertEquals(listOf("boom", "chat boom"), visible.map { it.message })
    }

    @Test
    fun `errorsOnly false keeps all levels`() {
        val visible = filterLogEntries(sample, errorsOnly = false, module = null)
        assertEquals(4, visible.size)
    }

    @Test
    fun `warnOnly keeps only WARN entries`() {
        val visible = filterLogEntries(sample, errorsOnly = false, module = null, warnOnly = true)
        assertEquals(listOf("400/11133 降级 cache_retention"), visible.map { it.message })
    }

    @Test
    fun `query filters case-insensitively on message and tag`() {
        val byMessage = filterLogEntries(sample, errorsOnly = false, module = null, query = "cache_retention")
        assertEquals(listOf("400/11133 降级 cache_retention"), byMessage.map { it.message })
        val byTag = filterLogEntries(sample, errorsOnly = false, module = null, query = "PLUGIN")
        assertEquals(1, byTag.size)
        val combined = filterLogEntries(sample, errorsOnly = true, module = null, query = "boom")
        assertEquals(listOf("boom", "chat boom"), combined.map { it.message })
        assertTrue(filterLogEntries(sample, errorsOnly = false, module = null, query = "不存在").isEmpty())
    }

    @Test
    fun `module filter narrows to a single module`() {
        val visible = filterLogEntries(sample, errorsOnly = false, module = "agent")
        assertEquals(listOf("agent"), visible.map { it.module })
    }

    @Test
    fun `errorsOnly and module filter combine`() {
        val agentErrors = filterLogEntries(sample, errorsOnly = true, module = "agent")
        assertEquals(listOf("boom"), agentErrors.map { it.message })
        // 只筛级别不过滤模块：agent 与 chat 各一条 ERROR
        assertEquals(2, filterLogEntries(sample, errorsOnly = true, module = null).size)
        // 只筛模块不过滤级别：agent 只有一条（ERROR）
        assertEquals(listOf("boom"), filterLogEntries(sample, errorsOnly = false, module = "agent").map { it.message })
    }

    @Test
    fun `empty input yields empty output`() {
        assertTrue(filterLogEntries(emptyList(), errorsOnly = true, module = null).isEmpty())
    }

    // ---- 2. 纯函数：可展开判断 ----

    @Test
    fun `short single line message is not expandable`() {
        assertFalse(canExpandMessage("boom"))
        assertFalse(canExpandMessage(""))
        assertFalse(canExpandMessage("a".repeat(160)))
    }

    @Test
    fun `message over 160 chars is expandable`() {
        assertTrue(canExpandMessage("a".repeat(161)))
    }

    @Test
    fun `more than three lines is expandable`() {
        assertFalse(canExpandMessage("1\n2\n3"))
        assertTrue(canExpandMessage("1\n2\n3\n4"))
    }

}
