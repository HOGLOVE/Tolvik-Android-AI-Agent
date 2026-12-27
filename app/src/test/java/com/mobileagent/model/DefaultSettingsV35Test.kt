package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.35 任务书 3.1 / 3.2 / 四.1–12：
 * 默认输出风格与默认模型的初始化、偏好保护、回退与别名映射。
 */
class DefaultSettingsV35Test {

    // ---- 输出风格 ----

    @Test
    fun `新用户默认输出风格是 NORMAL`() {
        assertEquals(Verbosity.NORMAL, Defaults.VERBOSITY)
        assertEquals(Verbosity.NORMAL, AppSettings().verbosity)
    }

    @Test
    fun `缺失或异常风格配置安全回落到 NORMAL`() {
        assertEquals(Verbosity.NORMAL, Verbosity.fromName(null))
        assertEquals(Verbosity.NORMAL, Verbosity.fromName(""))
        assertEquals(Verbosity.NORMAL, Verbosity.fromName("  "))
        assertEquals(Verbosity.NORMAL, Verbosity.fromName("LEGACY_UNKNOWN"))
        assertEquals(Verbosity.NORMAL, Verbosity.fromName("concise_lowercase"))
    }

    @Test
    fun `用户明确选择的风格持久化值被保留`() {
        assertEquals(Verbosity.CONCISE, Verbosity.fromName("CONCISE"))
        assertEquals(Verbosity.DETAILED, Verbosity.fromName(" DETAILED "))
        assertEquals(Verbosity.CONCISE, AppSettings().copy(verbosity = Verbosity.CONCISE).verbosity)
    }

    @Test
    fun `升级已有用户不会覆盖保存的风格`() {
        val existing = AppSettings(
            apiKey = "sk-test",
            providerId = "openai",
            model = "gpt-4o",
            verbosity = Verbosity.CONCISE
        )
        val result = applyQuickStartDefaults(existing)
        assertEquals(existing, result)
        assertEquals(Verbosity.CONCISE, result.verbosity)
    }

    @Test
    fun `清除配置后重新初始化回到 NORMAL`() {
        val cleared = AppSettings()
        assertEquals(Verbosity.NORMAL, applyQuickStartDefaults(cleared).verbosity)
    }

    @Test
    fun `团队 Agent 不会覆盖用户的输出风格`() {
        val base = AppSettings(verbosity = Verbosity.DETAILED)
        val persona = PersonaEntity(
            id = 1,
            name = "p",
            systemPrompt = "",
            createdAt = 0,
            updatedAt = 0
        )
        assertEquals(Verbosity.DETAILED, effectiveSettings(base, persona).verbosity)
    }

    @Test
    fun `风格档位与实际注入指令一一对应`() {
        val normal = com.mobileagent.agent.Brevity.buildBrevityInstruction(Verbosity.NORMAL)
        val concise = com.mobileagent.agent.Brevity.buildBrevityInstruction(Verbosity.CONCISE)
        val detailed = com.mobileagent.agent.Brevity.buildBrevityInstruction(Verbosity.DETAILED)
        // 默认设置走的就是 NORMAL 指令：UI 值、持久化值与请求值同源。
        assertEquals(normal, com.mobileagent.agent.Brevity.buildBrevityInstruction(AppSettings().verbosity))
        assertTrue(normal.contains("结论先行"))
        assertTrue(concise.contains("300 字"))
        assertFalse(normal.contains("300 字"))
        assertTrue(detailed.contains("可以展开细节"))
    }

    // ---- 默认模型 ----

    @Test
    fun `新用户默认模型是 deepseek-flash`() {
        val result = applyQuickStartDefaults(AppSettings())
        assertEquals(Defaults.PREFERRED_PROVIDER_ID, result.providerId)
        assertEquals(Defaults.PREFERRED_MODEL_ID, result.model)
        assertEquals(ProviderPreset.byId("deepseek").baseUrl, result.baseUrl)
        assertTrue(result.providerConfigs.any { it.providerId == "deepseek" && it.model == "deepseek-flash" })
    }

    @Test
    fun `已有用户自定义模型升级后保留`() {
        val existing = AppSettings(
            apiKey = "sk-test",
            providerId = "openai",
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4.1-mini",
            providerConfigs = listOf(ProviderConfig(providerId = "openai", apiKey = "sk-test", model = "gpt-4.1-mini"))
        )
        val result = applyQuickStartDefaults(existing)
        assertEquals(existing, result)
        assertEquals("gpt-4.1-mini", result.model)
    }

    @Test
    fun `自定义 Provider 与兼容端点不受默认模型影响`() {
        val custom = ProviderPreset.CUSTOM_PREFIX + "42"
        val existing = AppSettings(
            providerId = custom,
            baseUrl = "https://gateway.example/v1",
            apiKey = "k",
            model = "my-model",
            providerConfigs = listOf(ProviderConfig(providerId = custom, apiKey = "k", model = "my-model"))
        )
        assertEquals(existing, applyQuickStartDefaults(existing))
    }

    @Test
    fun `首选预设不可用时选择第一个可用预设`() {
        val presets = ProviderPreset.ALL.filterNot { it.id == Defaults.PREFERRED_PROVIDER_ID }
        val selection = DefaultModelPolicy.newUserSelection(presets)
        assertEquals("openai", selection?.providerId)
        assertEquals("gpt-4o-mini", selection?.model)
    }

    @Test
    fun `模型目录缺少目标模型时退回目录第一项`() {
        val model = DefaultModelPolicy.resolveModel(
            providerId = Defaults.PREFERRED_PROVIDER_ID,
            savedModel = "",
            models = listOf("deepseek-chat", "deepseek-reasoner")
        )
        assertEquals("deepseek-chat", model)
        assertNotEquals(Defaults.PREFERRED_MODEL_ID, model)
    }

    @Test
    fun `目录包含目标模型时使用 deepseek-flash`() {
        val model = DefaultModelPolicy.resolveModel(
            providerId = Defaults.PREFERRED_PROVIDER_ID,
            savedModel = "",
            models = listOf("deepseek-chat", "deepseek-flash")
        )
        assertEquals("deepseek-flash", model)
    }

    @Test
    fun `用户已保存模型时优先级最高`() {
        val model = DefaultModelPolicy.resolveModel(
            providerId = "deepseek",
            savedModel = "deepseek-reasoner",
            models = listOf("deepseek-flash")
        )
        assertEquals("deepseek-reasoner", model)
    }

    @Test
    fun `供应商切换与别名映射落到 deepseek-flash`() {
        assertEquals("deepseek-flash", ProviderPreset.byId("deepseek").defaultModel)
        assertEquals("deepseek-flash", resolveProviderSlot(emptyList(), "deepseek").model)
        // 历史槽位里只有 Keys、没有模型时也按预设补齐。
        val legacy = resolveProviderSlot(
            listOf(ProviderConfig(providerId = "deepseek", apiKey = "sk-test")),
            "deepseek"
        )
        assertEquals("deepseek-flash", legacy.model)
    }

    @Test
    fun `模型目录不含预设默认模型时切换供应商不会产生无效 ID`() {
        val configs = listOf(
            ProviderConfig(
                providerId = "deepseek",
                apiKey = "sk-test",
                models = listOf("deepseek-chat")
            )
        )
        assertEquals("deepseek-chat", resolveProviderSlot(configs, "deepseek").model)
    }

    @Test
    fun `DeepSeek 未配置时回退到已配置的供应商`() {
        val settings = AppSettings(
            providerId = "deepseek",
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-flash",
            providerConfigs = listOf(
                ProviderConfig(providerId = "deepseek", baseUrl = "https://api.deepseek.com/v1"),
                ProviderConfig(
                    providerId = "qwen",
                    apiKey = "sk-qwen",
                    baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    models = listOf("qwen-max")
                )
            )
        )
        val result = DefaultModelPolicy.fallbackToConfigured(settings)
        assertEquals("qwen", result.providerId)
        assertEquals("sk-qwen", result.apiKey)
        assertEquals("qwen-max", result.model)
    }

    @Test
    fun `当前供应商已配置时不触发回退`() {
        val settings = AppSettings(
            providerId = "deepseek",
            apiKey = "sk-deepseek",
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-flash"
        )
        assertEquals(settings, DefaultModelPolicy.fallbackToConfigured(settings))
    }

    @Test
    fun `没有其他可用供应商时保持首选配置`() {
        val settings = AppSettings(
            providerId = "deepseek",
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-flash",
            providerConfigs = listOf(
                ProviderConfig(providerId = "deepseek", baseUrl = "https://api.deepseek.com/v1"),
                ProviderConfig(providerId = "openai", baseUrl = "")
            )
        )
        assertEquals(settings, DefaultModelPolicy.fallbackToConfigured(settings))
    }

    @Test
    fun `自定义服务配置可作为回退`() {
        val settings = AppSettings(
            providerId = "deepseek",
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-flash",
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = "custom-local",
                    baseUrl = "http://127.0.0.1:11434/v1",
                    model = "llama3.2",
                    apiKey = "local-key"
                )
            )
        )
        val result = DefaultModelPolicy.fallbackToConfigured(settings)
        assertEquals("custom-local", result.providerId)
        assertEquals("llama3.2", result.model)
        assertTrue(result.isConfigured)
    }

    @Test
    fun `切换模型后重新读取仍保留用户选择`() {
        val switched = AppSettings(
            providerId = "deepseek",
            apiKey = "sk-test",
            model = "deepseek-reasoner"
        )
        // 重启 = 用同一份持久化值重新解析；非空模型原样保留。
        assertEquals(
            "deepseek-reasoner",
            DefaultModelPolicy.resolveModel(
                providerId = switched.providerId,
                savedModel = switched.model,
                models = listOf("deepseek-flash", "deepseek-reasoner")
            )
        )
    }
}
