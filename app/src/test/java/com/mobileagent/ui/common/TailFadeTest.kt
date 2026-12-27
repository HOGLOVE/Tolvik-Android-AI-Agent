package com.mobileagent.ui.common

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TailFadeTest {

    @Test
    fun `越靠后的字越淡且最后一个字是最低透明度`() {
        val n = 10
        val alphas = (0 until n).map { TailFade.alphaAt(it, n) }
        assertTrue("应严格递减: $alphas", alphas.zipWithNext().all { (a, b) -> b < a })
        assertEquals(TailFade.MIN_ALPHA, alphas.last(), 1e-4f)
        assertTrue("第一个字应接近实心", alphas.first() > 0.85f)
    }

    @Test
    fun `非法区间返回实心`() {
        assertEquals(1f, TailFade.alphaAt(0, 0), 0f)
    }

    @Test
    fun `给最后几个字追加渐显样式且不改文字`() {
        val src = AnnotatedString("一二三四五六七八九十")
        val out = TailFade.apply(src, Color.White, count = 4)
        assertEquals(src.text, out.text)
        assertEquals(4, out.spanStyles.size)
        assertEquals(listOf(6, 7, 8, 9), out.spanStyles.map { it.start })
        assertEquals(listOf(7, 8, 9, 10), out.spanStyles.map { it.end })
    }

    @Test
    fun `渐显字数超过文字长度时只覆盖已有的字`() {
        val out = TailFade.apply(AnnotatedString("你好"), Color.White, count = 14)
        assertEquals(2, out.spanStyles.size)
    }

    @Test
    fun `零或空文本原样返回`() {
        val src = AnnotatedString("你好")
        assertEquals(0, TailFade.apply(src, Color.White, 0).spanStyles.size)
        assertEquals("", TailFade.apply(AnnotatedString(""), Color.White, 5).text)
    }
}
