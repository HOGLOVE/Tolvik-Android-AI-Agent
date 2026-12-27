package com.mobileagent

import com.mobileagent.model.ProviderConfig
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 新增供应商 key 正确却报 401/403 的推断层回归测试：
 * 请求必须以活动槽位/精确配置为准归属 providerId，不能因 cachedSettings 慢一拍落到旧供应商。
 */
class ServiceLocatorProviderPoolTest {

    private fun custom(id: String, url: String, key: String) = ProviderConfig(
        providerId = id, apiKey = key, baseUrl = url, model = "m"
    )

    @Test fun `active slot exact match wins`() {
        val id = inferPoolProviderId(
            baseUrl = "https://api.example.com/v1/", apiKey = "sk-active",
            activeProviderId = "custom:1", activeBaseUrl = "https://api.example.com/v1", activeApiKey = "sk-active",
            configs = listOf(custom("openai", "https://api.openai.com/v1", "sk-old"))
        )
        assertEquals("custom:1", id)
    }

    @Test fun `config url plus key exact match selects new provider even when active slot is stale`() {
        // 场景：新增供应商已写 config 但活动槽位还没刷新，请求带新 key → 必须归属新供应商。
        val id = inferPoolProviderId(
            baseUrl = "https://relay.example.com/v1", apiKey = "sk-new",
            activeProviderId = "openai", activeBaseUrl = "https://api.openai.com/v1", activeApiKey = "sk-old",
            configs = listOf(
                custom("openai", "https://api.openai.com/v1", "sk-old"),
                custom("custom:1795810846917", "https://relay.example.com/v1", "sk-new")
            )
        )
        assertEquals("custom:1795810846917", id)
    }

    @Test fun `single same-host config used when key is masked form`() {
        val id = inferPoolProviderId(
            baseUrl = "https://relay.example.com/v1", apiKey = "ENC(ciphertext)",
            activeProviderId = "custom:1795810846917", activeBaseUrl = "https://api.openai.com/v1", activeApiKey = "sk-old",
            configs = listOf(custom("custom:1795810846917", "https://relay.example.com/v1", "sk-new"))
        )
        assertEquals("custom:1795810846917", id)
    }

    @Test fun `falls back to active provider when nothing matches`() {
        val id = inferPoolProviderId(
            baseUrl = "https://unknown.example.com/v1", apiKey = "sk-x",
            activeProviderId = "openai", activeBaseUrl = "https://api.openai.com/v1", activeApiKey = "sk-old",
            configs = listOf(custom("openai", "https://api.openai.com/v1", "sk-old"))
        )
        assertEquals("openai", id)
    }

    @Test fun `trailing slash and whitespace normalized`() {
        val id = inferPoolProviderId(
            baseUrl = "  https://relay.example.com/v1///  ", apiKey = "sk-new",
            activeProviderId = "openai", activeBaseUrl = "https://api.openai.com/v1", activeApiKey = "sk-old",
            configs = listOf(custom("custom:x", "https://relay.example.com/v1", "sk-new"))
        )
        assertEquals("custom:x", id)
    }
}
