package com.mobileagent.audit

import com.mobileagent.agent.PrefixCacheWatcher
import com.mobileagent.agent.endsWithActionPlan
import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.net.ApiKeyPoolClient
import com.mobileagent.net.ApiKeyPoolManager
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.RequestTraceRecord
import com.mobileagent.net.RequestTracer
import com.mobileagent.net.WireUsage
import com.mobileagent.net.readBodyBounded
import com.mobileagent.net.sanitizeBudgetSummary
import com.mobileagent.net.sanitizeTraceText
import com.mobileagent.ui.chat.WATCHDOG_IDLE_TIMEOUT_MS
import com.mobileagent.ui.chat.isStale
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AuditRound2RegressionTest {

    @After
    fun tearDown() {
        RequestTracer.clear()
        RequestTracer.sink = null
    }

    @Test
    fun requestTracerLastBuiltIsBoundedAndPreservesRecentSettledChain() {
        RequestTracer.clear()
        val total = RequestTracer.LAST_BUILT_CAPACITY + 80
        repeat(total) { idx ->
            RequestTracer.recordBuilt(
                RequestTraceRecord(
                    requestId = "req-$idx",
                    attempt = 0,
                    modelIndex = 0,
                    stage = "built",
                    provider = "openai",
                    model = "gpt-test"
                )
            )
        }
        assertEquals(RequestTracer.LAST_BUILT_CAPACITY, RequestTracer.lastBuiltSizeForTest())

        val lastId = "req-${total - 1}"
        RequestTracer.recordCompleted(lastId, WireUsage(10, 5, 0), "stop", 42L)
        RequestTracer.recordSettled(lastId, 10, 5, estimated = false)
        val traces = RequestTracer.recentTraces().filter { it.requestId == lastId }
        assertTrue(traces.any { it.stage == "completed" })
        assertTrue(traces.any { it.stage == "settled" })
    }

    @Test
    fun requestTraceSanitizerRedactsCredentialsWithPrecompiledRegex() {
        val raw = "Authorization: Bearer secret_token_123456 sk-abcdef123456 api_key=my_secret_key"
        val clean = sanitizeTraceText(raw)
        assertNotNull(clean)
        assertFalse(clean!!.contains("secret_token_123456"))
        assertFalse(clean.contains("sk-abcdef123456"))
        assertFalse(clean.contains("my_secret_key"))

        val budget = sanitizeBudgetSummary("budget $raw")
        assertNotNull(budget)
        assertFalse(budget!!.contains("secret_token_123456"))
    }

    @Test
    fun prefixCacheWatcherBreakDiagnosticsAreBounded() {
        val total = PrefixCacheWatcher.MAX_BREAK_DIAGNOSTIC_SESSIONS + 50
        for (sid in 1L..total.toLong()) {
            PrefixCacheWatcher.recordBreakDiagnostic(sid, "break-$sid")
        }
        assertEquals(
            PrefixCacheWatcher.MAX_BREAK_DIAGNOSTIC_SESSIONS,
            PrefixCacheWatcher.breakDiagnosticCountForTest()
        )
        assertEquals("break-$total", PrefixCacheWatcher.breakDiagnosticFor(total.toLong()))
    }

    @Test
    fun apiKeyPoolClientDoesNotHoldMonitorLockDuringCooldownSleep() {
        var now = 1_000L
        val manager = ApiKeyPoolManager(clock = { now }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("k1", "K1", "sk-secret-1", priority = 0))
                )
            )
        }
        val leased = manager.acquire("openai", null)!!
        manager.reportFailure(leased, httpCode = 429, retryAfterMs = 200L)

        var lockHeldDuringSleep = true
        lateinit var client: ApiKeyPoolClient
        client = ApiKeyPoolClient(
            baseUrl = "https://example.invalid/v1",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            providerId = "openai",
            fallbackApiKey = "",
            poolManager = manager,
            delegateFactory = { secret ->
                object : OpenAiClient("https://example.invalid/v1", secret) {
                    override fun listModels(): List<String> = listOf("gpt-test")
                }
            },
            delayMs = { waitMs ->
                lockHeldDuringSleep = Thread.holdsLock(client)
                now += waitMs + 50L
            },
            waitRandom = { 0.5 }
        )

        val models = client.listModels()
        assertEquals(listOf("gpt-test"), models)
        assertFalse("acquireLease must release monitor lock before sleeping", lockHeldDuringSleep)
    }

    @Test
    fun readBodyBoundedRejectsOversizedResponse() {
        val req = Request.Builder().url("https://example.com/v1/videos").build()
        val bigResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("0123456789abcdef".toResponseBody("application/json".toMediaType()))
            .build()

        var threw = false
        try {
            readBodyBounded(bigResp, maxBytes = 8L)
        } catch (_: IOException) {
            threw = true
        } finally {
            bigResp.close()
        }
        assertTrue("Oversized body should throw IOException", threw)

        val smallResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("{\"ok\":true}".toResponseBody("application/json".toMediaType()))
            .build()
        smallResp.use {
            assertEquals("{\"ok\":true}", readBodyBounded(it, maxBytes = 64L))
        }
    }

    @Test
    fun extractedPoliciesPreserveBehavior() {
        assertTrue(endsWithActionPlan("接下来我会检查日志："))
        assertFalse(endsWithActionPlan("问题已修复完成。"))
        assertFalse(isStale(1_000L, 1_000L + WATCHDOG_IDLE_TIMEOUT_MS, WATCHDOG_IDLE_TIMEOUT_MS))
        assertTrue(isStale(1_000L, 1_000L + WATCHDOG_IDLE_TIMEOUT_MS + 1L, WATCHDOG_IDLE_TIMEOUT_MS))
    }
}
