package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ShellCompat] 的契约测试。
 *
 * 重点是「改写后仍能过白名单」这一条不变式：改写产物含 `|`，所以必须先用原始命令
 * 过 [isCommandAllowed]，否则配了 `^grep\b` 白名单的机器上这条兼容能力永远用不上。
 */
class ShellCompatTest {

    @Test
    fun rewritesIncludeGrepToFindXargs() {
        val result = ShellCompat.normalize("grep -rn --include=*.kt foo app/src")

        assertTrue(result.applied)
        assertNull(result.warning)
        assertEquals("find app/src -name '*.kt' -print0 | xargs -0 grep foo", result.command)
    }

    @Test
    fun keepsIgnoreCaseFlagOnGrepSide() {
        val result = ShellCompat.normalize("grep -rin --include=*.md TODO docs")

        assertTrue(result.applied)
        assertTrue(result.command.startsWith("find docs -name '*.md'"))
        assertTrue(result.command.contains("xargs -0 grep -i TODO"))
    }

    @Test
    fun leavesNonTargetCommandUntouched() {
        val command = "ls -la app/src"
        val result = ShellCompat.normalize(command)

        assertFalse(result.applied)
        assertEquals(command, result.command)
        assertNull(result.warning)
    }

    @Test
    fun leavesCommandWithPipeUntouched() {
        // 已经自己拼了管道：语义由用户掌控，不能再改写
        val command = "grep -rn --include=*.kt foo app/src | head -20"
        val result = ShellCompat.normalize(command)

        assertFalse(result.applied)
        assertEquals(command, result.command)
    }

    @Test
    fun refusesPathWithWhitespace() {
        val command = "grep -r --include=*.kt foo my dir"
        val result = ShellCompat.normalize(command)

        // 多出的空格让目录分成两段，正则整体不匹配 → 原样返回，不能瞎猜
        assertFalse(result.applied)
        assertNull(result.warning)
    }

    @Test
    fun warnsOnExcludeInsteadOfRewriting() {
        val result = ShellCompat.normalize("grep -rn --exclude=*.log foo app/src")

        assertFalse(result.applied)
        assertNotNull(result.warning)
        assertTrue(result.warning!!.contains("exclude"))
    }

    @Test
    fun emptyCommandIsUntouched() {
        assertFalse(ShellCompat.normalize("").applied)
        assertFalse(ShellCompat.normalize("   ").applied)
    }

    /**
     * 关键回归：改写后含 `|`，若先改写后校验必然被白名单拒。
     * 这里断言「原始命令能过白名单」且「白名单非空时改写产物不能直接过」——
     * 这正是 [ShellTool.invoke] 必须先校验再加改写的理由。
     */
    @Test
    fun allowlistMustSeeOriginalCommandNotRewritten() {
        val allowlist = "^grep\\b"

        assertTrue(isCommandAllowed("grep -rn --include=*.kt foo app/src", allowlist))

        val rewritten = ShellCompat.normalize("grep -rn --include=*.kt foo app/src").command
        assertFalse(
            "改写产物含管道，白名单非空时必被元字符规则拒绝——所以校验必须先做",
            isCommandAllowed(rewritten, allowlist)
        )
    }
}
