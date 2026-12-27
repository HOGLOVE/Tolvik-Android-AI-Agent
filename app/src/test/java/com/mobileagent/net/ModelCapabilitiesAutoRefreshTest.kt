package com.mobileagent.net

import com.mobileagent.model.AppSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ModelCapabilitiesAutoRefreshTest {
    private fun settings(
        model: String = "model-a",
        providerId: String = "openai",
        extraHeaders: String = ""
    ) = AppSettings(
        baseUrl = "https://provider.example/v1",
        apiKey = "test-secret",
        apiPath = "/v1/chat/completions",
        extraHeaders = extraHeaders,
        providerId = providerId,
        model = model
    )

    private fun fakeClient(onList: () -> List<ModelInfo>): OpenAiClient =
        object : OpenAiClient("https://provider.example/v1", "test-secret") {
            override fun listModelInfo(): List<ModelInfo> = onList()
        }

    @Test
    fun `first model use schedules one async refresh and caches metadata for later requests`() = runTest {
        ModelCapabilitiesCache.clear()
        var now = 1_000L
        var calls = 0
        val candidate = settings()
        val refresher = ModelCapabilitiesAutoRefresher(backgroundScope, { now }, retryCooldownMs = 10_000L)

        val scheduled = refresher.schedule(listOf(candidate, candidate.copy(model = "model-b"))) {
            fakeClient {
                calls++
                listOf(
                    ModelInfo(id = "model-a", contextWindow = 128_000, maxOutputTokens = 16_000),
                    ModelInfo(id = "model-b", contextWindow = 64_000)
                )
            }
        }
        assertEquals(1, scheduled)
        // Scheduling is non-blocking and the in-flight endpoint cannot be scheduled twice.
        assertEquals(0, refresher.schedule(listOf(candidate)) { error("duplicate fetch") })

        runCurrent()
        assertEquals(1, calls)
        val scope = ModelCapabilitiesCache.scope(
            candidate.apiPath, candidate.apiKey, candidate.extraHeaders, candidate.providerId
        )
        assertEquals(128_000, ModelCapabilitiesCache.get(candidate.baseUrl, "model-a", scope = scope)?.contextWindowTokens)
        assertEquals(64_000, ModelCapabilitiesCache.get(candidate.baseUrl, "model-b", scope = scope)?.contextWindowTokens)
        assertEquals(0, refresher.schedule(listOf(candidate)) { error("fresh metadata should not refetch") })
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `automatic merge preserves existing capability fields when proxy returns id only`() {
        ModelCapabilitiesCache.clear()
        val candidate = settings()
        val scope = ModelCapabilitiesCache.scope(
            candidate.apiPath, candidate.apiKey, candidate.extraHeaders, candidate.providerId
        )
        ModelCapabilitiesCache.put(
            candidate.baseUrl,
            listOf(ModelInfo(id = "model-a", contextWindow = 128_000, maxOutputTokens = 16_000)),
            scope = scope
        )

        ModelCapabilitiesCache.merge(candidate.baseUrl, listOf(ModelInfo(id = "model-a")), scope = scope)
        val cached = ModelCapabilitiesCache.get(candidate.baseUrl, "model-a", scope = scope)
        assertEquals(128_000, cached?.contextWindowTokens)
        assertEquals(16_000, cached?.maxOutputTokens)
        assertTrue(ModelCapabilitiesCache.hasUsefulCapabilities(candidate.baseUrl, "model-a", scope = scope))
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `partial cached output metadata still schedules context window refresh`() = runTest {
        ModelCapabilitiesCache.clear()
        val candidate = settings()
        val scope = ModelCapabilitiesCache.scope(
            candidate.apiPath, candidate.apiKey, candidate.extraHeaders, candidate.providerId
        )
        ModelCapabilitiesCache.put(
            candidate.baseUrl,
            listOf(ModelInfo(id = candidate.model, maxOutputTokens = 16_000)),
            scope = scope
        )
        var calls = 0
        val refresher = ModelCapabilitiesAutoRefresher(backgroundScope)
        assertEquals(1, refresher.schedule(listOf(candidate)) {
            fakeClient {
                calls++
                listOf(ModelInfo(id = candidate.model, contextWindow = 128_000))
            }
        })
        runCurrent()
        assertEquals(1, calls)
        val cached = ModelCapabilitiesCache.get(candidate.baseUrl, candidate.model, scope = scope)
        assertEquals(128_000, cached?.contextWindowTokens)
        assertEquals(16_000, cached?.maxOutputTokens)
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `failed metadata lookup is cooled down and can retry after cooldown`() = runTest {
        var now = 5_000L
        var calls = 0
        val candidate = settings()
        val cooldown = 10_000L
        val refresher = ModelCapabilitiesAutoRefresher(backgroundScope, { now }, cooldown)
        val failingFactory: (AppSettings) -> OpenAiClient = {
            fakeClient {
                calls++
                throw IOException("offline")
            }
        }

        assertEquals(1, refresher.schedule(listOf(candidate), failingFactory))
        runCurrent()
        assertEquals(1, calls)
        assertEquals(0, refresher.schedule(listOf(candidate), failingFactory))

        now += cooldown
        assertEquals(1, refresher.schedule(listOf(candidate), failingFactory))
        runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun `models with no metadata trigger a 24h empty-metadata cooldown`() = runTest {
        ModelCapabilitiesCache.clear()
        var now = 1_000L
        var calls = 0
        val candidate = settings()
        val shortRetry = 10_000L
        val refresher = ModelCapabilitiesAutoRefresher(backgroundScope, { now }, shortRetry)
        // 返回模型但没有任何能力元数据 → enriched == 0。
        val noMetadataFactory: (AppSettings) -> OpenAiClient = {
            fakeClient {
                calls++
                listOf(ModelInfo(id = candidate.model))
            }
        }

        assertEquals(1, refresher.schedule(listOf(candidate), noMetadataFactory))
        runCurrent()
        assertEquals(1, calls)

        // 越过普通 retryCooldown 但仍远小于 24 小时：应被空元数据退避继续拦截。
        now += shortRetry + 1
        assertEquals(0, refresher.schedule(listOf(candidate), noMetadataFactory))
        assertEquals(1, calls)

        // 24 小时退避到期后才允许重新探测。
        now += 24L * 60L * 60L * 1000L
        assertEquals(1, refresher.schedule(listOf(candidate), noMetadataFactory))
        runCurrent()
        assertEquals(2, calls)
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `plugin providers are excluded from HTTP capability refresh`() = runTest {
        ModelCapabilitiesCache.clear()
        val candidate = settings(providerId = "plugin:sample")
        val scope = ModelCapabilitiesCache.scope(
            candidate.apiPath, candidate.apiKey, candidate.extraHeaders, candidate.providerId
        )
        val refresher = ModelCapabilitiesAutoRefresher(backgroundScope)
        assertEquals(0, refresher.schedule(listOf(candidate)) { error("plugin must not use HTTP client") })
        assertFalse(ModelCapabilitiesCache.hasUsefulCapabilities(candidate.baseUrl, candidate.model, scope = scope))
        ModelCapabilitiesCache.clear()
    }

    @Test
    fun `cache scope isolates provider identity and custom authorization headers`() {
        val base = ModelCapabilitiesCache.scope("/v1", "secret", "X-Org: alpha", "openai")
        val differentHeader = ModelCapabilitiesCache.scope("/v1", "secret", "X-Org: beta", "openai")
        val differentProvider = ModelCapabilitiesCache.scope("/v1", "secret", "X-Org: alpha", "custom")
        assertTrue(base != differentHeader)
        assertTrue(base != differentProvider)
        assertNull(base.takeIf { it.contains("secret") })
    }
}
