package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginProviderConfigurationTest {
    private val providerId = pluginProviderId("wb.hub")

    @Test
    fun `enabled and available plugin provider does not require host api key or base url`() {
        val settings = AppSettings(
            providerId = providerId,
            apiKey = "",
            baseUrl = "",
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = providerId,
                    enabled = true,
                    pluginAvailable = true
                )
            )
        )

        assertTrue(settings.isConfigured)
    }

    @Test
    fun `missing plugin provider config is not considered configured`() {
        assertFalse(AppSettings(providerId = providerId).isConfigured)
    }

    @Test
    fun `disabled plugin provider is not considered configured`() {
        val settings = AppSettings(
            providerId = providerId,
            providerConfigs = listOf(
                ProviderConfig(providerId = providerId, enabled = false, pluginAvailable = true)
            )
        )

        assertFalse(settings.isConfigured)
    }

    @Test
    fun `unavailable plugin provider is not considered configured`() {
        val settings = AppSettings(
            providerId = providerId,
            providerConfigs = listOf(
                ProviderConfig(providerId = providerId, enabled = true, pluginAvailable = false)
            )
        )

        assertFalse(settings.isConfigured)
    }

    @Test
    fun `normal api providers still require api key and base url`() {
        assertFalse(AppSettings(providerId = "openai", apiKey = "", baseUrl = "https://example.com/v1").isConfigured)
        assertFalse(AppSettings(providerId = "openai", apiKey = "sk-test", baseUrl = "").isConfigured)
        assertTrue(AppSettings(providerId = "openai", apiKey = "sk-test", baseUrl = "https://example.com/v1").isConfigured)
    }

    @Test
    fun `sync always restores plugin display name even when stale value is polluted`() {
        // 旧版本离页草稿串写把上一家（自建供应商）的名字写进插件条目并落库。
        // 冷启动同步必须无条件用插件上报名覆盖，否则污染值「非空就保留」永不自愈。
        assertEquals(
            "WorkBuddy",
            resolveSyncedPluginDisplayName(existingDisplayName = "百度千帆", manifestDisplayName = "WorkBuddy")
        )
    }

    @Test
    fun `sync keeps plugin manifest display name when stale value is empty`() {
        assertEquals(
            "WorkBuddy",
            resolveSyncedPluginDisplayName(existingDisplayName = "", manifestDisplayName = "WorkBuddy")
        )
    }
}
