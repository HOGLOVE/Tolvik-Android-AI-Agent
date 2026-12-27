package com.mobileagent.ui.chat

import com.mobileagent.model.AppearanceLimits
import com.mobileagent.model.ThemeSettings
import com.mobileagent.ui.common.readBoundedTextPreview
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LongTextDocumentConverterTest {

    @Test
    fun `ThemeSettings defaults keep autoConvertLongTextToDoc disabled and threshold at 2000`() {
        val defaults = ThemeSettings()
        assertFalse(defaults.autoConvertLongTextToDoc)
        assertEquals(2000, defaults.longTextToDocThreshold)
    }

    @Test
    fun `clampLongTextToDocThreshold enforces bounds and 100-char step rounding`() {
        assertEquals(500, AppearanceLimits.clampLongTextToDocThreshold(100))
        assertEquals(10000, AppearanceLimits.clampLongTextToDocThreshold(99999))
        assertEquals(2000, AppearanceLimits.clampLongTextToDocThreshold(2000))
        assertEquals(2100, AppearanceLimits.clampLongTextToDocThreshold(2060))
        assertEquals(2000, AppearanceLimits.clampLongTextToDocThreshold(2040))
    }

    @Test
    fun `shouldConvert honors custom threshold and ignores blank text`() {
        assertFalse(LongTextDocumentConverter.shouldConvert("   ", 500))
        assertFalse(LongTextDocumentConverter.shouldConvert("a".repeat(1999), 2000))
        assertTrue(LongTextDocumentConverter.shouldConvert("a".repeat(2000), 2000))
        assertTrue(LongTextDocumentConverter.shouldConvert("a".repeat(500), 500))
        assertFalse(LongTextDocumentConverter.shouldConvert("a".repeat(499), 500))
    }

    @Test
    fun `suggestExtension detects markdown headings and code fences`() {
        assertEquals("txt", LongTextDocumentConverter.suggestExtension("普通长文本内容"))
        assertEquals("md", LongTextDocumentConverter.suggestExtension("### 审查重点\n1. 并发问题"))
        assertEquals("md", LongTextDocumentConverter.suggestExtension("示例：\n```kotlin\nval a = 1\n```"))
        assertTrue(LongTextDocumentConverter.buildFileName("### 标题", 1700000000000L).endsWith(".md"))
        assertTrue(LongTextDocumentConverter.buildFileName("纯文本", 1700000000000L).endsWith(".txt"))
    }

    @Test
    fun `replaceBodyKeepingPrefix preserves quote prefix while replacing long body`() {
        val typed = "很长的正文内容"
        val full = "> 引用上文\n\n$typed"
        val notice = "已将超长文本转为文档附件（长文本.txt），请结合附件内容处理。"
        assertEquals(
            "> 引用上文\n\n$notice",
            LongTextDocumentConverter.replaceBodyKeepingPrefix(full, typed, notice)
        )
        assertEquals(
            notice,
            LongTextDocumentConverter.replaceBodyKeepingPrefix(typed, typed, notice)
        )
    }

    @Test
    fun `readBoundedTextPreview reads full multi-buffer UTF-8 file and flags true truncation`() {
        val temp = Files.createTempFile("preview_r6", ".txt").toFile()
        try {
            // 超过 8192 字符默认 BufferedReader 缓冲区，验证循环读满不提前截断
            val exactContent = "测".repeat(15_000)
            temp.writeText(exactContent, Charsets.UTF_8)
            val (text, truncated) = readBoundedTextPreview(temp, maxChars = 20_000)
            assertEquals(15_000, text.length)
            assertEquals(exactContent, text)
            assertFalse(truncated)

            val (clipped, isTruncated) = readBoundedTextPreview(temp, maxChars = 10_000)
            assertEquals(10_000, clipped.length)
            assertTrue(isTruncated)
        } finally {
            temp.delete()
        }
    }

    @Test
    fun `buildFileName supports localized prefix and millisecond uniqueness`() {
        val a = LongTextDocumentConverter.buildFileName("plain text", 1700000000123L, prefix = "long_text")
        val b = LongTextDocumentConverter.buildFileName("plain text", 1700000000456L, prefix = "long_text")
        assertTrue(a.startsWith("long_text_"))
        assertTrue(a.endsWith(".txt"))
        assertTrue(a != b)
        assertTrue(LongTextDocumentConverter.isAutoConvertedName(a))
        assertTrue(LongTextDocumentConverter.isAutoConvertedName("长文本_20261224_224015.md"))
        assertFalse(LongTextDocumentConverter.isAutoConvertedName("report.md"))
    }
}
