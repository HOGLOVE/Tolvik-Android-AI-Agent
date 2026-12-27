package com.mobileagent.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import com.mobileagent.model.AppearanceLimits
import com.mobileagent.model.ThemeSettings
import com.mobileagent.model.ThemePalette

class AppearanceLimitsTest {

    @Test
    fun clampsBubbleOpacity() {
        assertEquals(0.6f, AppearanceLimits.clampBubbleOpacity(0.1f))
        assertEquals(1f, AppearanceLimits.clampBubbleOpacity(2f))
        assertEquals(0.8f, AppearanceLimits.clampBubbleOpacity(0.8f))
    }

    @Test
    fun clampsChatFontScale() {
        assertEquals(0.85f, AppearanceLimits.clampChatFontScale(0.5f))
        assertEquals(1.3f, AppearanceLimits.clampChatFontScale(3f))
        assertEquals(1.1f, AppearanceLimits.clampChatFontScale(1.1f))
    }

    @Test
    fun dynamicColorIsOptInByDefault() {
        assertFalse(ThemeSettings().dynamicColor)
    }

    @Test
    fun themePaletteDefaultsToPaperAndUnknownStoredValuesAreSafe() {
        assertEquals(ThemePalette.PAPER, ThemeSettings().palette)
        assertEquals(ThemePalette.BAY, ThemePalette.fromName("BAY"))
        assertEquals(ThemePalette.PAPER, ThemePalette.fromName("future-palette"))
        assertEquals(ThemePalette.PAPER, ThemePalette.fromName(null))
    }

    @Test
    fun formatsPercent() {
        assertEquals("100%", AppearanceLimits.percent(1f))
        assertEquals("85%", AppearanceLimits.percent(0.85f))
        assertEquals("130%", AppearanceLimits.percent(1.3f))
    }
}
