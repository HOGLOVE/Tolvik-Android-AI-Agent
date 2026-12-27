package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 模型引用（1.21.49）：子代理跨供应商的根因修复。
 *
 * 重点回归两条：
 * 1. 旧值（纯模型名）必须解析成 null → 行为与历史完全一致；
 * 2. `withModelRef` 必须把六个槽位字段一起换，不能只换 model。
 */
class ModelRefTest {

    private val known = setOf("openai", "kimi", "deepseek")

    private fun baseSettings() = AppSettings(
        providerId = "openai",
        apiKey = "sk-openai",
        baseUrl = "https://api.openai.com/v1",
        apiPath = "",
        extraHeaders = "",
        model = "gpt-4o-mini",
        providerConfigs = listOf(
            ProviderConfig(
                providerId = "openai",
                apiKey = "sk-openai",
                baseUrl = "https://api.openai.com/v1",
                model = "gpt-4o-mini"
            ),
            ProviderConfig(
                providerId = "kimi",
                apiKey = "sk-kimi",
                baseUrl = "https://api.moonshot.cn/v1",
                apiPath = "/v1/chat/completions",
                extraHeaders = "X-Test: 1",
                model = "kimi-k2"
            )
        )
    )

    @Test
    fun `parse keeps provider and model`() {
        assertEquals(ModelRef("kimi", "kimi-k2"), parseModelRef("kimi@kimi-k2", known))
    }

    @Test
    fun `parse treats legacy plain model name as null`() {
        assertNull(parseModelRef("gpt-4o-mini", known))
        assertNull(parseModelRef("", known))
    }

    @Test
    fun `parse rejects unknown provider prefix`() {
        assertNull(parseModelRef("unknown@some-model", known))
    }

    @Test
    fun `parse keeps slash inside model name`() {
        assertEquals(
            ModelRef("openai", "anthropic/claude-3-5-sonnet"),
            parseModelRef("openai@anthropic/claude-3-5-sonnet", known)
        )
    }

    @Test
    fun `parse rejects separator at edges`() {
        assertNull(parseModelRef("@gpt-4o", known))
        assertNull(parseModelRef("openai@", known))
    }

    @Test
    fun `format round-trips and degrades to plain name`() {
        assertEquals("kimi@kimi-k2", formatModelRef("kimi", "kimi-k2"))
        assertEquals("kimi-k2", formatModelRef("", "kimi-k2"))
        assertEquals("", formatModelRef("kimi", ""))
        assertEquals(
            ModelRef("kimi", "kimi-k2"),
            parseModelRef(formatModelRef("kimi", "kimi-k2"), known)
        )
    }

    @Test
    fun `knownProviderIds includes presets configs and current slot`() {
        val ids = knownProviderIds(baseSettings())
        assertEquals(true, "openai" in ids)
        assertEquals(true, "kimi" in ids)
    }

    @Test
    fun `withModelRef switches all six slot fields`() {
        val switched = baseSettings().withModelRef(ModelRef("kimi", "kimi-k2"))
        assertEquals("kimi", switched.providerId)
        assertEquals("sk-kimi", switched.apiKey)
        assertEquals("https://api.moonshot.cn/v1", switched.baseUrl)
        assertEquals("/v1/chat/completions", switched.apiPath)
        assertEquals("X-Test: 1", switched.extraHeaders)
        assertEquals("kimi-k2", switched.model)
    }

    @Test
    fun `withModelRef keeps settings untouched for legacy null ref`() {
        val base = baseSettings()
        val same = base.withModelRef(null)
        assertEquals("openai", same.providerId)
        assertEquals("https://api.openai.com/v1", same.baseUrl)
        assertEquals("gpt-4o-mini", same.model)
    }

    @Test
    fun `withModelRef does not mutate the receiver`() {
        val base = baseSettings()
        base.withModelRef(ModelRef("kimi", "kimi-k2"))
        assertEquals("openai", base.providerId)
        assertEquals("gpt-4o-mini", base.model)
    }

    @Test
    fun `withRoleModel switches the complete provider slot for a cross provider role`() {
        val routed = baseSettings().withRoleModel("kimi@kimi-k2")
        assertEquals("kimi", routed.providerId)
        assertEquals("sk-kimi", routed.apiKey)
        assertEquals("https://api.moonshot.cn/v1", routed.baseUrl)
        assertEquals("/v1/chat/completions", routed.apiPath)
        assertEquals("X-Test: 1", routed.extraHeaders)
        assertEquals("kimi-k2", routed.model)
    }

    @Test
    fun `withRoleModel keeps provider identity when two providers share the same gateway URL`() {
        val sharedUrl = "https://gateway.example/v1"
        val base = baseSettings().copy(
            baseUrl = sharedUrl,
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = "openai",
                    apiKey = "sk-openai",
                    baseUrl = sharedUrl,
                    model = "gpt-4o-mini"
                ),
                ProviderConfig(
                    providerId = "kimi",
                    apiKey = "sk-kimi",
                    baseUrl = sharedUrl,
                    model = "kimi-k2"
                )
            )
        )

        val routed = base.withRoleModel("kimi@kimi-k2")
        assertEquals(sharedUrl, routed.baseUrl)
        assertEquals("kimi", routed.providerId)
        assertEquals("sk-kimi", routed.apiKey)
    }

    @Test
    fun `withRoleModel keeps current live connection fields for same provider`() {
        val live = baseSettings().copy(
            apiKey = "sk-current-unsaved",
            baseUrl = "https://custom-current.example/v1",
            extraHeaders = "X-Live: yes"
        )
        val routed = live.withRoleModel("openai@gpt-4.1-mini")
        assertEquals("openai", routed.providerId)
        assertEquals("sk-current-unsaved", routed.apiKey)
        assertEquals("https://custom-current.example/v1", routed.baseUrl)
        assertEquals("X-Live: yes", routed.extraHeaders)
        assertEquals("gpt-4.1-mini", routed.model)
    }

    @Test
    fun `withRoleModel preserves legacy model names and empty role fallback`() {
        val base = baseSettings()
        assertEquals("openai", base.withRoleModel("gpt-4.1-mini").providerId)
        assertEquals("gpt-4.1-mini", base.withRoleModel("gpt-4.1-mini").model)
        assertEquals(base, base.withRoleModel(""))
    }

    @Test
    fun `withRoleModel never sends an unknown provider reference as a model name`() {
        val base = baseSettings()
        val routed = base.withRoleModel("deleted-provider@some-model")
        assertEquals(base.providerId, routed.providerId)
        assertEquals(base.model, routed.model)
    }

    @Test
    fun `resolveSubAgentRef parses stored value`() {
        val s = baseSettings().copy(subAgentModel = "kimi@kimi-k2")
        assertEquals(ModelRef("kimi", "kimi-k2"), resolveSubAgentRef(s))
        assertNull(resolveSubAgentRef(baseSettings().copy(subAgentModel = "gpt-4o-mini")))
        assertNull(resolveSubAgentRef(baseSettings().copy(subAgentModel = "")))
    }

    @Test
    fun `modelRefProblem reports missing key and missing provider`() {
        val s = baseSettings()
        assertEquals(ModelRefProblem.API_KEY_MISSING, s.modelRefProblem(ModelRef("deepseek", "deepseek-chat")))
        assertEquals(ModelRefProblem.PROVIDER_MISSING, s.modelRefProblem(ModelRef("nope", "x")))
        assertNull(s.modelRefProblem(ModelRef("kimi", "kimi-k2")))
        assertNull(s.modelRefProblem(null))
    }
}
