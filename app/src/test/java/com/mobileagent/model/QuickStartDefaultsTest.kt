package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickStartDefaultsTest {
    @Test
    fun `virgin settings get deepseek flash preset`() {
        val result = applyQuickStartDefaults(AppSettings())
        assertEquals("deepseek", result.providerId)
        assertEquals("https://api.deepseek.com/v1", result.baseUrl)
        assertEquals("deepseek-flash", result.model)
        assertTrue(result.providerConfigs.any { it.providerId == "deepseek" })
        // DeepSeek 需要 API Key：首启先引导配置，不再假装已配置。
        assertFalse(result.isConfigured)
    }

    @Test
    fun `existing api key is never overwritten`() {
        val original = AppSettings(apiKey = "sk-test", providerId = "openai")
        val result = applyQuickStartDefaults(original)
        assertEquals(original, result)
        assertEquals("sk-test", result.apiKey)
        assertEquals("openai", result.providerId)
    }

    @Test
    fun `existing provider config is never overwritten`() {
        val original = AppSettings(
            providerId = "custom",
            providerConfigs = listOf(
                ProviderConfig(providerId = "custom", baseUrl = "https://example.com/v1", apiKey = "k")
            )
        )
        val result = applyQuickStartDefaults(original)
        assertEquals(original, result)
    }

    @Test
    fun `provider config with only base url still counts as configured`() {
        val original = AppSettings(
            providerId = "custom",
            providerConfigs = listOf(ProviderConfig(providerId = "custom", baseUrl = "https://x/v1"))
        )
        assertEquals(original, applyQuickStartDefaults(original))
    }

    @Test
    fun `fallback selects first usable preset when preferred is absent`() {
        val presets = ProviderPreset.ALL.filterNot { it.id == Defaults.PREFERRED_PROVIDER_ID }
        val selection = DefaultModelPolicy.newUserSelection(presets)
        assertEquals("openai", selection?.providerId)
        assertEquals("gpt-4o-mini", selection?.model)
    }

    @Test
    fun `deepseek preset requires api key`() {
        assertTrue(ProviderPreset.byId("deepseek").requiresApiKey)
    }

    @Test
    fun `已显式选择供应商的旧用户不被默认值覆盖`() {
        // provider_id 已落库、但暂时没有可用 Key：仍然属于“显式配置过”，
        // 升级/重启不得把供应商和模型改回 deepseek-flash。
        val original = AppSettings(providerId = "kimi", model = "kimi-k2")
        assertEquals(original, applyQuickStartDefaults(original, isNewUser = false))
    }

    @Test
    fun `idempotent`() {
        val once = applyQuickStartDefaults(AppSettings())
        assertEquals(once, applyQuickStartDefaults(once))
    }
}
