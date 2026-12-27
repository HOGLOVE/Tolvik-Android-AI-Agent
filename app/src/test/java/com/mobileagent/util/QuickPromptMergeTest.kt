package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Test

class QuickPromptMergeTest {

    @Test
    fun `empty input takes prompt verbatim`() {
        assertEquals("帮我看下这段代码", mergePromptIntoInput("", "帮我看下这段代码"))
    }

    @Test
    fun `appends with space when input has content`() {
        assertEquals("你好 帮我看下这段代码", mergePromptIntoInput("你好", "帮我看下这段代码"))
    }

    @Test
    fun `no extra space when input already ends with space`() {
        assertEquals("你好 帮我看下这段代码", mergePromptIntoInput("你好 ", "帮我看下这段代码"))
    }

    @Test
    fun `no extra space when input ends with newline`() {
        assertEquals("你好\n帮我看下这段代码", mergePromptIntoInput("你好\n", "帮我看下这段代码"))
    }

    @Test
    fun `blank body leaves input untouched`() {
        assertEquals("你好", mergePromptIntoInput("你好", ""))
        assertEquals("你好", mergePromptIntoInput("你好", "   "))
    }

    @Test
    fun `blank input and blank body stays blank`() {
        assertEquals("", mergePromptIntoInput("", ""))
    }

    @Test
    fun `prompt with newlines is preserved`() {
        assertEquals("第一行\n第二行", mergePromptIntoInput("", "第一行\n第二行"))
    }
}
