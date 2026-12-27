package com.mobileagent.ui.theme

import com.mobileagent.model.ThemeCustomPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeColorGeneratorTest {

    @Test
    fun acceptsAndNormalizesSixDigitHexColors() {
        assertEquals("#A1B2C3", ThemeColorGenerator.normalizeHex(" #a1b2c3 "))
        assertEquals("#4055B5", ThemeColorGenerator.normalizeHex("4055b5"))
        assertEquals(0xFF4055B5.toInt(), ThemeColorGenerator.parseHex("#4055B5"))
        assertEquals("#4055B5", ThemeColorGenerator.toHex(0xFF4055B5.toInt()))
        listOf("", "#FFF", "#GGGGGG", "##4055B5", "#12345678").forEach {
            assertEquals("Invalid HEX should be rejected: $it", null, ThemeColorGenerator.normalizeHex(it))
        }
    }

    @Test
    fun generatedLightAndDarkPalettesRemainReadableForDifferentSeedHues() {
        listOf("#4055B5", "#E53935", "#008577", "#000000", "#FFFFFF", "#FFB300", "#673AB7", "#00AEEF")
            .forEach { seed ->
                val palette = ThemeCustomPalette(seedHex = seed)
                assertTrue("seed $seed should produce a readable palette", ThemeColorGenerator.isValid(palette))
                listOf(false, true).forEach { dark ->
                    val colors = ThemeColorGenerator.generate(palette, dark)
                    listOf(
                        ThemeColorGenerator.PRIMARY,
                        ThemeColorGenerator.SECONDARY,
                        ThemeColorGenerator.BACKGROUND,
                        ThemeColorGenerator.SURFACE,
                        ThemeColorGenerator.TEXT,
                        ThemeColorGenerator.BORDER,
                        "onSurface",
                        "onSurfaceVariant",
                        "outline",
                        "tertiary",
                        "error"
                    ).forEach { role -> assertNotNull("$seed missing $role", colors[role]) }
                }
            }
    }

    @Test
    fun lightAndDarkOverridesAreIndependentAndPreserved() {
        val palette = ThemeCustomPalette(
            seedHex = "#4055B5",
            lightOverrides = mapOf(ThemeColorGenerator.PRIMARY to "#3248A5"),
            darkOverrides = mapOf(ThemeColorGenerator.PRIMARY to "#AAB7FF")
        )
        val light = ThemeColorGenerator.generate(palette, dark = false)
        val dark = ThemeColorGenerator.generate(palette, dark = true)

        assertEquals("#3248A5", ThemeColorGenerator.toHex(light.getValue(ThemeColorGenerator.PRIMARY)))
        assertEquals("#AAB7FF", ThemeColorGenerator.toHex(dark.getValue(ThemeColorGenerator.PRIMARY)))
        assertNotEquals(light.getValue(ThemeColorGenerator.BACKGROUND), dark.getValue(ThemeColorGenerator.BACKGROUND))
        assertTrue(ThemeColorGenerator.isValid(palette))
    }

    @Test
    fun invalidHexOrLowContrastOverridesCannotBeApplied() {
        val invalidHex = ThemeCustomPalette(
            seedHex = "#4055B5",
            lightOverrides = mapOf(ThemeColorGenerator.PRIMARY to "blue")
        )
        val lowContrastText = ThemeCustomPalette(
            seedHex = "#4055B5",
            lightOverrides = mapOf(
                ThemeColorGenerator.BACKGROUND to "#FFFFFF",
                ThemeColorGenerator.TEXT to "#FDFDFD"
            )
        )
        val lowContrastBorder = ThemeCustomPalette(
            seedHex = "#4055B5",
            lightOverrides = mapOf(ThemeColorGenerator.BORDER to "#FFFFFF")
        )

        assertFalse(ThemeColorGenerator.isValid(invalidHex))
        assertFalse(ThemeColorGenerator.isValid(lowContrastText))
        assertFalse(ThemeColorGenerator.isValid(lowContrastBorder))
    }

    @Test
    fun customBackgroundMustKeepSemanticStatusColorsReadable() {
        val unreadableStatusColors = ThemeCustomPalette(
            seedHex = "#4055B5",
            darkOverrides = mapOf(
                ThemeColorGenerator.BACKGROUND to "#E8E8E8",
                ThemeColorGenerator.SURFACE to "#FFFFFF",
                ThemeColorGenerator.TEXT to "#202020"
            )
        )
        assertFalse(ThemeColorGenerator.isValid(unreadableStatusColors))
    }
}
