package com.mobileagent.net

import java.io.IOException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 敏感信息脱敏与通用请求快照机制测试（1.23.32 任务二）。
 *
 * 原则：快照结构本身即白名单——不存在承载正文/Key/Authorization 的字段；
 * 自由文本（errorDetail / endpoint）必须经过 [sanitizeTraceText]。
 */
class RequestTraceSanitizationTest {

    @Before
    fun setUp() {
        RequestTracer.clear()
    }

    // ---------- 错误分类 ----------

    @Test
    fun `错误分类覆盖 http 网络 预算 取消 未知`() {
        assertEquals("http_500", classifyRequestError(ApiHttpException(500, null, message = "boom")))
        assertEquals("http_429", classifyRequestError(ApiHttpException(429, 1000, message = "rate limited")))
        assertEquals("network", classifyRequestError(IOException("connection reset")))
        assertEquals("budget", classifyRequestError(IllegalArgumentException("本轮请求估算约 62479 tokens，超过模型输入预算 62464 tokens")))
        assertEquals("cancelled", classifyRequestError(java.util.concurrent.CancellationException("stop")))
        assertEquals("unknown", classifyRequestError(RuntimeException("whatever")))
    }

    // ---------- 脱敏 ----------

    @Test
    fun `sanitizeTraceText 剥除 key 与凭据形态`() {
        val raw = "Authorization: Bearer sk-abc123def456ghi789 failed with api_key=supersecret9876"
        val out = sanitizeTraceText(raw)!!
        assertFalse(out.contains("sk-abc123def456ghi789"))
        assertFalse(out.contains("supersecret9876"))
        assertFalse(out.contains("Bearer sk"))
        assertTrue(out.contains("<redacted-token>"))
        assertTrue(out.contains("<redacted-credential>"))
    }

    @Test
    fun `sanitizeTraceText 截断到 120 字符且空白归一`() {
        val out = sanitizeTraceText("x".repeat(500))!!
        assertTrue(out.length <= 120)
        assertEquals("a b c", sanitizeTraceText("a   b\n\tc"))
        assertNull(sanitizeTraceText(null))
        assertNull(sanitizeTraceText("   "))
    }

    @Test
    fun `sanitizeEndpoint 过滤端点中的凭据形态`() {
        assertEquals("/chat/completions", sanitizeEndpoint("/chat/completions"))
        val hostile = sanitizeEndpoint("/v1/chat?api_key=sk-verysecret000111")!!
        assertFalse(hostile.contains("sk-verysecret000111"))
        assertNull(sanitizeEndpoint(""))
        assertNull(sanitizeEndpoint(null))
    }

    @Test
    fun `渲染行不包含任何敏感形态`() {
        val record = RequestTraceRecord(
            requestId = "req-1",
            attempt = 0,
            modelIndex = 0,
            stage = "failed",
            // 敌意输入：模型名 / 端点 / 错误详情里都埋了 Key
            provider = "openai",
            endpoint = sanitizeEndpoint("/v1/chat?api_key=sk-hostile987654321"),
            model = "gpt-4o-mini",
            reasoningEffort = "high",
            thinking = true,
            temperature = 0.7,
            maxTokens = null,
            toolsPresent = true,
            toolCount = 2,
            stream = true,
            inputEstimateChars = 100,
            inputEstimateTokens = 33,
            retryCount = 1,
            userTemperature = 0.7,
            userThinkingLevel = "HIGH",
            userStream = true,
            finishReason = null,
            errorType = "network",
            errorDetail = sanitizeTraceText("connect to https://api.example.com failed, Authorization: Bearer sk-leaky0987654321")
        )
        val rendered = record.render()
        listOf("sk-hostile987654321", "sk-leaky0987654321", "Authorization", "Bearer ").forEach { secret ->
            assertFalse("渲染行泄露了 $secret", rendered.contains(secret))
        }
        assertTrue(rendered.contains("request_id=req-1"))
        assertTrue(rendered.contains("stage=failed"))
        assertTrue(rendered.contains("error_type=network"))
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test
    fun `快照字段就是白名单 不存在正文或凭据字段`() {
        val record = RequestTraceRecord.serializer().descriptor
        val names = (0 until record.elementsCount).map { record.getElementName(it) }.toSet()
        val expected = setOf(
            "requestId", "attempt", "modelIndex", "stage", "provider", "endpoint", "model",
            "reasoningEffort", "thinking", "temperature", "maxTokens", "toolsPresent", "toolCount",
            "stream", "inputEstimateChars", "inputEstimateTokens", "retryCount", "userTemperature",
            "userThinkingLevel", "userStream", "usagePromptTokens", "usageCompletionTokens",
            "usageCachedTokens", "finishReason", "errorType", "errorDetail", "durationMs", "atMs",
            // 1.23.34 动态预算观测：全部为数值/来源标签白名单字段，仍无正文与凭据字段。
            "contextWindowTokens", "windowSource", "outputReserveTokens", "budgetRemainingTokens",
            // 1.23.34 合并修复：预算分项/安全余量/来源摘要（数值与脱敏标签，渲染时再过凭据过滤）。
            "inputBudgetTokens", "safetyMarginTokens", "budgetSources", "budgetSummary",
            // 1.23.34 最终预算闭环修复：团队预留申请/批准/在途/结算/估算标记/释放与拒绝原因
            // （全部为数值或内部枚举标签，仍无正文与凭据字段）。
            "budgetRequestedTokens", "budgetGrantedTokens", "budgetInFlightTokens",
            "settledPromptTokens", "settledCompletionTokens", "usageEstimated",
            "reservationReleaseReason", "budgetDenialReason"
        )
        assertEquals(expected, names)
    }

    @Test
    fun `预算闭环观测字段渲染只含数值与内部标签`() {
        val record = RequestTraceRecord(
            requestId = "req-budget",
            attempt = 0,
            modelIndex = 0,
            stage = "settled",
            budgetRequestedTokens = 5_000,
            budgetGrantedTokens = 2_000,
            budgetInFlightTokens = 2_000,
            settledPromptTokens = 1_500,
            settledCompletionTokens = 300,
            usageEstimated = true,
            reservationReleaseReason = "request_failed",
            budgetDenialReason = "team_budget_exhausted"
        )
        val rendered = record.render()
        assertTrue(rendered.contains("budget_requested=5000"))
        assertTrue(rendered.contains("budget_granted=2000"))
        assertTrue(rendered.contains("budget_in_flight=2000"))
        assertTrue(rendered.contains("settled_prompt=1500"))
        assertTrue(rendered.contains("settled_completion=300"))
        assertTrue(rendered.contains("usage_estimated=true"))
        assertTrue(rendered.contains("reservation_release=request_failed"))
        assertTrue(rendered.contains("budget_denial=team_budget_exhausted"))
        // 敌意标签也要过脱敏：原因字段经 sanitizeTraceText，凭据形态不得入日志。
        val hostile = record.copy(
            reservationReleaseReason = "Authorization: Bearer sk-leaky0987654321",
            budgetDenialReason = "api_key=supersecret9876"
        ).render()
        assertFalse(hostile.contains("sk-leaky0987654321"))
        assertFalse(hostile.contains("supersecret9876"))
    }

    @Test
    fun `预算拒绝记录无需 built 底本即可落诊断`() {
        RequestTracer.recordBudgetBlocked("req-deny", "member_budget_exhausted", 4_200)
        val blocked = RequestTracer.recentTraces().single { it.requestId == "req-deny" }
        assertEquals("failed", blocked.stage)
        assertEquals("budget", blocked.errorType)
        assertEquals("member_budget_exhausted", blocked.budgetDenialReason)
        assertEquals(4_200, blocked.budgetRequestedTokens)
    }

    @Test
    fun `结算记录继承 built 底本并携带结算数值`() {
        RequestTracer.recordBuilt(sampleRecord("req-settle"))
        RequestTracer.recordCompleted("req-settle", WireUsage(100, 50), "stop", 10L)
        RequestTracer.recordSettled("req-settle", 120, 60, estimated = true, releaseReason = "request_failed")
        val settled = RequestTracer.recentTraces().last { it.requestId == "req-settle" && it.stage == "settled" }
        assertEquals(120, settled.settledPromptTokens)
        assertEquals(60, settled.settledCompletionTokens)
        assertEquals(true, settled.usageEstimated)
        assertEquals("request_failed", settled.reservationReleaseReason)
        assertEquals("gpt-4o-mini", settled.model)
    }

    // ---------- 阶段关联 ----------

    @Test
    fun `built 与 completed 通过 requestId 关联并携带 usage`() {
        RequestTracer.recordBuilt(sampleRecord("req-a", attempt = 0))
        RequestTracer.recordCompleted("req-a", WireUsage(promptTokens = 100, completionTokens = 50, promptCacheHitTokens = 20), "stop", 1234L)
        val traces = RequestTracer.recentTraces()
        val completed = traces.last { it.requestId == "req-a" && it.stage == "completed" }
        assertEquals("stop", completed.finishReason)
        assertEquals(100, completed.usagePromptTokens)
        assertEquals(50, completed.usageCompletionTokens)
        assertEquals(20, completed.usageCachedTokens)
        assertEquals(1234L, completed.durationMs)
        // 完成记录继承 built 阶段的最终生效参数
        assertEquals("gpt-4o-mini", completed.model)
        assertEquals(0.7, completed.temperature!!, 0.0)
    }

    @Test
    fun `重试链路产生 built failed built completed 序列`() {
        RequestTracer.recordBuilt(sampleRecord("req-b", attempt = 0))
        RequestTracer.recordFailed("req-b", "network", "reset")
        RequestTracer.recordBuilt(sampleRecord("req-b", attempt = 1))
        RequestTracer.recordCompleted("req-b", WireUsage(promptTokens = 10, completionTokens = 5), "stop", 100L)
        val chain = RequestTracer.recentTraces().filter { it.requestId == "req-b" }
        assertEquals(listOf("built", "failed", "built", "completed"), chain.map { it.stage })
        assertEquals(listOf(0, 0, 1, 1), chain.map { it.attempt })
        val failed = chain[1]
        assertEquals("network", failed.errorType)
        assertEquals("reset", failed.errorDetail)
    }

    @Test
    fun `环形缓冲只保留最近 64 条`() {
        repeat(80) { i -> RequestTracer.recordBuilt(sampleRecord("req-$i")) }
        assertEquals(64, RequestTracer.recentTraces().size)
        assertEquals("req-79", RequestTracer.recentTraces().last().requestId)
    }

    @Test
    fun `快照可 JSON 序列化用于版本对比`() {
        RequestTracer.recordBuilt(sampleRecord("req-json"))
        RequestTracer.recordCompleted("req-json", WireUsage(promptTokens = 1, completionTokens = 2), "stop", 5L)
        val json = Json { encodeDefaults = true }
        val text = json.encodeToString(RequestTraceRecord.serializer(), RequestTracer.recentTraces().last())
        assertTrue(text.contains("\"requestId\":\"req-json\""))
        assertFalse(text.contains("apiKey"))
    }

    private fun sampleRecord(id: String, attempt: Int = 0) = RequestTraceRecord(
        requestId = id,
        attempt = attempt,
        modelIndex = 0,
        stage = "built",
        provider = "openai",
        endpoint = "/chat/completions",
        model = "gpt-4o-mini",
        reasoningEffort = null,
        thinking = false,
        temperature = 0.7,
        maxTokens = null,
        toolsPresent = false,
        toolCount = 0,
        stream = true,
        inputEstimateChars = 100,
        inputEstimateTokens = 33,
        retryCount = attempt,
        userTemperature = 0.7,
        userThinkingLevel = "OFF",
        userStream = true
    )
}
