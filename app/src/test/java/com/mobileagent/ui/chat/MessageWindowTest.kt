package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageWindowTest {

    @Test
    fun keepsPageSizeWhenTargetIsRecent() {
        assertEquals(200, MessageWindow.requiredLimit(positionFromEnd = 0, page = 200))
        assertEquals(200, MessageWindow.requiredLimit(positionFromEnd = 5, page = 200))
        assertEquals(200, MessageWindow.requiredLimit(positionFromEnd = 170, page = 200))
    }

    @Test
    fun growsWindowForOldTarget() {
        assertEquals(220, MessageWindow.requiredLimit(positionFromEnd = 200, page = 200))
        assertEquals(520, MessageWindow.requiredLimit(positionFromEnd = 500, page = 200))
    }

    @Test
    fun toleratesNegativePosition() {
        assertEquals(200, MessageWindow.requiredLimit(positionFromEnd = -3, page = 200))
    }

    @Test
    fun detectsPrepend() {
        assertTrue(MessageWindow.isPrepend(prevLastId = 50, prevSize = 10, newLastId = 50, newSize = 30))
    }

    @Test
    fun appendIsNotPrepend() {
        assertFalse(MessageWindow.isPrepend(prevLastId = 50, prevSize = 10, newLastId = 51, newSize = 11))
    }

    @Test
    fun emptyOrShrinkingIsNotPrepend() {
        assertFalse(MessageWindow.isPrepend(prevLastId = null, prevSize = 0, newLastId = 3, newSize = 5))
        assertFalse(MessageWindow.isPrepend(prevLastId = 50, prevSize = 30, newLastId = 50, newSize = 10))
    }
}
