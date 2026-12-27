package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * run_shell 的超时钳制与输出收敛。
 *
 * 真正「跑进程 + 中途取消」需要 `/system/bin/sh`，JVM 单测给不了；
 * 这里钉住的是取消路径之外的纯逻辑——越界超时值、stdout/stderr 合并、截断提示。
 */
class ShellTimeoutAndOutputTest {

    @Test
    fun missingTimeoutUsesDefault() {
        assertEquals(30, shellTimeoutSeconds(null, default = 30, max = 120))
        assertEquals(30, shellTimeoutSeconds("", default = 30, max = 120))
        assertEquals(30, shellTimeoutSeconds("abc", default = 30, max = 120))
    }

    @Test
    fun timeoutIsClampedIntoRange() {
        assertEquals(120, shellTimeoutSeconds("9999", default = 30, max = 120))
        assertEquals(1, shellTimeoutSeconds("0", default = 30, max = 120))
        assertEquals(1, shellTimeoutSeconds("-5", default = 30, max = 120))
        assertEquals(45, shellTimeoutSeconds("45", default = 30, max = 120))
    }

    @Test
    fun blankOutputShowsPlaceholder() {
        assertEquals("(无输出)", shellOutputBody("", ""))
        assertEquals("(无输出)", shellOutputBody("  \n", " "))
    }

    @Test
    fun stderrIsMergedAfterStdout() {
        val body = shellOutputBody("done", "warning: x")
        assertEquals("done\n[stderr] warning: x", body)
    }

    @Test
    fun stderrOnlyOutputKeepsPrefix() {
        assertEquals("[stderr] boom", shellOutputBody("", "boom"))
    }

    @Test
    fun longOutputIsTruncatedWithNotice() {
        val body = shellOutputBody("y".repeat(50), "", max = 10)
        assertEquals(10, body.substringBefore("\n...(输出已截断)").length)
        assertTrue(body.endsWith("\n...(输出已截断)"))
    }

    @Test
    fun shortOutputHasNoTruncationNotice() {
        val body = shellOutputBody("short", "", max = 10)
        assertTrue("未截断时不该出现提示", !body.contains("已截断"))
    }
}
