package com.mobileagent.ui.common

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle

/**
 * 文字末尾渐显：最后 [count] 个字符的不透明度从近乎实心逐字降到 [MIN_ALPHA]，
 * 最新出现的字最淡，随后被后来的字「推」实。纯函数，可 JVM 单测。
 */
internal object TailFade {
    const val MIN_ALPHA = 0.2f

    /** 末尾区间内第 [index] 个字符（0 起，越靠后越淡）的不透明度。 */
    fun alphaAt(index: Int, count: Int): Float {
        if (count <= 0) return 1f
        return 1f - (1f - MIN_ALPHA) * (index + 1f) / count
    }

    fun apply(text: AnnotatedString, base: Color, count: Int): AnnotatedString {
        if (count <= 0 || text.isEmpty()) return text
        val n = minOf(count, text.length)
        val start = text.length - n
        val extra = (0 until n).map { i ->
            AnnotatedString.Range(
                SpanStyle(color = base.copy(alpha = alphaAt(i, n))),
                start + i,
                start + i + 1
            )
        }
        return AnnotatedString(text.text, text.spanStyles + extra, text.paragraphStyles)
    }
}
