package com.mobileagent.net

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCapabilitiesTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `models response parses optional context output and effort metadata`() {
        val response = json.decodeFromString(
            ModelListResponse.serializer(),
            """{"data":[{"id":"deepseek-flash","name":"DeepSeek-V4.1-Flash","context_window":1048576,"max_output_tokens":393216,"input_modalities":["text","image"],"output_modalities":["text"],"effort":{"supported_levels":["low","high","max"],"default_level":"high"},"api_capabilities":{"chat_completions":{"reasoning_content_replay":true}}}]}"""
        )
        val capability = response.data.single().toCapabilities()!!
        assertEquals(1_048_576, capability.contextWindowTokens)
        assertEquals(393_216, capability.maxOutputTokens)
        assertEquals(listOf("text", "image"), capability.inputModalities)
        assertEquals(listOf("low", "high", "max"), capability.supportedEfforts)
        assertEquals("high", capability.defaultEffort)
        assertTrue(capability.apiCapabilities!!.containsKey("chat_completions"))
    }

    @Test
    fun `unknown or missing metadata remains optional`() {
        val response = json.decodeFromString(
            ModelListResponse.serializer(),
            """{"data":[{"id":"proxy-model","future_field":{"anything":true}}]}"""
        )
        val capability = response.data.single().toCapabilities()!!
        assertNull(capability.contextWindowTokens)
        assertNull(capability.maxOutputTokens)
        assertTrue(capability.supportedEfforts.isEmpty())
    }

    @Test
    fun `malformed optional metadata falls back to model id`() {
        val parsed = parseModelInfoList(
            json,
            """{"data":[{"id":"proxy-model","context_window":"not-a-number"},{"id":"valid-model","context_window":32000}]}"""
        )
        assertEquals(listOf("proxy-model", "valid-model"), parsed.mapNotNull { it.id })
        assertNull(parsed.first().contextWindow)
        assertEquals(32_000, parsed.last().contextWindow)
    }

    @Test
    fun `partial metadata without context window is not complete for budget decisions`() {
        ModelCapabilitiesCache.clear()
        val baseUrl = "https://provider.example/v1"
        ModelCapabilitiesCache.put(
            baseUrl,
            listOf(ModelInfo(id = "output-only", maxOutputTokens = 16_000))
        )
        assertFalse(ModelCapabilitiesCache.hasUsefulCapabilities(baseUrl, "output-only"))

        ModelCapabilitiesCache.merge(
            baseUrl,
            listOf(ModelInfo(id = "output-only", contextWindow = 128_000))
        )
        assertTrue(ModelCapabilitiesCache.hasUsefulCapabilities(baseUrl, "output-only"))
        val merged = ModelCapabilitiesCache.get(baseUrl, "output-only")
        assertEquals(128_000, merged?.contextWindowTokens)
        assertEquals(16_000, merged?.maxOutputTokens)
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `cache isolates credentials and API paths without retaining raw keys`() {
        ModelCapabilitiesCache.clear()
        val scopeA = ModelCapabilitiesCache.scope("/v1", "secret-account-a")
        val scopeB = ModelCapabilitiesCache.scope("/v1", "secret-account-b")
        assertFalse(scopeA.contains("secret-account-a"))
        ModelCapabilitiesCache.put("https://provider.example", listOf(ModelInfo(id = "m", contextWindow = 32_000)), scope = scopeA)
        assertEquals(32_000, ModelCapabilitiesCache.get("https://provider.example", "m", scope = scopeA)?.contextWindowTokens)
        assertNull(ModelCapabilitiesCache.get("https://provider.example", "m", scope = scopeB))
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `capability cache expires and explicit user override wins`() {
        ModelCapabilitiesCache.clear()
        // put 的 TTL 从插入时刻起算；resolveContextWindow 内部用的是真实时钟，
        // 所以这里必须以真实时间为基准写入，否则写入即过期（曾用假时钟 1_000L 导致必挂）。
        val now = System.currentTimeMillis()
        val info = ModelInfo(id = "deepseek-flash", contextWindow = 1_048_576)
        ModelCapabilitiesCache.put("https://api.deepseek.com/v1", listOf(info), nowMs = now)
        assertEquals(
            1_048_576,
            ModelCapabilitiesCache.resolveContextWindow("https://api.deepseek.com/v1/", "deepseek-flash", 0)
        )
        assertEquals(
            64_000,
            ModelCapabilitiesCache.resolveContextWindow("https://api.deepseek.com/v1", "deepseek-flash", 64_000)
        )
        assertNull(ModelCapabilitiesCache.get("https://api.deepseek.com/v1", "deepseek-flash", nowMs = now + ModelCapabilitiesCache.CACHE_TTL_MS))
        ModelCapabilitiesCache.clear()
    }
    @Test
    fun `declared effort capabilities constrain request while preserving user choice when supported`() {
        val capabilities = ModelCapabilities(
            id = "custom-reasoner",
            supportedEfforts = listOf("low", "high"),
            defaultEffort = "high"
        )
        assertEquals("low", resolveReasoningEffort("custom-reasoner", "low", capabilities))
        assertEquals("high", resolveReasoningEffort("custom-reasoner", "medium", capabilities))
        assertEquals("high", resolveReasoningEffort("custom-reasoner", "max", capabilities))
        assertNull(resolveReasoningEffort("custom-reasoner", "none", capabilities))
    }

    @Test
    fun `unknown effort metadata keeps legacy behavior and unsupported unknown levels are omitted`() {
        assertEquals("medium", resolveReasoningEffort("generic-model", "medium", null))
        val capabilities = ModelCapabilities(id = "generic-model", supportedEfforts = listOf("low", "high"))
        assertEquals("high", resolveReasoningEffort("generic-model", "medium", capabilities))
    }

    @Test
    fun `declared input modalities constrain image requests while unknown metadata remains compatible`() {
        assertTrue(supportsInputModality(null, "image"))
        assertTrue(supportsInputModality(ModelCapabilities(id = "text-only"), "image"))
        assertTrue(supportsInputModality(ModelCapabilities(id = "vision", inputModalities = listOf("text", "image")), "image"))
        assertFalse(supportsInputModality(ModelCapabilities(id = "text-only", inputModalities = listOf("text")), "image"))
    }

    @Test
    fun `api capability metadata overrides host heuristic for reasoning replay`() {
        val declaredTrue = ModelCapabilities(
            id = "proxy-model",
            apiCapabilities = Json.parseToJsonElement("""{"chat_completions":{"reasoning_content_replay":true}}""") as kotlinx.serialization.json.JsonObject
        )
        val declaredFalse = ModelCapabilities(
            id = "deepseek-flash",
            apiCapabilities = Json.parseToJsonElement("""{"chat_completions":{"reasoning_content_replay":false}}""") as kotlinx.serialization.json.JsonObject
        )
        assertTrue(requiresReasoningReplay("https://proxy.example/v1", "proxy-model", declaredTrue))
        assertFalse(requiresReasoningReplay("https://api.deepseek.com/v1", "deepseek-flash", declaredFalse))
    }

    @Test
    fun `manual override wins over model name heuristic`() {
        ModelCapabilitiesCache.clear()
        assertEquals(
            8_000,
            ModelCapabilitiesCache.resolveContextWindow("https://provider.example/v1", "deepseek-x", 8_000)
        )
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `cached context window wins over model name heuristic`() {
        ModelCapabilitiesCache.clear()
        val baseUrl = "https://provider.example/v1"
        ModelCapabilitiesCache.put(
            baseUrl,
            listOf(ModelInfo(id = "deepseek-v4.1-flash-1017", contextWindow = 64_000)),
            nowMs = System.currentTimeMillis()
        )
        assertEquals(64_000, ModelCapabilitiesCache.resolveContextWindow(baseUrl, "deepseek-v4.1-flash-1017", 0))
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `model name heuristic fills gap when override and cache are both absent`() {
        ModelCapabilitiesCache.clear()
        assertEquals(
            128_000,
            ModelCapabilitiesCache.resolveContextWindow("https://provider.example/v1", "deepseek-v4.1-flash-1017", 0)
        )
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `gemini model name heuristic resolves to one million tokens`() {
        ModelCapabilitiesCache.clear()
        assertEquals(1_000_000, HeuristicContextWindows.of("gemini-2.5-pro"))
        assertEquals(
            1_000_000,
            ModelCapabilitiesCache.resolveContextWindow("https://provider.example/v1", "gemini-2.5-pro", 0)
        )
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `unrecognized model name stays unknown instead of guessing`() {
        ModelCapabilitiesCache.clear()
        assertEquals(0, HeuristicContextWindows.of("mystery-model-v0"))
        assertEquals(
            0,
            ModelCapabilitiesCache.resolveContextWindow("https://provider.example/v1", "mystery-model-v0", 0)
        )
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `explicit k suffix in model name overrides vendor default instead of inflating budget`() {
        // moonshot-v1-8k 这类自带窗口量级的别名，若先命中厂商关键词会被抬到 128K。
        assertEquals(8_000, HeuristicContextWindows.of("moonshot-v1-8k"))
        assertEquals(32_000, HeuristicContextWindows.of("qwen2.5-32k-chat"))
    }

}
