package com.mobileagent.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型锁参策略（1.20.2）：真机日志实证 kimi-k3 对 temperature 只收 1、
 * reasoning_effort 只收 low/high/max，发错值一律 400。
 */
class ChatParamPolicyTest {

    @Test
    fun `kimi_k3 不支持自定义 temperature`() {
        assertFalse(supportsTemperature("kimi-k3"))
        assertFalse(supportsTemperature("Kimi-K3")) // 大小写不敏感
        assertFalse(supportsTemperature("kimi-k3-preview")) // 同族变体
    }

    @Test
    fun `锁参匹配不漏：其他分隔符写法同样命中`() {
        // 旧实现 contains("kimi-k3") 对这两种写法都漏判
        assertFalse(supportsTemperature("kimi/k3"))
        assertFalse(supportsTemperature("kimi:k3"))
    }

    @Test
    fun `带小版本号的 k3 写法同样命中`() {
        // 1.21.16：旧实现只按 '-' 切，kimi-k3.1-pro → [kimi, k3.1, pro] 与族 [kimi, k3]
        // 前缀不等而漏判，照发 temperature=0.7，服务端直接 400。
        assertFalse(supportsTemperature("kimi-k3.1-pro"))
        assertFalse(supportsTemperature("Kimi-K3.2-Preview"))
        assertEquals("high", reasoningEffortFor("kimi-k3.1-pro", "medium"))
        // '.' 切开后仍不误伤别的模型
        assertTrue(supportsTemperature("gpt-4o"))
        assertTrue(supportsTemperature("gpt-4.1-mini"))
    }

    @Test
    fun `锁参匹配不宽：族名出现在中间不算命中`() {
        // 自建代理常给模型名加前后缀，误判会静默把用户设的温度清零
        assertTrue(supportsTemperature("my-kimi-k3-proxy"))
        assertTrue(supportsTemperature("openrouter/kimi-k3"))
    }

    @Test
    fun `其他模型不受影响`() {
        assertTrue(supportsTemperature("moonshot-v1-8k"))
        assertTrue(supportsTemperature("deepseek-chat"))
        assertTrue(supportsTemperature("gpt-4o"))
        assertTrue(supportsTemperature(""))
    }

    @Test
    fun `kimi_k3 的 medium 就近映射为 high`() {
        assertEquals("high", reasoningEffortFor("kimi-k3", "medium"))
        assertEquals("low", reasoningEffortFor("kimi-k3", "low"))
        assertEquals("high", reasoningEffortFor("kimi-k3", "high"))
    }

    @Test
    fun `未开启思考时原样返回 null`() {
        assertNull(reasoningEffortFor("kimi-k3", null))
        assertNull(reasoningEffortFor("deepseek-chat", null))
    }

    @Test
    fun `其他模型的 reasoning_effort 原样透传`() {
        assertEquals("medium", reasoningEffortFor("deepseek-chat", "medium"))
    }


    @Test
    fun `DeepSeek Flash thinking OFF maps to none and MAX is preserved`() {
        assertEquals("none", reasoningEffortFor("deepseek-flash", "none"))
        assertEquals("low", reasoningEffortFor("deepseek-flash", "low"))
        assertEquals("high", reasoningEffortFor("deepseek-flash", "medium"))
        assertEquals("high", reasoningEffortFor("deepseek-flash", "high"))
        assertEquals("max", reasoningEffortFor("deepseek-flash", "max"))
        assertNull(reasoningEffortFor("gpt-4o", "none"))
        assertEquals("high", reasoningEffortFor("gpt-4o", "max"))
    }

    @Test
    fun `DeepSeek Flash replay is automatic only for official API host`() {
        assertTrue(requiresReasoningReplay("https://api.deepseek.com/v1", "deepseek-flash"))
        assertTrue(requiresReasoningReplay("https://api.deepseek.com", "deepseek-flash"))
        assertFalse(requiresReasoningReplay("https://proxy.example.com/v1", "deepseek-flash"))
        assertFalse(requiresReasoningReplay("https://api.deepseek.com/v1", "gpt-4o"))
    }

    @Test
    fun `带日期或预览尾标的 DeepSeek Flash 型号正常命中家族规则并排除代理名`() {
        assertEquals("none", reasoningEffortFor("deepseek-v4.1-flash-1214", "none"))
        assertEquals("high", reasoningEffortFor("deepseek-v4.1-flash-1214", "medium"))
        assertEquals("max", reasoningEffortFor("deepseek-v4.1-flash-20261117", "max"))
        assertEquals("none", reasoningEffortFor("deepseek-v4.1-flash-preview", "none"))
        assertTrue(requiresReasoningReplay("https://api.deepseek.com/v1", "deepseek-v4.1-flash-1214"))
        assertFalse(requiresReasoningReplay("https://api.deepseek.com/v1", "deepseek-flash-proxy"))
        assertFalse(requiresReasoningReplay("https://api.deepseek.com/v1", "my-deepseek-flash-proxy"))
    }

    @Test
    fun `400 且点名采样参数时触发降级`() {
        assertTrue(shouldStripParams("HTTP 400: invalid temperature: only 1 is allowed for this model"))
        assertTrue(shouldStripParams("400 Bad Request: unsupported reasoning_effort value"))
        assertTrue(shouldStripParams("Server returned 400 (reasoning effort not supported)"))
    }

    @Test
    fun `非 400 不触发降级`() {
        // 401/429/5xx 与这两个参数无关：误触发会把用户的温度设置静默清零
        assertFalse(shouldStripParams("HTTP 401: invalid temperature in header"))
        assertFalse(shouldStripParams("429 rate limit, temperature not the cause"))
        assertFalse(shouldStripParams("500 internal error: temperature service down"))
    }

    @Test
    fun `400 但未点名采样参数不触发降级`() {
        assertFalse(shouldStripParams("400: model not found"))
        assertFalse(shouldStripParams("400: messages too long"))
    }

    @Test
    fun `空错误信息不触发降级`() {
        assertFalse(shouldStripParams(null))
        assertFalse(shouldStripParams(""))
        assertFalse(shouldStripParams("   "))
    }

    @Test
    fun `400 判定不受前后数字干扰`() {
        // 「1400」「4000」不是 400；真实报文里常带 token 数、耗时等数字
        assertFalse(shouldStripParams("4000 tokens, temperature fine"))
        assertFalse(shouldStripParams("request id 1400 temperature"))
        assertTrue(shouldStripParams("HTTP 400 (temperature)"))
    }
}
