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
 * 1.23.34 元数据优先级与模型切换（任务书 3.2 / 测试场景 5、6、7、8）。
 * 全部通过真实解析入口 [resolveModelCapabilities] + 真实缓存 [ModelCapabilitiesCache]，
 * 不 mock 优先级逻辑本身。
 */
class ModelCapabilityResolverV34Test {

    private val json = Json { ignoreUnknownKeys = true }

    @Before fun setUp() = ModelCapabilitiesCache.clear()
    @After fun tearDown() = ModelCapabilitiesCache.clear()

    private fun parseOne(raw: String): ModelInfo =
        json.decodeFromString(ModelListResponse.serializer(), """{"data":[$raw]}""").data.single()

    private fun putFor(settings: AppSettings, vararg raw: String) {
        val scope = ModelCapabilitiesCache.scope(settings.apiPath, settings.apiKey, settings.extraHeaders, settings.providerId)
        ModelCapabilitiesCache.put(settings.baseUrl, raw.map { parseOne(it) }, scope = scope)
    }

    private fun settings(model: String, overrides: String = "", manualWindow: Int = 0) = AppSettings(
        baseUrl = "https://prio.example/v1",
        apiKey = "sk-test-key",
        providerId = "openai",
        model = model,
        modelCapabilityOverrides = overrides,
        contextWindowTokens = manualWindow
    )

    /** 场景 5：三方冲突逐字段裁决——USER > PROVIDER > CATALOG > DEFAULT。 */
    @Test
    fun `field conflict resolves by fixed source priority`() {
        // gpt-4o 目录窗口 128000；Provider 报 100000；用户覆盖表 50000 → USER 胜出。
        val s = settings("gpt-4o", overrides = """{"gpt-4o":{"context_window":50000}}""")
        putFor(s, """{"id":"gpt-4o","context_window":100000,"max_output_tokens":9000}""")
        val resolved = resolveModelCapabilities(s)
        assertEquals(50_000, resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.USER, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
        // 用户没给 max_output → Provider 胜出，不被用户「空字段」覆盖。
        assertEquals(9_000, resolved.capabilities.maxOutputTokens)
        assertEquals(CapabilitySource.PROVIDER, resolved.sourceOf(ResolvedModelCapabilities.FIELD_MAX_OUTPUT))
    }

    /** 场景 5 续：Provider 与目录冲突 → PROVIDER；只有目录 → CATALOG；都没有 → DEFAULT/未知。 */
    @Test
    fun `provider beats catalog and catalog beats default`() {
        val s = settings("gpt-4o")
        putFor(s, """{"id":"gpt-4o","context_window":100000}""")
        var resolved = resolveModelCapabilities(s)
        assertEquals(100_000, resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.PROVIDER, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
        // Provider 没给 max_output → 目录兜底。
        assertEquals(16_384, resolved.capabilities.maxOutputTokens)
        assertEquals(CapabilitySource.CATALOG, resolved.sourceOf(ResolvedModelCapabilities.FIELD_MAX_OUTPUT))

        ModelCapabilitiesCache.clear()
        resolved = resolveModelCapabilities(s)
        assertEquals(128_000, resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.CATALOG, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))

        val custom = resolveModelCapabilities(settings("my-private-model-v9"))
        assertNull(custom.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.DEFAULT, custom.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
        // 通用默认：流式/工具放行，vision 未知不得当 false。
        assertEquals(true, custom.capabilities.supportsStreaming)
        assertNull(custom.capabilities.supportsVision)
    }

    /** 场景 6：设置页手动窗口（USER）不被 Provider/目录覆盖；缺失字段不覆盖有效值。 */
    @Test
    fun `manual window is user source and absent fields never overwrite`() {
        val s = settings("gpt-4o", manualWindow = 4096)
        putFor(s, """{"id":"gpt-4o","context_window":128000,"supports_vision":true}""")
        val resolved = resolveModelCapabilities(s)
        assertEquals(4_096, resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.USER, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
        // 手动窗口只覆盖窗口字段：vision 仍取 Provider。
        assertEquals(true, resolved.capabilities.supportsVision)
        assertEquals(CapabilitySource.PROVIDER, resolved.sourceOf(ResolvedModelCapabilities.FIELD_SUPPORTS_VISION))
    }

    /** 场景 6 续：用户显式 supports_vision=true 不被目录模态表静默压掉。 */
    @Test
    fun `user vision flag wins over catalog modality list`() {
        val s = settings("deepseek-chat", overrides = """{"deepseek-chat":{"supports_vision":true}}""")
        val resolved = resolveModelCapabilities(s)
        assertEquals(CapabilitySource.USER, resolved.sourceOf(ResolvedModelCapabilities.FIELD_SUPPORTS_VISION))
        assertTrue("用户显式声明视觉能力必须放行图像", supportsImageInput(resolved))
        // 无用户声明时按目录模态表：deepseek-chat 纯文本 → 拦截图像。
        assertFalse(supportsImageInput(resolveModelCapabilities(settings("deepseek-chat"))))
    }

    /** 场景 7：模型切换重新解析——两个模型各自缓存，切换后不串能力。 */
    @Test
    fun `model switch re-resolves without cross model leakage`() {
        val base = settings("model-big")
        putFor(
            base,
            """{"id":"model-big","context_window":200000,"max_output_tokens":32000,"supports_vision":true}""",
            """{"id":"model-small","context_window":8000,"max_output_tokens":2000,"supports_vision":false}"""
        )
        val big = resolveModelCapabilities(base)
        assertEquals(200_000, big.capabilities.contextWindowTokens)
        assertTrue(supportsImageInput(big))

        val small = resolveModelCapabilities(base.copy(model = "model-small"))
        assertEquals(8_000, small.capabilities.contextWindowTokens)
        assertEquals(2_000, small.capabilities.maxOutputTokens)
        assertFalse(supportsImageInput(small))
        // 切回来仍是自己的值（解析无粘性状态）。
        assertEquals(200_000, resolveModelCapabilities(base).capabilities.contextWindowTokens)
    }

    /** 场景 8：别名与 vendor 前缀归一化——目录命中、Provider 缓存按规范 id 兜底、请求仍发原始 id。 */
    @Test
    fun `alias resolves to canonical entry and provider cache fallback`() {
        val s = settings("openai/GPT-4O")
        // Provider 缓存只存了规范 id：别名请求也应命中。
        putFor(s, """{"id":"gpt-4o","context_window":111000}""")
        val resolved = resolveModelCapabilities(s)
        assertEquals("openai/GPT-4O", resolved.modelId)
        assertEquals("gpt-4o", resolved.canonicalId)
        assertEquals(111_000, resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.PROVIDER, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))

        ModelCapabilitiesCache.clear()
        val catalogOnly = resolveModelCapabilities(s)
        assertEquals(128_000, catalogOnly.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.CATALOG, catalogOnly.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
    }

    /** 场景 8 续：自定义 id 不被拒绝、不套用别的模型能力；覆盖表可按自定义 id 配置。 */
    @Test
    fun `custom model id gets defaults and honors its own override`() {
        val plain = resolveModelCapabilities(settings("my-private-model-v9"))
        assertNull(ModelCatalog.lookup("my-private-model-v9"))
        assertNull(plain.capabilities.contextWindowTokens)
        assertTrue(supportsImageInput(plain))

        val configured = resolveModelCapabilities(
            settings("my-private-model-v9", overrides = """{"my-private-model-v9":{"context_window":60000,"supports_vision":false}}""")
        )
        assertEquals(60_000, configured.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.USER, configured.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
        assertFalse(supportsImageInput(configured))
    }

    /** 覆盖表写坏（非法 JSON）静默忽略：请求绝不因用户配置解析失败而失败。 */
    @Test
    fun `malformed override json is ignored without failing resolution`() {
        val s = settings("gpt-4o", overrides = "{not-json!!")
        val resolved = resolveModelCapabilities(s)
        assertEquals(128_000, resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.CATALOG, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
    }

    /** 可解释性：explain() 标注每字段来源，且不泄露 Key/认证头。 */
    @Test
    fun `explain records provenance and contains no credentials`() {
        val s = settings("gpt-4o", overrides = """{"gpt-4o":{"context_window":50000}}""")
        putFor(s, """{"id":"gpt-4o","max_output_tokens":9000}""")
        val text = resolveModelCapabilities(s).explain()
        assertTrue(text.contains("window=50000(user)"))
        assertTrue(text.contains("max_output=9000(provider)"))
        assertFalse("解释文本不得包含 API Key", text.contains("sk-test-key"))
        assertFalse(text.contains("Authorization"))
    }

    /** 覆盖表按模型键控且归一化匹配：别名键也能命中；其他模型的条目不串。 */
    @Test
    fun `override table keys normalize and stay model scoped`() {
        val s = settings("gpt-4o", overrides = """{"GPT4O":{"context_window":77000},"deepseek-chat":{"context_window":1}}""")
        val resolved = resolveModelCapabilities(s)
        assertEquals(77_000, resolved.capabilities.contextWindowTokens)
        // deepseek-chat 的条目不得影响 gpt-4o。
        val other = resolveModelCapabilities(s, model = "qwen-plus")
        assertEquals(131_072, other.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.CATALOG, other.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
    }
}