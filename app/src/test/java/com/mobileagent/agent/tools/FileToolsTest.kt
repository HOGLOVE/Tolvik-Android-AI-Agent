package com.mobileagent.agent.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FileTools.kt 纯函数测试（第二轮补齐）。
 *
 * 与既有测试的分工，避免重复：
 * - EditFileTest.kt 已覆盖 applyEdit 的「唯一成功 / 未找到 / 多次不唯一 / replace_all / 空 old」，
 *   countOccurrences 的基本计数，writeContentArg 的缺失/空串/非字符串/JsonNull。
 * - ReadFileSliceTest.kt 已覆盖 renderReadSlice 的整读、尾换行整读、区间、startLine-only、
 *   cap 截断、行边界截断、endLine 上限、超 EOF 区间，以及 optionalIntArg 的缺失/整数/字符串/浮点。
 *
 * 本文件只补上述两份未覆盖的分支：
 * - renderReadSlice：startLine 为 0/负数时的钳位、仅给 endLine、空区间落在「末尾」形态、
 *   空文本、maxChars=0、尾换行文本只读最后一行。
 * - applyEdit：多行唯一匹配、new_string 为空（删除语义）、replace_all=true 但未找到、
 *   old==new 幂等。
 * - countOccurrences：重叠不计数、空子串、子串长于原文。
 * - optionalIntArg：按 key 隔离取值。
 *
 * 不构造任何 Tool 实例：FileTools 里的 6 个工具类都要求非空 WorkspaceProvider，
 * 而 WorkspaceProvider 是 final class、构造需 Context（详见交付报告的跳过项）。
 */
class FileToolsTest {

    /** 5 行、无尾换行：alpha / beta / gamma / delta / epsilon */
    private val text = "alpha\nbeta\ngamma\ndelta\nepsilon"

    // ---------- renderReadSlice ----------

    /** startLine 传 0 或负数时钳到第 1 行，而不是抛异常或算出空区间。 */
    @Test
    fun negativeStartLineIsClampedToFirstLine() {
        val out = renderReadSlice(text, startLine = -5, endLine = 3, maxChars = 60_000)
        assertEquals("[行 1–3/共 5 行]\nalpha\nbeta\ngamma", out)

        // startLine=0 且未给 endLine 时 rawFrom<=1 命中原样返回的短路分支
        assertEquals(text, renderReadSlice(text, startLine = 0, endLine = null, maxChars = 60_000))
    }

    /** 只给 endLine、不给 startLine：从第 1 行切到 endLine，且带前缀（未读全）。 */
    @Test
    fun endLineOnlySlicesFromFirstLine() {
        val out = renderReadSlice(text, startLine = null, endLine = 2, maxChars = 60_000)
        assertEquals("[行 1–2/共 5 行]\nalpha\nbeta", out)

        // 只给 endLine 且恰好覆盖全文 -> 不算 partial，无前缀
        val whole = renderReadSlice(text, startLine = null, endLine = 5, maxChars = 60_000)
        assertEquals(text, whole)
    }

    /** 起始行超出 EOF 且没给 endLine：空区间提示里的终点要写成「末尾」。 */
    @Test
    fun emptyRangeBeyondEofMentionsTail() {
        val out = renderReadSlice(text, startLine = 9, endLine = null, maxChars = 60_000)
        assertEquals("（空区间：文件共 5 行，请求第 9–末尾 行）", out)
    }

    /** 空文本：整读直接返回空串；按行算时被当成 1 行（空串 lines() 的唯一元素）。 */
    @Test
    fun emptyTextIsWholeReadAndCountsOneLine() {
        assertEquals("", renderReadSlice("", startLine = null, endLine = null, maxChars = 100))
        assertEquals("", renderReadSlice("", startLine = 1, endLine = null, maxChars = 100))
        assertEquals(
            "（空区间：文件共 1 行，请求第 2–末尾 行）",
            renderReadSlice("", startLine = 2, endLine = null, maxChars = 100)
        )
    }

    /** maxChars=0：一个字符都不给，但末行号仍如实报起始行，续读提示指向下一行。 */
    @Test
    fun zeroMaxCharsReportsOnlyTheFromLine() {
        val out = renderReadSlice(text, startLine = 3, endLine = null, maxChars = 0)
        // prefix 自带结尾换行、suffix 自带开头换行，capped 为空时两者相邻 -> 中间是两个 \n
        assertEquals(
            "[行 3–3/共 5 行，本次截断]\n" +
                "\n...(本次读到第 3 行；如需继续，请用相同 path 调用 read_file，并设置 startLine=4)",
            out
        )
    }

    /** 以 \n 结尾的文本读最后一行：尾换行不额外计行，区间 5–5 是正确的。 */
    @Test
    fun trailingNewlineSliceAtLastLine() {
        val withEol = "$text\n"
        val out = renderReadSlice(withEol, startLine = 5, endLine = null, maxChars = 60_000)
        assertEquals("[行 5–5/共 5 行]\nepsilon", out)
    }

    // ---------- applyEdit ----------

    /** 跨行 old_string 只出现一次 -> 成功替换（多行匹配是真实用法）。 */
    @Test
    fun applyEditReplacesUniqueMultiLineOldString() {
        val result = applyEdit("line1\nline2\nline3", "line1\nline2", "merged", replaceAll = false)
        assertEquals("merged\nline3", result.getOrThrow())
    }

    /** new_string 为空 = 删除该片段，属预期行为而非错误。 */
    @Test
    fun applyEditWithEmptyNewStringDeletesTheMatch() {
        val result = applyEdit("hello world", "world", "", replaceAll = false)
        assertEquals("hello ", result.getOrThrow())

        val whole = applyEdit("only", "only", "", replaceAll = false)
        assertEquals("", whole.getOrThrow())
    }

    /** replace_all=true 也不会把「未找到」当成功：count==0 的检查在前。 */
    @Test
    fun replaceAllStillFailsWhenNotFound() {
        val result = applyEdit("abc", "zzz", "y", replaceAll = true)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.contains("未在文件中找到"))
    }

    /** old_string 与 new_string 相同：唯一匹配照常成功，内容不变（幂等，不是异常）。 */
    @Test
    fun applyEditSameTextIsIdempotent() {
        val result = applyEdit("keep me", "keep me", "keep me", replaceAll = false)
        assertEquals("keep me", result.getOrThrow())
    }

    /** 不唯一时的报错要带上真实次数，模型据此判断是要更多上下文还是要 replace_all。 */
    @Test
    fun applyEditReportsExactOccurrenceCount() {
        val result = applyEdit("a a a", "a", "b", replaceAll = false)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.contains("出现 3 次"))
    }

    // ---------- countOccurrences ----------

    /** 计数是非重叠的：向前推进 sub.length 而不是 1。 */
    @Test
    fun countOccurrencesIsNonOverlapping() {
        // "aaaa" 找 "aa"：位置 0 与 2 命中，位置 1 的重叠不算
        assertEquals(2, countOccurrences("aaaa", "aa"))
        // "aaa" 找 "aa"：位置 0 命中后从索引 2 继续，只剩 "a" 不足长 -> 只算 1 次
        assertEquals(1, countOccurrences("aaa", "aa"))
    }

    /** 空子串返回 0（不进入死循环），子串长于原文返回 0。 */
    @Test
    fun countOccurrencesHandlesEmptyAndTooLongSub() {
        assertEquals(0, countOccurrences("abc", ""))
        assertEquals(0, countOccurrences("", "abc"))
        assertEquals(0, countOccurrences("ab", "abc"))
        // 全等时算 1 次
        assertEquals(1, countOccurrences("abc", "abc"))
    }

    // ---------- optionalIntArg ----------

    /** 按 key 取值，互不串味：键名写错时按缺省处理，不误读别的键。 */
    @Test
    fun optionalIntArgIsolatesByKey() {
        val args = buildJsonObject {
            put("endLine", 7)
            put("path", "a.txt")
        }
        assertEquals(7, optionalIntArg(args, "endLine"))
        assertNull(optionalIntArg(args, "startLine"))

        // 负数同样如实返回（钳位逻辑在 renderReadSlice，不在参数解析）
        val neg = buildJsonObject { put("startLine", -2) }
        assertEquals(-2, optionalIntArg(neg, "startLine"))
    }

    // ---------- applyPatchHunks ----------

    @Test
    fun applyPatchHunksAppliesSequentially() {
        val src = "alpha\nbeta\ngamma\n"
        val res = applyPatchHunks(
            src,
            listOf(
                PatchHunk("alpha", "ALPHA"),
                PatchHunk("gamma", "GAMMA")
            )
        )
        assertTrue(res.isSuccess)
        assertEquals("ALPHA\nbeta\nGAMMA\n", res.getOrNull())
    }

    @Test
    fun applyPatchHunksFailsAtomicallyOnMissingSecondHunk() {
        val src = "alpha\nbeta\n"
        val res = applyPatchHunks(
            src,
            listOf(
                PatchHunk("alpha", "ALPHA"),
                PatchHunk("missing", "MISSING")
            )
        )
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()?.message?.contains("hunks[1]") == true)
    }
}
