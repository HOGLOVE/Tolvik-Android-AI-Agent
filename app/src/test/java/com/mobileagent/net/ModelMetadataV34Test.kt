package com.mobileagent.net

import com.mobileagent.model.AppSettings
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 1.23.34 统一模型元数据（任务书 3.1 / 测试场景 1、2、3、4、24）。
 * 解析走真实 /models 响应 DTO（ModelListResponse → ModelInfo → toCapabilities），
 * 降级走真实预算链（resolveModelCapabilities → resolveRequestChainContextBudget）。
 */
class ModelMetadataV34Test {

    private val json = Json { ignoreUnknownKeys = true }

    @Before fun setUp() = ModelCapabilitiesCache.clear()
    @After fun tearDown() = ModelCapabilitiesCache.clear()

    private fun parseOne(raw: String): ModelInfo =
        json.decodeFromString(ModelListResponse.serializer(), """{"data":[$raw]}""").data.single()

    /** 按解析器同一 scope 写入缓存：模拟真实 /models 刷新落缓存的路径。 */
    private fun putFor(settings: AppSettings, vararg raw: String) {
        val scope = ModelCapabilitiesCache.scope(settings.apiPath, settings.apiKey, settings.extraHeaders, settings.providerId)
        ModelCapabilitiesCache.put(settings.baseUrl, raw.map { parseOne(it) }, scope = scope)
    }

    /** 场景 1：完整元数据解析——全部字段逐一落到 ModelCapabilities。 */
    @Test
    fun `full metadata parses every unified field`() {
        val info = parseOne(
            """
            {"id":"full-model","context_window":200000,"max_output_tokens":32768,
             "supports_streaming":true,"supports_tools":true,"supports_parallel_tools":false,
             "supports_vision":true,"supports_reasoning":true,"supports_json_mode":true,
             "reasoning_effort_levels":["low","medium","high"],
             "supports_input_modalities":["text","image"],
             "supports_output_modalities":["text"]}
            """.trimIndent()
        )
        val caps = info.toCapabilities()!!
        assertEquals("full-model", caps.id)
        assertEquals(200000, caps.contextWindowTokens)
        assertEquals(32768, caps.maxOutputTokens)
        assertEquals(true, caps.supportsStreaming)
        assertEquals(true, caps.supportsTools)
        assertEquals(false, caps.supportsParallelTools)
        assertEquals(true, caps.supportsVision)
        assertEquals(true, caps.supportsReasoning)
        assertEquals(true, caps.supportsJsonMode)
        assertEquals(listOf("low", "medium", "high"), caps.supportedEfforts)
        assertEquals(listOf("text", "image"), caps.inputModalities)
        assertEquals(listOf("text"), caps.outputModalities)
    }

    /** 场景 2：部分元数据——缺失字段保持 null/空，绝不把未知当 false。 */
    @Test
    fun `partial metadata keeps absent fields unknown`() {
        val caps = parseOne("""{"id":"partial","context_window":65536,"supports_tools":false}""").toCapabilities()!!
        assertEquals(65536, caps.contextWindowTokens)
        assertEquals(false, caps.supportsTools)
        assertNull(caps.maxOutputTokens)
        assertNull(caps.supportsStreaming)
        assertNull(caps.supportsVision)
        assertNull(caps.supportsReasoning)
        assertNull(caps.supportsJsonMode)
        assertTrue(caps.inputModalities.isEmpty())
        assertTrue(caps.supportedEfforts.isEmpty())
    }

    /** 场景 3：缺上下文窗口 → 解析为未知，预算链走保守降级而不是失败。 */
    @Test
    fun `missing context window degrades conservatively through real budget chain`() {
        val settings = AppSettings(baseUrl = "https://legacy.example/v1", apiKey = "k", model = "legacy-no-window")
        putFor(settings, """{"id":"legacy-no-window","max_output_tokens":4096}""")
        val resolved = resolveModelCapabilities(settings)
        assertNull(resolved.capabilities.contextWindowTokens)
        assertEquals(CapabilitySource.DEFAULT, resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW))
        val chain = com.mobileagent.agent.resolveRequestChainContextBudget(settings)
        assertEquals(16_000, chain.compressionWindowTokens)
        assertEquals(48_000, chain.historyChars)
        assertEquals(0, chain.inputChars)
    }

    /** 场景 4：缺输出限制 → 预留走 effort 派生；max_output 绝不当上下文窗口。 */
    @Test
    fun `missing output limit uses effort reserve and never becomes the window`() {
        val settings = AppSettings(baseUrl = "https://legacy.example/v1", apiKey = "k", model = "no-output-limit")
        putFor(settings, """{"id":"no-output-limit","context_window":32000}""")
        val plan = com.mobileagent.agent.ContextBudgetManager.plan(settings)
        val candidate = plan.candidates.single()
        assertEquals(32_000, candidate.windowTokens)
        assertNull(candidate.resolved.capabilities.maxOutputTokens)
        // 1.23.36：缺失输出限制时 effort 预留（32768）被「四分之一窗口」钳制到 8000，
        // 不再吃光小窗口造成误拒绝；调整原因可追踪。
        assertEquals(8_000, candidate.outputReserveTokens)
        assertTrue(
            "窗口比例钳制必须记录原因：${candidate.adjustments}",
            "output_reserve_capped_by_window_ratio" in candidate.adjustments
        )
        assertTrue("输出预留不得等于上下文窗口", candidate.outputReserveTokens != candidate.windowTokens)
    }

    /** max_output_tokens 只能收紧输出预留，不能反过来当窗口（3.3-4）。 */
    @Test
    fun `max output tokens never used as context window`() {
        val settings = AppSettings(baseUrl = "https://x.example/v1", apiKey = "k", model = "tiny-output")
        putFor(settings, """{"id":"tiny-output","max_output_tokens":1024}""")
        val resolved = resolveModelCapabilities(settings)
        assertNull("没有窗口来源时窗口必须保持未知", resolved.capabilities.contextWindowTokens)
        assertEquals(1024, resolved.capabilities.maxOutputTokens)
    }

    /** 合并刷新：降级响应（只有 id）不得抹掉已缓存的能力字段（3.2-3）。 */
    @Test
    fun `merge keeps previously known flags when refresh omits them`() {
        val baseUrl = "https://merge.example/v1"
        ModelCapabilitiesCache.put(
            baseUrl,
            listOf(parseOne("""{"id":"m","context_window":128000,"supports_vision":true,"supports_json_mode":true}"""))
        )
        ModelCapabilitiesCache.merge(baseUrl, listOf(parseOne("""{"id":"m"}""")))
        val caps = ModelCapabilitiesCache.get(baseUrl, "m")!!
        assertEquals(128000, caps.contextWindowTokens)
        assertEquals(true, caps.supportsVision)
        assertEquals(true, caps.supportsJsonMode)
    }

    /** 平铺别名与嵌套字段等价；两者都给时嵌套优先（旧口径）。 */
    @Test
    fun `flat alias fields parse and nested fields win conflicts`() {
        val aliasOnly = parseOne(
            """{"id":"a","reasoning_effort_levels":["low","high"],"supports_input_modalities":["text","image"]}"""
        ).toCapabilities()!!
        assertEquals(listOf("low", "high"), aliasOnly.supportedEfforts)
        assertEquals(listOf("text", "image"), aliasOnly.inputModalities)

        val both = parseOne(
            """{"id":"b","effort":{"supported_levels":["medium"]},"reasoning_effort_levels":["low"],
               "input_modalities":["text"],"supports_input_modalities":["text","image"]}"""
        ).toCapabilities()!!
        assertEquals(listOf("medium"), both.supportedEfforts)
        assertEquals(listOf("text"), both.inputModalities)
    }

    /** 非法数值（0/负窗口）按未声明处理；未知字段一律忽略（向前兼容）。 */
    @Test
    fun `invalid numbers treated as absent and unknown fields ignored`() {
        val caps = parseOne(
            """{"id":"weird","context_window":0,"max_output_tokens":-5,"future_field":{"x":1}}"""
        ).toCapabilities()!!
        assertNull(caps.contextWindowTokens)
        assertNull(caps.maxOutputTokens)
        assertFalse(caps.hasUsefulMetadata())
    }

    /** 场景 24（元数据侧）：旧 Provider 只回 id——解析不失败，请求链照常可算。 */
    @Test
    fun `legacy provider returning only ids still resolves and budgets`() {
        val settings = AppSettings(baseUrl = "https://old.example/v1", apiKey = "k", model = "old-model")
        putFor(settings, """{"id":"old-model"}""")
        val resolved = resolveModelCapabilities(settings)
        assertEquals("old-model", resolved.capabilities.id)
        // 通用默认：流式/工具按兼容放行，vision 未知不得拦截。
        assertEquals(true, resolved.capabilities.supportsStreaming)
        assertEquals(true, resolved.capabilities.supportsTools)
        assertTrue(supportsImageInput(resolved))
        val chain = com.mobileagent.agent.resolveRequestChainContextBudget(settings)
        assertTrue(chain.historyChars > 0)
    }

    /** 缓存持久化口径：新字段经 put/get 往返不丢（JVM 侧无 prefs 也成立）。 */
    @Test
    fun `new flags survive cache round trip`() {
        val baseUrl = "https://rt.example/v1"
        val scope = ModelCapabilitiesCache.scope("/chat/completions", "key-a", "", "openai")
        ModelCapabilitiesCache.put(
            baseUrl,
            listOf(parseOne("""{"id":"rt","supports_parallel_tools":false,"supports_reasoning":true}""")),
            scope = scope
        )
        val caps = ModelCapabilitiesCache.get(baseUrl, "rt", scope = scope)!!
        assertEquals(false, caps.supportsParallelTools)
        assertEquals(true, caps.supportsReasoning)
        // 不同账号 scope 隔离：不得串用能力数据（兼容项 6）。
        val otherScope = ModelCapabilitiesCache.scope("/chat/completions", "key-b", "", "openai")
        assertNull(ModelCapabilitiesCache.get(baseUrl, "rt", scope = otherScope))
        assertNotNull(ModelCapabilitiesCache.get(baseUrl, "rt", scope = scope))
    }
}