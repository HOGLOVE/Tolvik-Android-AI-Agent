package com.mobileagent.net

import com.mobileagent.model.AppSettings
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 1.23.34 合并修复：元数据统一（合并计划书 4.1）。
 * - Provider 显式 canonical_id（网关别名）→ 目录按规范 id 兜底，请求仍发原始 id；
 * - 并行工具等高风险能力对未知模型保守默认 false，显式声明（USER/PROVIDER/CATALOG）照常生效；
 * - 逐字段来源摘要可观测且不泄露凭据。
 * 全部走真实 [resolveModelCapabilities] + [ModelCapabilitiesCache]，不 mock 优先级逻辑。
 */
class ModelMetadataMergeV34Test {

    private val json = Json { ignoreUnknownKeys = true }

    @Before fun setUp() = ModelCapabilitiesCache.clear()
    @After fun tearDown() = ModelCapabilitiesCache.clear()

    private fun parseOne(raw: String): ModelInfo =
        json.decodeFromString(ModelListResponse.serializer(), """{"data":[$raw]}""").data.single()

    private fun putFor(settings: AppSettings, vararg raw: String) {
        val scope = ModelCapabilitiesCache.scope(settings.apiPath, settings.apiKey, settings.extraHeaders, settings.providerId)
        ModelCapabilitiesCache.put(settings.baseUrl, raw.map { parseOne(it) }, scope = scope)
    }

    private fun settings(model: String, overrides: String = "") = AppSettings(
        baseUrl = "https://merge.example/v1",
        apiKey = "sk-merge-secret",
        providerId = "openai",
        model = model,
        modelCapabilityOverrides = overrides
    )

    /** 网关别名自身无窗口/输出限制，但声明 canonical_id=gpt-4o → 目录按规范 id 兜底。 */
    @Test
    fun `gateway alias with canonical id falls back to catalog capabilities`() {
        val s = settings("gateway-alias")
        putFor(s, """{"id":"gateway-alias","canonical_id":"gpt-4o"}""")
        val resolved = resolveModelCapabilities(s)
        assertEquals("gateway-alias", resolved.modelId)
        assertEquals("gpt-4o", resolved.canonicalId)
        assertEquals(128_000, resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.CATALOG, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
        assertEquals(16_384, resolved.capabilities.maxOutputTokens)
        assertEquals(CapabilitySource.CATALOG, resolved.sourceOf(ResolvedModelCapabilities.FIELD_MAX_OUTPUT))
        assertTrue(supportsImageInput(resolved))
    }

    /** canonical_id 只扩展目录兜底：别名自身声明的字段仍是 PROVIDER，优先于目录。 */
    @Test
    fun `gateway alias own provider fields still beat catalog`() {
        val s = settings("gateway-alias")
        putFor(s, """{"id":"gateway-alias","canonical_id":"gpt-4o","context_window":90000}""")
        val resolved = resolveModelCapabilities(s)
        assertEquals(90_000, resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.PROVIDER, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
        // 别名没给 max_output → 经 canonical_id 命中的目录条目兜底。
        assertEquals(16_384, resolved.capabilities.maxOutputTokens)
        assertEquals(CapabilitySource.CATALOG, resolved.sourceOf(ResolvedModelCapabilities.FIELD_MAX_OUTPUT))
    }

    /** canonical_id 不在目录里：归一化后作为规范 id 记录，能力仍走通用默认，绝不猜测。 */
    @Test
    fun `unknown canonical id is normalized without capability guessing`() {
        val s = settings("alias-x")
        putFor(s, """{"id":"alias-x","canonical_id":"Vendor/Some-Model"}""")
        val resolved = resolveModelCapabilities(s)
        assertEquals("some-model", resolved.canonicalId)
        assertNull(resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.DEFAULT, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
    }

    /** 合并计划书 4.1：未知模型的并行工具保守默认 false；显式声明逐来源生效。 */
    @Test
    fun `parallel tools default conservatively but explicit declarations win`() {
        // 未知自定义模型：不得乐观默认开启。
        val unknown = resolveModelCapabilities(settings("my-private-model-v9"))
        assertEquals(false, unknown.capabilities.supportsParallelTools)
        assertEquals(CapabilitySource.DEFAULT, unknown.sourceOf(ResolvedModelCapabilities.FIELD_SUPPORTS_PARALLEL_TOOLS))

        // 目录显式 true（gpt-4o）不受保守默认影响。
        val catalog = resolveModelCapabilities(settings("gpt-4o"))
        assertEquals(true, catalog.capabilities.supportsParallelTools)
        assertEquals(CapabilitySource.CATALOG, catalog.sourceOf(ResolvedModelCapabilities.FIELD_SUPPORTS_PARALLEL_TOOLS))

        // Provider 显式 false 压过目录 true。
        val s = settings("gpt-4o")
        putFor(s, """{"id":"gpt-4o","supports_parallel_tools":false}""")
        val provider = resolveModelCapabilities(s)
        assertEquals(false, provider.capabilities.supportsParallelTools)
        assertEquals(CapabilitySource.PROVIDER, provider.sourceOf(ResolvedModelCapabilities.FIELD_SUPPORTS_PARALLEL_TOOLS))

        // 用户覆盖表显式 true 是最高优先级（配置入口 = modelCapabilityOverrides）。
        val user = resolveModelCapabilities(
            settings("my-private-model-v9", overrides = """{"my-private-model-v9":{"supports_parallel_tools":true}}""")
        )
        assertEquals(true, user.capabilities.supportsParallelTools)
        assertEquals(CapabilitySource.USER, user.sourceOf(ResolvedModelCapabilities.FIELD_SUPPORTS_PARALLEL_TOOLS))
    }

    /** 逐字段来源摘要：只含字段名与来源标签，供请求追踪 budget_sources 使用。 */
    @Test
    fun `source summary lists field provenance without credentials`() {
        val s = settings("gpt-4o", overrides = """{"gpt-4o":{"context_window":50000}}""")
        putFor(s, """{"id":"gpt-4o","max_output_tokens":9000}""")
        val summary = resolveModelCapabilities(s).sourceSummary()
        assertTrue(summary.contains("context_window=user"))
        assertTrue(summary.contains("max_output_tokens=provider"))
        assertTrue(summary.contains("supports_parallel_tools=catalog"))
        assertTrue(summary.contains("supports_streaming=catalog"))
        assertFalse("来源摘要不得含 API Key", summary.contains("sk-merge-secret"))
        assertFalse(summary.contains("Authorization"))
    }
}