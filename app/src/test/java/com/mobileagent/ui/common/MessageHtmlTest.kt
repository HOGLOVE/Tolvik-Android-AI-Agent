package com.mobileagent.ui.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageHtmlTest {

    @Test
    fun escapesPlainText() {
        val html = messageHtml("<script>alert(1)</script>\n下一行")

        assertTrue(html.contains("&lt;script&gt;"))
        assertFalse(html.contains("<script>alert"))
        assertTrue(html.contains("<pre>"))
    }

    @Test
    fun passesThroughRealHtml() {
        val html = messageHtml("<div>你好</div>")

        assertTrue(html.contains("<div>你好</div>"))
        assertFalse(html.contains("<pre>"))
    }

    @Test
    fun wrapsHtmlWithViewport() {
        val html = messageHtml("纯文本")

        assertTrue(html.contains("name=\"viewport\""))
    }
}
