package com.mobileagent.ui.chat.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleStyleTest {

    @Test
    fun userBubbleWrapsContentAndNeverOutlines() {
        val normal = BubbleStyle.spec(BubbleSide.USER, highlighted = false)
        assertNull(normal.widthFraction)
        assertEquals(BubbleFill.PRIMARY_CONTAINER, normal.fill)
        assertEquals(0f, normal.outlineWidthDp, 0f)

        val highlighted = BubbleStyle.spec(BubbleSide.USER, highlighted = true)
        assertEquals(0f, highlighted.outlineWidthDp, 0f)
    }

    @Test
    fun userBubbleHasBoundedMaximumContentWidth() {
        assertTrue("用户气泡最大宽度应适合手机阅读", BubbleStyle.USER_MAX_WIDTH_DP in 280..480)
    }

    @Test
    fun assistantBubbleGoesContainerless() {
        val normal = BubbleStyle.spec(BubbleSide.ASSISTANT, highlighted = false)
        assertEquals(BubbleStyle.ASSISTANT_WIDTH_FRACTION, normal.widthFraction)
        assertEquals(1.0f, BubbleStyle.ASSISTANT_WIDTH_FRACTION, 0f)
        // 方向 B：助手消息无容器直接坐在背景上
        assertEquals(BubbleFill.NONE, normal.fill)
        assertEquals(0f, normal.outlineWidthDp, 0f)
        assertFalse(normal.highlightTint)
    }

    @Test
    fun assistantContentWidthIsBoundedForExpandedWindows() {
        assertTrue(
            "助手正文在大屏应保留可读行宽",
            BubbleStyle.ASSISTANT_MAX_WIDTH_DP in 640..960
        )
    }

    @Test
    fun assistantBubbleTintsOnlyWhenHighlighted() {
        val highlighted = BubbleStyle.spec(BubbleSide.ASSISTANT, highlighted = true)
        assertEquals(BubbleStyle.ASSISTANT_WIDTH_FRACTION, highlighted.widthFraction)
        // 搜索定位高亮改为底色染色（描边随容器一起退役）
        assertTrue(highlighted.highlightTint)
        assertEquals(0f, highlighted.outlineWidthDp, 0f)
    }

    @Test
    fun userBubbleNeverTints() {
        // 高亮染色只作用于助手内容区
        val highlighted = BubbleStyle.spec(BubbleSide.USER, highlighted = true)
        assertFalse(highlighted.highlightTint)
    }

    @Test
    fun widthFractionStaysInsideBounds() {
        for (side in BubbleSide.entries) {
            for (highlighted in listOf(true, false)) {
                val fraction = BubbleStyle.spec(side, highlighted).widthFraction
                if (fraction != null) {
                    assertTrue("fraction=$fraction 越界", fraction > 0.5f && fraction <= 1f)
                }
            }
        }
    }

    @Test
    fun narrationMaxLinesIsBounded() {
        // 行数上限必须存在且合理：0/负数会让正文消失，太大会让回答无限增高
        assertTrue(BubbleStyle.NARRATION_MAX_LINES >= 2)
        assertTrue(BubbleStyle.NARRATION_MAX_LINES <= 12)
    }
}
