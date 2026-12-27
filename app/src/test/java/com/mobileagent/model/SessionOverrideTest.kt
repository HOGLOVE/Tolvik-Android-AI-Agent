package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话级运行配置覆盖（1.23.42）。
 *
 * 重点不是「能赋值」，而是两个安全边界：
 * 1. 目标供应商没有 Key/地址时，**不能**拿全局的 Key 去打别家端点；
 * 2. 未知枚举值（旧版本残留）按继承处理，不能让会话打不开。
 */
class SessionOverrideTest {

    private val global = AppSettings(
        providerId = "deepseek",
        baseUrl = "https://api.deepseek.com",
        apiKey = "sk-deepseek",
        model = "deepseek-chat",
        thinkingLevel = ThinkingLevel.MEDIUM,
        perfMode = PerfMode.FAST,
        providerConfigs = listOf(
            ProviderConfig(
                providerId = "deepseek",
                apiKey = "sk-deepseek",
                baseUrl = "https://api.deepseek.com",
                model = "deepseek-chat"
            ),
            ProviderConfig(
                providerId = "kimi",
                apiKey = "sk-kimi",
                baseUrl = "https://api.moonshot.cn/v1",
                model = "kimi-k2",
                apiPath = "/chat/completions"
            ),
            ProviderConfig(providerId = "empty", apiKey = "", baseUrl = "")
        )
    )

    @Test
    fun `空覆盖不改变任何设置`() {
        assertEquals(global, global.withRunOverrides(SessionOverride.NONE))
    }

    @Test
    fun `覆盖供应商时同时切 baseUrl 与密钥`() {
        val result = global.withRunOverrides(
            SessionOverride(providerId = "kimi", model = "kimi-k2-turbo")
        )
        assertEquals("kimi", result.providerId)
        assertEquals("https://api.moonshot.cn/v1", result.baseUrl)
        assertEquals("sk-kimi", result.apiKey)
        assertEquals("kimi-k2-turbo", result.model)
    }

    @Test
    fun `目标供应商没有密钥时放弃整个模型覆盖`() {
        val result = global.withRunOverrides(
            SessionOverride(providerId = "empty", model = "ghost-model")
        )
        // 仍用全局供应商与模型：绝不能出现「deepseek 的 Key + ghost-model」这种组合
        assertEquals("deepseek", result.providerId)
        assertEquals("sk-deepseek", result.apiKey)
        assertEquals("deepseek-chat", result.model)
    }

    @Test
    fun `思考档与执行节奏可以单独覆盖`() {
        val result = global.withRunOverrides(
            SessionOverride(thinkingLevel = ThinkingLevel.HIGH, perfMode = PerfMode.SLOW)
        )
        assertEquals(ThinkingLevel.HIGH, result.thinkingLevel)
        assertEquals(PerfMode.SLOW, result.perfMode)
        // 未覆盖的维度保持全局值
        assertEquals("deepseek-chat", result.model)
        assertEquals("deepseek", result.providerId)
    }

    @Test
    fun `未知枚举字符串按继承处理`() {
        val parsed = SessionOverride.of(
            providerId = " ",
            model = "",
            thinkingLevel = "ULTRA",
            perfMode = "TURBO"
        )
        assertNull(parsed.providerId)
        assertNull(parsed.model)
        assertNull(parsed.thinkingLevel)
        assertNull(parsed.perfMode)
        assertTrue(parsed.isEmpty)
    }

    // ------------------------------------------------ 图像模型覆盖（DB v34，P2①）

    @Test
    fun `只覆盖图像模型时不动供应商与对话模型`() {
        val result = global.withRunOverrides(SessionOverride(imageModel = "dall-e-3"))
        assertEquals("dall-e-3", result.imageModel)
        // 反向亦然：对话侧一个字都不能变
        assertEquals("deepseek", result.providerId)
        assertEquals("deepseek-chat", result.model)
        assertEquals("sk-deepseek", result.apiKey)
        assertEquals("https://api.deepseek.com", result.baseUrl)
        assertEquals(ThinkingLevel.MEDIUM, result.thinkingLevel)
        assertEquals(PerfMode.FAST, result.perfMode)
    }

    @Test
    fun `覆盖对话模型时不动图像模型`() {
        val base = global.copy(imageModel = "dall-e-3")
        val result = base.withRunOverrides(SessionOverride(providerId = "kimi", model = "kimi-k2-turbo"))
        assertEquals("dall-e-3", result.imageModel)
        assertEquals("kimi-k2-turbo", result.model)
        assertEquals("sk-kimi", result.apiKey)
    }

    @Test
    fun `只有空白图像模型时仍算空覆盖`() {
        // 新增维度不能把 SessionOverride.NONE 的判空判据弄脏：否则每个会话都会被
        // 当成「有覆盖」，withRunOverrides 里那条 isEmpty 短路失效。
        assertTrue(SessionOverride(imageModel = "  ").isEmpty)
        assertEquals(global, global.withRunOverrides(SessionOverride(imageModel = "")))
    }

    @Test
    fun `of 解析图像模型并剔除空白`() {
        assertEquals("dall-e-3", SessionOverride.of(null, null, null, null, "dall-e-3").imageModel)
        assertNull(SessionOverride.of(null, null, null, null, " ").imageModel)
        // 既有四参调用点（老代码/老测试）不传第 5 个参数：必须照旧编译、行为不变
        assertNull(SessionOverride.of("deepseek", "deepseek-chat", "MEDIUM", "FAST").imageModel)
    }

    @Test
    fun `merge 只改指定维度其余继承`() {
        val base = SessionOverride(providerId = "kimi", model = "kimi-k2", imageModel = "dall-e-3")
        val merged = base.merge(thinkingLevel = ThinkingLevel.HIGH)
        assertEquals("kimi", merged.providerId)
        assertEquals("kimi-k2", merged.model)
        assertEquals("dall-e-3", merged.imageModel)
        assertEquals(ThinkingLevel.HIGH, merged.thinkingLevel)

        val onlyImage = base.merge(imageModel = "gpt-image-1")
        assertEquals("gpt-image-1", onlyImage.imageModel)
        assertEquals("kimi", onlyImage.providerId)
        assertEquals("kimi-k2", onlyImage.model)
    }
}
