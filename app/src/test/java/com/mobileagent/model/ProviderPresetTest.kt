package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderPresetTest {

    @Test
    fun `every preset has unique id`() {
        val ids = ProviderPreset.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `non-custom presets have base url and default model`() {
        ProviderPreset.ALL.filter { it.id != "custom" }.forEach { preset ->
            assertTrue("${preset.id} 缺少 baseUrl", preset.baseUrl.isNotBlank())
            assertTrue("${preset.id} 缺少默认模型", preset.defaultModel.isNotBlank())
        }
    }

    @Test
    fun `byId returns matching preset`() {
        assertEquals("deepseek", ProviderPreset.byId("deepseek").id)
        assertEquals("kimi", ProviderPreset.byId("kimi").id)
    }

    @Test
    fun `byId falls back to custom for unknown or null`() {
        assertEquals("custom", ProviderPreset.byId("nonexistent").id)
        assertEquals("custom", ProviderPreset.byId(null).id)
    }

    @Test
    fun `matchByBaseUrl finds provider ignoring case and spaces`() {
        assertEquals("openai", ProviderPreset.matchByBaseUrl(" https://api.openai.com/v1 ").id)
        assertEquals("deepseek", ProviderPreset.matchByBaseUrl("https://api.deepseek.com/v1").id)
    }

    @Test
    fun `matchByBaseUrl falls back to custom`() {
        assertEquals("custom", ProviderPreset.matchByBaseUrl("http://192.168.1.5:8080/v1").id)
    }

    @Test
    fun identifiesCustomConfigIds() {
        assertTrue(ProviderPreset.isCustomConfigId("custom"))
        assertTrue(ProviderPreset.isCustomConfigId("custom:1712345678"))
        assertFalse(ProviderPreset.isCustomConfigId("openai"))
        assertFalse(ProviderPreset.isCustomConfigId(""))
    }

    @Test
    fun templatesCoverGoogleAndClaude() {
        assertEquals(
            listOf("openai", "google", "anthropic", "custom"),
            ProviderPreset.TEMPLATES.map { it.id }
        )
        assertTrue(ProviderPreset.byId("google").templateOnly)
        assertFalse(ProviderPreset.byId("anthropic").templateOnly)
        assertEquals("claude-sonnet-5-5", ProviderPreset.byId("anthropic").defaultModel)
        assertFalse(ProviderPreset.byId("deepseek").templateOnly)
    }

    @Test
    fun displayNamePrefersCustomName() {
        val named = AppSettings(
            providerId = "custom:1",
            providerConfigs = listOf(ProviderConfig(providerId = "custom:1", displayName = "JuFlow"))
        )
        assertEquals("JuFlow", providerDisplayName(named))

        val unnamed = AppSettings(
            providerId = "custom:1",
            providerConfigs = listOf(ProviderConfig(providerId = "custom:1"))
        )
        assertEquals("自定义", providerDisplayName(unnamed))

        assertEquals("DeepSeek", providerDisplayName(AppSettings(providerId = "deepseek")))
    }
}
