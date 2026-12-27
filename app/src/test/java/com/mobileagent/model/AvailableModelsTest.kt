package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型浮层数据源回归用例：
 * 旧实现并入「当前供应商」时整只重建 ProviderConfig，把 displayName 清空，
 * 自建供应商（`custom:…`）在浮层里就退回预设名「自定义」，用户自己起的名字丢失。
 */
class AvailableModelsTest {

    private val customId = ProviderPreset.CUSTOM_PREFIX + "2056"

    @Test
    fun `当前自建供应商保留自定义显示名`() {
        val settings = AppSettings(
            providerId = customId,
            apiKey = "k",
            baseUrl = "https://ai.example/v1",
            model = "deepseek-4-1-flash",
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = customId,
                    apiKey = "k",
                    baseUrl = "https://ai.example/v1",
                    model = "deepseek-4-1-flash",
                    models = listOf("deepseek-4-1-flash", "gpt-6-1-sol"),
                    displayName = "我的中转"
                )
            )
        )
        val options = availableModels(settings)
        assertEquals(2, options.size)
        assertTrue(options.all { it.providerName == "我的中转" })
        assertTrue(options.none { it.providerName == ProviderPreset.byId("custom").displayName })
    }

    @Test
    fun `当前供应商停用后不出现在可用模型里`() {
        val settings = AppSettings(
            providerId = "qwen",
            apiKey = "k",
            baseUrl = "https://q.example/v1",
            providerConfigs = listOf(
                ProviderConfig(providerId = "qwen", apiKey = "k", models = listOf("qwen-max"), enabled = false)
            )
        )
        assertTrue(availableModels(settings).isEmpty())
    }

    @Test
    fun `非当前供应商按各自显示名分组`() {
        val settings = AppSettings(
            providerId = "openai",
            apiKey = "k-openai",
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = customId,
                    apiKey = "k-axis",
                    models = listOf("gpt-4o"),
                    displayName = "我的中转"
                )
            )
        )
        val names = availableModels(settings).map { it.providerName }.toSet()
        assertEquals(setOf("OpenAI", "我的中转"), names)
    }

    @Test
    fun `条目没存模型时回落到条目或预设的默认模型`() {
        val settings = AppSettings(
            providerId = "qwen",
            apiKey = "k",
            baseUrl = "https://q.example/v1",
            model = "qwen-max",
            providerConfigs = listOf(ProviderConfig(providerId = "qwen", apiKey = "k"))
        )
        val option = availableModels(settings).single()
        assertEquals("qwen-max", option.model)
        assertEquals("qwen", option.providerId)
    }
    @Test
    fun `插件供应商运行不可用时保留配置但不出现在模型选择中`() {
        val settings = AppSettings(
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = "plugin:wb.hub",
                    displayName = "WorkBuddy",
                    model = "default-model",
                    enabled = true,
                    pluginAvailable = false
                ),
                ProviderConfig(providerId = "deepseek", apiKey = "sk-deepseek", model = "deepseek-chat")
            )
        )
        val models = availableModels(settings)
        assertFalse(models.any { it.providerId == "plugin:wb.hub" })
        assertTrue(models.any { it.providerId == "deepseek" })
    }

    @Test
    fun `插件恢复可用后保留原来的模型配置`() {
        val settings = AppSettings(
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = "plugin:wb.hub",
                    displayName = "WorkBuddy",
                    model = "deepseek-v4.1-flash",
                    models = listOf("deepseek-v4.1-flash", "gpt-6-astra"),
                    enabled = true,
                    pluginAvailable = true
                )
            )
        )
        val models = availableModels(settings)
        assertEquals(listOf("deepseek-v4.1-flash", "gpt-6-astra"), models.map { it.model })
    }

}
