package com.mobileagent.net

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Base URL 清洗：用户粘贴地址时混入的空白/零宽字符必须被抹掉，
 * 否则 OkHttp 抛 `Invalid URL host`（英文底层文案，无法指导用户）。
 */
class BaseUrlSanitizeTest {

    private val clean = "https://api-inference.modelscope.cn/v1"

    @Test
    fun `keeps a clean url untouched`() {
        assertEquals(clean, sanitizeBaseUrl(clean))
    }

    @Test
    fun `strips half-width space inside host`() {
        assertEquals(clean, sanitizeBaseUrl("https://api-inference.modelscope. cn/v1"))
    }

    @Test
    fun `strips newline and tab inside host`() {
        assertEquals(clean, sanitizeBaseUrl("https://api-inference.modelscope.\ncn/v1"))
        assertEquals(clean, sanitizeBaseUrl("https://api-inference.modelscope.\tcn/v1"))
    }

    @Test
    fun `strips full-width space inside host`() {
        assertEquals(clean, sanitizeBaseUrl("https://api-inference.modelscope.\u3000cn/v1"))
    }

    @Test
    fun `strips zero width characters that silently pollute host`() {
        assertEquals(clean, sanitizeBaseUrl("https://api-inference.modelscope.\u200Bcn/v1"))
        assertEquals(clean, sanitizeBaseUrl("\uFEFFhttps://api-inference.modelscope.cn/v1"))
    }

    @Test
    fun `trims surrounding whitespace like a copied url`() {
        assertEquals(clean, sanitizeBaseUrl("  $clean\n"))
        assertEquals(clean, sanitizeBaseUrl("\n\t$clean  "))
    }

    @Test
    fun `drops trailing slashes to avoid double slash in join`() {
        assertEquals(clean, sanitizeBaseUrl("$clean/"))
        assertEquals(clean, sanitizeBaseUrl("$clean///"))
        assertEquals(clean, sanitizeBaseUrl("$clean// "))
    }

    @Test
    fun `keeps scheme and path separators intact`() {
        assertEquals("http://127.0.0.1:8080/v1", sanitizeBaseUrl("http://127.0.0.1:8080/v1/"))
        assertEquals(clean, sanitizeBaseUrl("https://api-inference.modelscope.cn/v1"))
    }

    @Test
    fun `handles empty input`() {
        assertEquals("", sanitizeBaseUrl(""))
        assertEquals("", sanitizeBaseUrl("   "))
    }
}
