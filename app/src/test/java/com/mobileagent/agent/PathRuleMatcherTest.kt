package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 路径规则 glob 语义（1.23.106）：把「哪条规则该注入」这件事钉死在单测里。
 *
 * 这些用例不是为了覆盖率，而是每条对应一个真实踩过的坑：
 * `**` 能不能零段、`*` 会不会越界跨段、无斜杠模式在深层目录还灵不灵。
 * 语义一旦松动，表现是「规则静默不注入」或「每次工具结果都被灌一遍」，都很难现场排查。
 */
class PathRuleMatcherTest {

    // ---- `**` 跨段 ----

    @Test
    fun doubleStarMatchesAcrossSegments() {
        assertTrue(PathRuleMatcher.match(listOf("docs/**/*.md"), "docs/a/b/c.md"))
        assertTrue(PathRuleMatcher.match(listOf("**/*.kt"), "a/b/c/d.kt"))
    }

    @Test
    fun doubleStarMatchesZeroSegments() {
        // 最容易写错的一条：`**/` 若翻成 `.*` + `/`，就要求至少一层目录，
        // 于是 `src/**/*.kt` 反而漏掉最浅的 `src/Foo.kt`。
        assertTrue(PathRuleMatcher.match(listOf("src/**/*.kt"), "src/Foo.kt"))
        assertTrue(PathRuleMatcher.match(listOf("src/**/*.kt"), "src/a/b/Foo.kt"))
    }

    @Test
    fun bareDoubleStarMatchesEverything() {
        assertTrue(PathRuleMatcher.match(listOf("**"), "a/b/c.kt"))
        assertTrue(PathRuleMatcher.match(listOf("**"), "a.kt"))
    }

    // ---- `*` 不跨段 ----

    @Test
    fun singleStarDoesNotCrossSegment() {
        assertTrue(PathRuleMatcher.match(listOf("src/*.kt"), "src/Foo.kt"))
        // 越过一层目录就不该命中，否则「只给顶层文件定的规则」会污染整棵子树
        assertFalse(PathRuleMatcher.match(listOf("src/*.kt"), "src/sub/Foo.kt"))
    }

    @Test
    fun singleStarCanMatchEmptyWithinSegment() {
        // `*` 是「零个或多个非分隔符」，空文件名部分也算命中（`a/` 归一化后即 `a`）
        assertTrue(PathRuleMatcher.match(listOf("a*"), "abc.kt"))
        assertTrue(PathRuleMatcher.match(listOf("src/*"), "src/Foo.kt"))
    }

    // ---- `?` 单字符 ----

    @Test
    fun questionMarkMatchesExactlyOneCharacter() {
        assertTrue(PathRuleMatcher.match(listOf("a?.kt"), "ab.kt"))
        assertFalse(PathRuleMatcher.match(listOf("a?.kt"), "a.kt"))
        assertFalse(PathRuleMatcher.match(listOf("a?.kt"), "abc.kt"))
    }

    @Test
    fun questionMarkDoesNotMatchSeparator() {
        // `?` 若翻成 `.`，`a?b` 就会把 `a/b` 当成命中，等于给 `?` 偷偷加了跨段能力
        assertFalse(PathRuleMatcher.match(listOf("a?b"), "a/b"))
        assertTrue(PathRuleMatcher.match(listOf("a?b"), "axb"))
    }

    // ---- 无斜杠模式等价于 `**/模式` ----

    @Test
    fun patternWithoutSlashMatchesBasenameAtAnyDepth() {
        assertTrue(PathRuleMatcher.match(listOf("*.ts"), "a.ts"))
        assertTrue(PathRuleMatcher.match(listOf("*.ts"), "x/y/z/a.ts"))
        assertFalse(PathRuleMatcher.match(listOf("*.ts"), "x/y/z/a.tsx"))
    }

    // ---- 大小写敏感 ----

    @Test
    fun matchingIsCaseSensitive() {
        assertFalse(PathRuleMatcher.match(listOf("*.KT"), "a.kt"))
        assertTrue(PathRuleMatcher.match(listOf("*.KT"), "a.KT"))
        // 目录段同样敏感
        assertFalse(PathRuleMatcher.match(listOf("Src/**"), "src/a.kt"))
    }

    // ---- 字面量按字面处理 ----

    @Test
    fun regexMetacharactersAreTreatedLiterally() {
        // 只认 `*` 和 `?`，其余一律字面：`+` 若漏转义会变成量词，`[` 会吞掉后半段模式
        assertTrue(PathRuleMatcher.match(listOf("lib/a+b.kt"), "lib/a+b.kt"))
        assertFalse(PathRuleMatcher.match(listOf("lib/a+b.kt"), "lib/aab.kt"))
        assertTrue(PathRuleMatcher.match(listOf("lib/[x].kt"), "lib/[x].kt"))
        assertFalse(PathRuleMatcher.match(listOf("lib/[x].kt"), "lib/x.kt"))
    }

    // ---- 路径归一化 ----

    @Test
    fun backslashesAndDotPrefixAreNormalized() {
        // 工具回显可能来自 Windows 风格路径或带 `./` 前缀，归一化后应命中同一条规则
        assertTrue(PathRuleMatcher.match(listOf("src/**/*.kt"), "src\\main\\Foo.kt"))
        assertTrue(PathRuleMatcher.match(listOf("src/*.kt"), "./src/Foo.kt"))
        assertTrue(PathRuleMatcher.match(listOf("src/*.kt"), "src//Foo.kt"))
    }

    // ---- 多规则命中 ----

    @Test
    fun matchedRulesReturnsAllHitsInDeclarationOrder() {
        val rules = listOf(
            "kotlin-style" to listOf("**/*.kt"),
            "android-ui" to listOf("app/src/main/**"),
            "markdown-docs" to listOf("*.md"),
            "gradle-build" to listOf("*.kts")
        )

        val hits = PathRuleMatcher.matchedRules(rules, "app/src/main/java/Foo.kt")

        // 顺序跟声明走，不跟命中路径的层级走：上层渲染注入内容时依赖这个稳定性
        assertEquals(listOf("kotlin-style", "android-ui"), hits)
    }

    @Test
    fun ruleWithMultiplePatternsHitsOnce() {
        // 一条规则写了多个 glob、其中多个都命中时，规则只出现一次
        val rules = listOf("multi" to listOf("**/*.kt", "app/**", "*.md"))

        assertEquals(listOf("multi"), PathRuleMatcher.matchedRules(rules, "app/Foo.kt"))
    }

    // ---- 空输入 ----

    @Test
    fun noMatchReturnsEmptyList() {
        val rules = listOf(
            "kotlin-style" to listOf("**/*.kt"),
            "markdown-docs" to listOf("*.md")
        )

        assertTrue(PathRuleMatcher.matchedRules(rules, "README.rst").isEmpty())
        assertTrue(PathRuleMatcher.matchedRules(emptyList(), "README.md").isEmpty())
    }

    @Test
    fun emptyPatternsNeverMatch() {
        assertFalse(PathRuleMatcher.match(emptyList(), "a.kt"))
        // 空串/空白 pattern 是配置失误，不能当成「匹配全部」，否则规则会灌进每一次工具结果
        assertFalse(PathRuleMatcher.match(listOf(""), "a.kt"))
        assertFalse(PathRuleMatcher.match(listOf("   "), "a.kt"))
        assertTrue(PathRuleMatcher.matchedRules(listOf("bad" to emptyList()), "a.kt").isEmpty())
    }

    @Test
    fun blankTouchedPathNeverMatches() {
        // 空路径不是「工作区根」，让它命中等于规则无条件注入
        assertFalse(PathRuleMatcher.match(listOf("**"), ""))
        assertFalse(PathRuleMatcher.match(listOf("*"), "   "))
        assertTrue(PathRuleMatcher.matchedRules(listOf("any" to listOf("**")), "").isEmpty())
    }
}
