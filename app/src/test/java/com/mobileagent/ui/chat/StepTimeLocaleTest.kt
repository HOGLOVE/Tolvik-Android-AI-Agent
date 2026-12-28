package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class StepTimeLocaleTest {

    @Test
    fun `human formats seconds with ASCII decimal point regardless of default locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            assertEquals("1.5s", StepTime.human(1_500L))
            assertEquals("59.9s", StepTime.human(59_900L))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `human clamps negative duration to zero`() {
        assertEquals("0ms", StepTime.human(-250L))
        assertEquals("0ms", StepTime.human(0L))
        assertEquals("1m5s", StepTime.human(65_000L))
    }
}
