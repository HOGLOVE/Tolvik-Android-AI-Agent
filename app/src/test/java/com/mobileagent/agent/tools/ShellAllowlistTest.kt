package com.mobileagent.agent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellAllowlistTest {

    @Test
    fun emptyAllowlistAllowsEverything() {
        assertTrue(isCommandAllowed("rm -rf /", ""))
        assertTrue(isCommandAllowed("rm -rf /", "   \n  "))
    }

    @Test
    fun matchesAnyLineAsRegex() {
        val allowlist = "^ls\\b\n^cat\\s"

        assertTrue(isCommandAllowed("ls -la", allowlist))
        assertTrue(isCommandAllowed("cat a.txt", allowlist))
        assertFalse(isCommandAllowed("rm -rf /", allowlist))
    }

    @Test
    fun trimsAndSkipsBlankLines() {
        val allowlist = "  ^echo  \n\n   \n^pwd$"

        assertTrue(isCommandAllowed("echo hi", allowlist))
        assertTrue(isCommandAllowed("pwd", allowlist))
    }

    @Test
    fun invalidRegexNeverMatches() {
        assertFalse(isCommandAllowed("anything", "("))
    }

    @Test
    fun rejectsShellMetaCharsWhenAllowlistActive() {
        val allowlist = "^ls\\b"

        assertFalse(isCommandAllowed("ls; rm -rf x", allowlist))
        assertFalse(isCommandAllowed("ls | sh", allowlist))
        assertFalse(isCommandAllowed("ls && rm x", allowlist))
        assertFalse(isCommandAllowed("ls `rm x`", allowlist))
        assertFalse(isCommandAllowed("ls $(rm x)", allowlist))
        assertFalse(isCommandAllowed("ls > /sdcard/x", allowlist))
        assertFalse(isCommandAllowed("ls < x", allowlist))
        assertFalse(isCommandAllowed("ls\nrm x", allowlist))
        assertFalse(isCommandAllowed("ls\rrm x", allowlist))
    }

    @Test
    fun plainArgsStillAllowedWithPrefixPattern() {
        assertTrue(isCommandAllowed("ls -la /sdcard", "^ls\\b"))
        assertTrue(isCommandAllowed("echo \$HOME", "^echo\\b"))
    }

    @Test
    fun rejectsCommandWithDisallowedPrefix() {
        val allowlist = "^ls\\b\n^cat\\s"

        // 白名单命令不在开头：不得因为命令中间含 ls/cat 就放行
        assertFalse(isCommandAllowed("sudo ls", allowlist))
        assertFalse(isCommandAllowed("sudo cat /data/data/com.mobileagent/x", allowlist))
        assertFalse(isCommandAllowed("env X=1 ls", allowlist))
        assertFalse(isCommandAllowed("nohup ls", allowlist))
    }

    @Test
    fun patternWithoutAnchorStillRequiresStartMatch() {
        // 用户写不带 ^ 的模式时，同样要求匹配从命令开头起算
        val allowlist = "ls\\b"

        assertTrue(isCommandAllowed("ls -la", allowlist))
        assertFalse(isCommandAllowed("sudo ls", allowlist))
    }

    @Test
    fun blankCommandRejectedWhenAllowlistActive() {
        assertFalse(isCommandAllowed("   ", "^ls\\b"))
    }

    @Test
    fun emptyAllowlistIgnoresMetaChars() {
        assertTrue(isCommandAllowed("ls; pwd", ""))
    }
}
