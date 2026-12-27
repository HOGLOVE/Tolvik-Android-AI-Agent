package com.mobileagent.net

import com.mobileagent.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.35 整合修复 T04 / 测试 36–39：
 * DeepSeek Flash 静态目录兜底、/models 动态元数据逐字段优先、别名与模型切换。
 *
 * 官方来源：DeepSeek Models & Pricing / Thinking Mode 文档（2026-11-17 核验）。
 */
class DeepSeekFlashCatalogTest {

    private fun settings(model: String = "deepseek-flash"): AppSettings = AppSettings(
        providerId = "deepseek",
        baseUrl = "https://catalog-${System.nanoTime()}.test/v1",
        apiKey = "",
        model = model
    )

    private fun scopeOf(settings: AppSettings): String = ModelCapabilitiesCache.scope(
        settings.apiPath, settings.apiKey, settings.extraHeaders, settings.providerId
    )

    @Test
    fun `目录提供 Flash 静态兜底字段与来源记录`() {
        val entry = ModelCatalog.lookup("deepseek-flash")
        requireNotNull(entry)
        assertEquals("deepseek-flash", entry.id)
        assertEquals(1_048_576, entry.contextWindowTokens)
        assertEquals(393_216, entry.maxOutputTokens)
        assertEquals(true, entry.supportsVision)
        assertEquals(true, entry.supportsReasoning)
        assertEquals(listOf("high", "max"), entry.supportedEfforts)
        assertEquals("high", entry.defaultEffort)
        assertEquals(listOf("text", "image"), entry.inputModalities)
        assertNull("并行工具官方未声明，必须保持 unknown", entry.supportsParallelTools)
        assertTrue(entry.sourceNote.contains("官方"))
        assertEquals("2026-11-17", entry.verifiedAt)
    }

    @Test
    fun `解析 Flash 时目录字段生效且来源为 CATALOG`() {
        val s = settings()
        val resolved = resolveModelCapabilities(s, "deepseek-flash", nowMs = 1L)
        assertEquals("deepseek-flash", resolved.canonicalId)
        assertEquals(1_048_576, resolved.capabilities.contextWindowTokens)
        assertEquals(393_216, resolved.capabilities.maxOutputTokens)
        assertEquals(true, resolved.capabilities.supportsVision)
        assertEquals(true, resolved.capabilities.supportsReasoning)
        assertEquals(listOf("high", "max"), resolved.capabilities.supportedEfforts)
        assertEquals("high", resolved.capabilities.defaultEffort)
        assertEquals(listOf("text", "image"), resolved.capabilities.inputModalities)
        assertEquals(
            CapabilitySource.CATALOG,
            resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW)
        )
        assertEquals(
            CapabilitySource.CATALOG,
            resolved.sourceOf(ResolvedModelCapabilities.FIELD_SUPPORTS_VISION)
        )
    }

    @Test
    fun `官方别名命中同一规范模型`() {
        val s = settings("deepseek-v4.1-flash")
        val resolved = resolveModelCapabilities(s, "deepseek-v4.1-flash", nowMs = 1L)
        assertEquals("deepseek-v4.1-flash", resolved.modelId)
        assertEquals("deepseek-flash", resolved.canonicalId)
        assertEquals(1_048_576, resolved.capabilities.contextWindowTokens)
    }

    @Test
    fun `动态 models 元数据逐字段覆盖静态目录`() {
        val s = settings()
        val scope = scopeOf(s)
        ModelCapabilitiesCache.put(
            s.baseUrl,
            listOf(
                ModelInfo(
                    id = "deepseek-flash",
                    contextWindow = 100_000,
                    maxOutputTokens = 8_000,
                    supportsVision = false
                )
            ),
            scope = scope
        )
        val resolved = resolveModelCapabilities(s, "deepseek-flash", nowMs = 1L)
        assertEquals(100_000, resolved.capabilities.contextWindowTokens)
        assertEquals(8_000, resolved.capabilities.maxOutputTokens)
        assertEquals(false, resolved.capabilities.supportsVision)
        assertEquals(
            CapabilitySource.PROVIDER,
            resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW)
        )
        // 未提供的字段仍回落目录；不得把整条记录整体覆盖。
        assertEquals(true, resolved.capabilities.supportsReasoning)
        assertEquals(listOf("high", "max"), resolved.capabilities.supportedEfforts)
        assertEquals(
            CapabilitySource.CATALOG,
            resolved.sourceOf(ResolvedModelCapabilities.FIELD_SUPPORTS_REASONING)
        )
    }

    @Test
    fun `动态元数据缺失字段逐字段回落`() {
        val s = settings()
        ModelCapabilitiesCache.put(
            s.baseUrl,
            listOf(ModelInfo(id = "deepseek-flash", contextWindow = 200_000)),
            scope = scopeOf(s)
        )
        val resolved = resolveModelCapabilities(s, "deepseek-flash", nowMs = 1L)
        assertEquals(200_000, resolved.capabilities.contextWindowTokens)
        assertEquals(393_216, resolved.capabilities.maxOutputTokens)
        assertEquals(true, resolved.capabilities.supportsVision)
        assertEquals(
            CapabilitySource.PROVIDER,
            resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW)
        )
        assertEquals(
            CapabilitySource.CATALOG,
            resolved.sourceOf(ResolvedModelCapabilities.FIELD_MAX_OUTPUT)
        )
    }

    @Test
    fun `未知模型不被目录猜测`() {
        val s = settings("proxy-unknown")
        val resolved = resolveModelCapabilities(s, "proxy-unknown", nowMs = 1L)
        assertNull(resolved.capabilities.contextWindowTokens)
        assertNull(resolved.capabilities.maxOutputTokens)
        assertNull(resolved.capabilities.supportsVision)
        assertEquals(
            CapabilitySource.DEFAULT,
            resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW)
        )
    }

    @Test
    fun `显式关闭思考在 models 未列 none 时仍发送 none`() {
        val caps = ModelCapabilities(
            id = "deepseek-flash",
            supportedEfforts = listOf("high", "max"),
            defaultEffort = "high",
            supportsReasoning = true
        )
        assertEquals("none", resolveReasoningEffort("deepseek-flash", "none", caps))
        assertEquals("high", resolveReasoningEffort("deepseek-flash", "low", caps))
        assertEquals("high", resolveReasoningEffort("deepseek-flash", "medium", caps))
        assertEquals("max", resolveReasoningEffort("deepseek-flash", "max", caps))
        // 未指定等级时采用模型声明的默认档。
        assertEquals("high", resolveReasoningEffort("deepseek-flash", null, caps))
    }

    @Test
    fun `模型切换后能力重新解析不沿用旧缓存`() {
        val s = settings()
        val flash = resolveModelCapabilities(s, "deepseek-flash", nowMs = 1L)
        val other = resolveModelCapabilities(s, "proxy-unknown", nowMs = 1L)
        assertEquals(1_048_576, flash.capabilities.contextWindowTokens)
        assertNull(other.capabilities.contextWindowTokens)
        assertFalse(flash.canonicalId == other.canonicalId)
    }
}
