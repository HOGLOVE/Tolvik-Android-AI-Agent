package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 通用模型保存逻辑：普通与插件供应商都必须只写明确指定的条目。 */
class ProviderModelsSaveTest {

    @Test
    fun `保存插件模型不修改其它供应商且保留插件状态`() {
        val other = ProviderConfig(providerId = "openai", models = listOf("gpt-4o"), model = "gpt-4o")
        val plugin = ProviderConfig(
            providerId = "plugin:example.models",
            models = listOf("old-model"),
            model = "old-model",
            enabled = false,
            pluginAvailable = true,
            displayName = "Example"
        )

        val updated = saveProviderModelsInto(
            listOf(other, plugin),
            providerId = plugin.providerId,
            models = listOf("model-a", "model-b")
        )

        assertEquals(listOf("gpt-4o"), updated.first { it.providerId == other.providerId }.models)
        val saved = updated.first { it.providerId == plugin.providerId }
        assertEquals(listOf("model-a", "model-b"), saved.models)
        assertEquals("old-model", saved.model)
        assertFalse(saved.enabled)
        assertTrue(saved.pluginAvailable)
        assertEquals("Example", saved.displayName)
    }

    @Test
    fun `后台切换到另一供应商后仍写入拉取发起者`() {
        val plugin = ProviderConfig(providerId = "plugin:example.models", model = "old-model")
        val current = ProviderConfig(providerId = "openai", models = listOf("gpt-4o"), model = "gpt-4o")

        val updated = saveProviderModelsInto(
            listOf(plugin, current),
            providerId = plugin.providerId,
            models = listOf("model-a")
        )

        assertEquals(listOf("model-a"), updated.first { it.providerId == plugin.providerId }.models)
        assertEquals(listOf("gpt-4o"), updated.first { it.providerId == current.providerId }.models)
        assertEquals("gpt-4o", updated.first { it.providerId == current.providerId }.model)
    }

    @Test
    fun `缺失插件条目时按明确id新增并可设置替代模型`() {
        val providerId = "plugin:example.models"

        val updated = saveProviderModelsInto(
            emptyList(),
            providerId = providerId,
            models = listOf("model-a"),
            modelOverride = "model-a"
        )

        assertEquals(1, updated.size)
        assertEquals(providerId, updated.single().providerId)
        assertEquals(listOf("model-a"), updated.single().models)
        assertEquals("model-a", updated.single().model)
    }

    @Test
    fun `传入匹配的当前设置时并入全局槽位并替换模型清单`() {
        val providerId = "openai"
        val stored = ProviderConfig(
            providerId = providerId,
            apiKey = "sk-old",
            baseUrl = "https://old.example/v1",
            model = "gpt-4o-mini",
            models = listOf("gpt-4o-mini")
        )
        val current = AppSettings(
            providerId = providerId,
            apiKey = "sk-new",
            baseUrl = "https://new.example/v1",
            apiPath = "/custom/chat",
            extraHeaders = "X-Trace: 1",
            model = "gpt-4o-mini"
        )

        val updated = saveProviderModelsInto(
            listOf(stored),
            providerId = providerId,
            models = listOf("gpt-4o", "gpt-4o-mini"),
            modelOverride = "gpt-4o",
            current = current
        )

        val saved = updated.single()
        assertEquals("sk-new", saved.apiKey)
        assertEquals("https://new.example/v1", saved.baseUrl)
        assertEquals("/custom/chat", saved.apiPath)
        assertEquals("X-Trace: 1", saved.extraHeaders)
        assertEquals(listOf("gpt-4o", "gpt-4o-mini"), saved.models)
        assertEquals("gpt-4o", saved.model)
    }

    @Test
    fun `providerId 不匹配时当前设置不影响其它供应商条目`() {
        val other = ProviderConfig(
            providerId = "openai",
            apiKey = "sk-openai",
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o",
            models = listOf("gpt-4o")
        )
        val plugin = ProviderConfig(providerId = "plugin:example.models", model = "model-a")
        // 当前生效的是 openai，但这次写的是插件条目：槽位里的值绝不能串进去
        val current = AppSettings(
            providerId = "openai",
            apiKey = "sk-secret",
            baseUrl = "https://leak.example/v1",
            apiPath = "/leak",
            extraHeaders = "X-Leak: 1",
            model = "gpt-4o"
        )

        val updated = saveProviderModelsInto(
            listOf(other, plugin),
            providerId = plugin.providerId,
            models = listOf("model-a", "model-b"),
            current = current
        )

        val savedPlugin = updated.first { it.providerId == plugin.providerId }
        assertEquals("", savedPlugin.apiKey)
        assertEquals("", savedPlugin.baseUrl)
        assertEquals("", savedPlugin.apiPath)
        assertEquals("", savedPlugin.extraHeaders)
        assertEquals("model-a", savedPlugin.model)
        assertEquals(listOf("model-a", "model-b"), savedPlugin.models)

        val untouched = updated.first { it.providerId == other.providerId }
        assertEquals("sk-openai", untouched.apiKey)
        assertEquals("https://api.openai.com/v1", untouched.baseUrl)
        assertEquals(listOf("gpt-4o"), untouched.models)
    }

    @Test
    fun `已存在条目时保留 displayName enabled replayReasoning`() {
        val providerId = "openai"
        val stored = ProviderConfig(
            providerId = providerId,
            displayName = "我的中转",
            enabled = false,
            replayReasoning = true,
            models = listOf("old")
        )
        val current = AppSettings(providerId = providerId, apiKey = "sk-new", model = "old")

        val updated = saveProviderModelsInto(
            listOf(stored),
            providerId = providerId,
            models = listOf("new-a"),
            current = current
        )

        val saved = updated.single()
        assertEquals("我的中转", saved.displayName)
        assertFalse(saved.enabled)
        assertTrue(saved.replayReasoning)
        assertEquals(listOf("new-a"), saved.models)
        assertEquals("sk-new", saved.apiKey)
    }
}
