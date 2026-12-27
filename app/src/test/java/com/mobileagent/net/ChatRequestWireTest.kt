package com.mobileagent.net

import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.20.2 修复的完整链路：策略判定（ChatParamPolicy）→ 请求体序列化（ChatRequest）。
 *
 * 单测 [ChatParamPolicyTest] 只证明「Kimi K3 应省略 temperature」，本类补上后半段：
 * 传 null 后请求体里真的没有 `temperature` 键。少了这一环，一旦序列化配置被改回
 * `explicitNulls = true`，字段会以 `"temperature": null` 发出去，Kimi K3 依旧 400，
 * 而策略单测全绿 —— 属于典型的「测了半条链路」漏网。
 *
 * ⚠️ 这里的 Json 配置必须与 [OpenAiClient] 的默认 json 保持一致
 * （ignoreUnknownKeys = true / encodeDefaults = true / explicitNulls = false）。
 */
class ChatRequestWireTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private fun body(model: String, temperature: Double?, reasoningEffort: String?): String =
        json.encodeToString(
            ChatRequest.serializer(),
            ChatRequest(
                model = model,
                messages = emptyList(),
                temperature = temperature,
                reasoningEffort = reasoningEffort
            )
        )

    @Test
    fun `temperature 为 null 时请求体不含该键`() {
        val raw = body("kimi-k3", temperature = null, reasoningEffort = null)
        assertFalse("null 被显式序列化成字段了：$raw", raw.contains("temperature"))
    }

    @Test
    fun `DeepSeek Flash OFF 使用 none 明确关闭思考`() {
        val raw = body("deepseek-flash", temperature = 0.7, reasoningEffort = reasoningEffortFor("deepseek-flash", "none"))
        assertTrue(raw, raw.contains("\"reasoning_effort\":\"none\""))
    }

    @Test
    fun `普通模型的 temperature 照常发送`() {
        val raw = body("deepseek-chat", temperature = 0.7, reasoningEffort = null)
        assertTrue(raw, raw.contains("\"temperature\":0.7"))
    }

    @Test
    fun `kimi_k3 完整请求体：无 temperature、reasoning_effort 为 high`() {
        // 复刻 AgentRunner 的取值方式：先过策略，再进请求
        val model = "kimi-k3"
        val temp = if (supportsTemperature(model)) 0.7 else null
        val effort = reasoningEffortFor(model, "medium")
        val raw = body(model, temp, effort)

        assertFalse(raw, raw.contains("temperature"))
        assertTrue(raw, raw.contains("\"reasoning_effort\":\"high\""))
    }

    /**
     * 反应式降级（1.21.7）：服务端以 400 点名拒绝采样参数后，本轮 `stripParams` 置位，
     * 请求体必须同时不含这两个键 —— 只去掉 temperature 而留着 reasoning_effort，服务端仍会 400。
     * 取值表达式与 [AgentRunner] 重发前的那一处保持一致（!stripParams && supportsTemperature）。
     */
    @Test
    fun `stripParams 置位后非锁参模型也不发这两个字段`() {
        val model = "deepseek-chat"
        val stripParams = true
        val raw = body(
            model,
            temperature = if (!stripParams && supportsTemperature(model)) 0.7 else null,
            reasoningEffort = if (stripParams) null else reasoningEffortFor(model, "medium")
        )
        assertFalse(raw, raw.contains("temperature"))
        assertFalse(raw, raw.contains("reasoning_effort"))
    }

    @Test
    fun `stripParams 未置位时两个字段照常发送`() {
        // 降级只在被拒后触发，不能顺手把普通模型的参数也省掉
        val model = "deepseek-chat"
        val stripParams = false
        val raw = body(
            model,
            temperature = if (!stripParams && supportsTemperature(model)) 0.7 else null,
            reasoningEffort = if (stripParams) null else reasoningEffortFor(model, "medium")
        )
        assertTrue(raw, raw.contains("\"temperature\":0.7"))
        assertTrue(raw, raw.contains("\"reasoning_effort\":\"medium\""))
    }
}
