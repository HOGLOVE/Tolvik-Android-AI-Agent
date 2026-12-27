package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadersTest {

    @Test
    fun `常规多行头解析`() {
        val headers = parseHeaders("Authorization: Bearer abc\nX-Tag: t1")
        assertEquals(mapOf("Authorization" to "Bearer abc", "X-Tag" to "t1"), headers)
    }

    @Test
    fun `value 里的冒号不切`() {
        val headers = parseHeaders("X-Time: 12:30:45")
        assertEquals("12:30:45", headers["X-Time"])
    }

    @Test
    fun `无冒号与空 key 的行丢弃`() {
        val headers = parseHeaders("not-a-header\n: empty-key\nX-Ok: 1")
        assertTrue(headers.keys == setOf("X-Ok"))
    }

    @Test
    fun `两侧空白裁剪`() {
        val headers = parseHeaders("  X-A :   v v  ")
        assertEquals("v v", headers["X-A"])
        assertEquals("X-A", headers.keys.first())
    }

    @Test
    fun `同名 key 后行覆盖前行`() {
        val headers = parseHeaders("X-K: 1\nX-K: 2")
        assertEquals("2", headers["X-K"])
    }

    @Test
    fun `空文本得空表`() {
        assertTrue(parseHeaders("").isEmpty())
        assertTrue(parseHeaders("\n\n").isEmpty())
    }
}
