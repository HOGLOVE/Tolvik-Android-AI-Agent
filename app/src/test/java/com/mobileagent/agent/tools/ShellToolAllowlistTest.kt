package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * run_shell 白名单：正则 LRU 缓存 + 字面量词边界加固。
 */
class ShellToolAllowlistTest {

    @Before
    fun setUp() = clearAllowlistRegexCache()

    // ---------------------------------------------------------------- 缓存复用

    @Test
    fun samePatternReusesCachedRegex() {
        val a = compileAllowlistRegex("ls")
        val b = compileAllowlistRegex("ls")
        // 命中缓存应返回同一实例（而非每次 new Regex）
        assertSame(a, b)
    }

    @Test
    fun differentPatternsCompileDifferentRegex() {
        val a = compileAllowlistRegex("ls")
        val b = compileAllowlistRegex("git status")
        assertNotSame(a, b)
    }

    @Test
    fun cacheSurvivesUpToCapacityAndEvictsEldest() {
        // 填满 128 容量后继续插入，最久未用的应被淘汰（下次编译产生新实例）。
        val first = compileAllowlistRegex("literal_0")
        for (i in 1..128) compileAllowlistRegex("literal_$i")
        val afterEviction = compileAllowlistRegex("literal_0")
        assertFalse("超过容量后最久未用项应被淘汰并重编译", first === afterEviction)
    }

    // ---------------------------------------------------------------- 字面量边界

    @Test
    fun literalCommandDoesNotMatchPrefixWithExtraChars() {
        // 核心加固：`ls` 不得放行 `lsfoo`（旧实现 Regex("ls").find 从 0 命中会误放行）。
        assertTrue(isCommandAllowed("ls", "ls"))
        assertTrue(isCommandAllowed("ls -la", "ls"))
        assertFalse(isCommandAllowed("lsfoo", "ls"))
        assertFalse(isCommandAllowed("lsof -i", "ls"))
    }

    @Test
    fun literalCommandWithSpacesUsesWordBoundary() {
        assertTrue(isCommandAllowed("git status", "git status"))
        assertTrue(isCommandAllowed("git status --short", "git status"))
        assertFalse(isCommandAllowed("git statusfoo", "git status"))
    }

    @Test
    fun explicitRegexCompatibilityPreserved() {
        // 用户显式正则（含元字符）按原样编译，语义不变。
        assertTrue(isCommandAllowed("ls", "^ls\\b"))
        assertFalse(isCommandAllowed("lsfoo", "^ls\\b"))
        assertTrue(isCommandAllowed("git log --oneline", "^git log.*"))
        assertFalse(isCommandAllowed("sudo ls", "^ls"))
    }

    @Test
    fun shellMetaCharactersStillBlocked() {
        // 白名单生效时命令含 shell 元字符一律拒绝（即使前缀匹配字面量）。
        assertFalse(isCommandAllowed("ls; rm -rf /", "ls"))
        assertFalse(isCommandAllowed("ls && whoami", "ls"))
        assertFalse(isCommandAllowed("ls | grep x", "ls"))
        assertFalse(isCommandAllowed("ls\nrm", "ls"))
        assertFalse(isCommandAllowed("echo $(id)", "echo"))
    }

    // ---------------------------------------------------------------- 非法正则

    @Test
    fun invalidRegexDoesNotCrash() {
        // 非法正则不崩：等价于「此项不匹配」，其他合法项仍生效。
        assertFalse(isCommandAllowed("anything", "["))
        assertTrue(isCommandAllowed("ls", "[\nls")) // 非法项 + 合法项：合法项仍放行
        assertNullSafe(compileAllowlistRegex("("))
    }

    private fun assertNullSafe(value: Regex?) {
        assertTrue("非法正则应返回 null 而不是抛异常", value == null)
    }

    // ---------------------------------------------------------------- 空白名单

    @Test
    fun emptyAllowlistAllowsEverything() {
        assertTrue(isCommandAllowed("anything at all", ""))
        assertTrue(isCommandAllowed("rm -rf /", "   \n  "))
    }

    @Test
    fun blankCommandIsRejectedWhenAllowlistActive() {
        assertFalse(isCommandAllowed("   ", "ls"))
    }

    @Test
    fun multiplePatternsAnyMatchWins() {
        assertTrue(isCommandAllowed("pwd", "ls\npwd\nwhoami"))
        assertTrue(isCommandAllowed("whoami", "ls\npwd\nwhoami"))
        assertFalse(isCommandAllowed("lsfoo", "ls\npwd\nwhoami"))
    }
}
