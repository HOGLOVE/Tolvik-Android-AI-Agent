package com.mobileagent.net

import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.ProviderKeyPool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class ApiKeyPoolClientTest {
    private fun manager(): ApiKeyPoolManager = ApiKeyPoolManager(clock = { 1_000L }).apply {
        replacePool(
            ProviderKeyPool(
                providerId = "openai",
                entries = listOf(
                    ApiKeyEntry("a", "A", "secret-a", priority = 0),
                    ApiKeyEntry("b", "B", "secret-b", priority = 1)
                )
            )
        )
    }

    private class FakeClient(private val key: String) : OpenAiClient("https://example.invalid/v1", key) {
        override fun chat(request: ChatRequest): NonStreamResponse {
            if (key == "secret-a") throw ApiHttpException(401, null, message = "HTTP 401: bad key")
            return NonStreamResponse()
        }

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)

        override fun listModels(): List<String> {
            if (key == "secret-a") throw ApiHttpException(429, 12_000, message = "HTTP 429: rate limited")
            return listOf("model-from-b")
        }

        override fun embed(texts: List<String>, model: String): List<FloatArray> {
            if (key == "secret-a") throw ApiHttpException(401, null, message = "HTTP 401: bad key")
            return listOf(floatArrayOf(1f, 2f))
        }

        override fun transcribe(audio: File, model: String): String {
            if (key == "secret-a") throw ApiHttpException(403, null, message = "HTTP 403: forbidden")
            return "transcribed-by-b"
        }

        override fun generateImage(prompt: String, model: String, size: String, path: String): ByteArray {
            if (prompt == "download-fail" && key == "secret-a") {
                throw ApiHttpException(403, null, allowKeyRotation = false, message = "HTTP 403: image download denied")
            }
            if (key == "secret-a") throw ApiHttpException(429, 8_000, message = "HTTP 429: rate limited")
            return byteArrayOf(1, 2, 3)
        }
    }

    private fun client(manager: ApiKeyPoolManager) = ApiKeyPoolClient(
        providerId = "openai",
        baseUrl = "https://example.invalid/v1",
        fallbackApiKey = "legacy",
        apiPath = "/chat/completions",
        headers = emptyMap(),
        poolManager = manager,
        delegateFactory = ::FakeClient
    )


    @Test fun `connection test chat rotates away from invalid key`() {
        val manager = manager()
        client(manager).chat(
            ChatRequest(model = "test-model", messages = listOf(WireMessage("user", JsonPrimitive("ping"))))
        )
        assertTrue(manager.health("openai", "a").invalid)
        assertFalse(manager.health("openai", "b").invalid)
    }

    @Test fun `cancellable chat also rotates away from invalid key`() = runBlocking {
        val manager = manager()
        client(manager).chatCancellable(
            ChatRequest(model = "test-model", messages = listOf(WireMessage("user", JsonPrimitive("ping"))))
        )
        assertTrue(manager.health("openai", "a").invalid)
        assertFalse(manager.health("openai", "b").invalid)
    }

    @Test fun `pinned client reacquires another key after concurrent run invalidates its key`() {
        val manager = manager()
        val usedKeys = mutableListOf<String>()
        val request = ChatRequest(
            model = "test-model",
            messages = listOf(WireMessage("user", JsonPrimitive("ping")))
        )
        val pooled = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        usedKeys += key
                        return NonStreamResponse()
                    }

                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
                }
            }
        )

        // 本 run 先固定到 a 并成功。
        pooled.chat(request)
        assertEquals(listOf("secret-a"), usedKeys)

        // 另一个并发 run 在同一供应商池里把 a 标记为 401；b 仍健康。
        val competingLease = manager.acquireSpecific("openai", "a")!!
        assertTrue(manager.reportFailure(competingLease, 401))
        assertEquals(1, manager.availableCount("openai"))

        // 原 client 的 pinnedKey 已失效，必须在下一个请求边界改租 b，而不是误报池为空。
        pooled.chat(request)
        assertEquals(listOf("secret-a", "secret-b"), usedKeys)
    }

    @Test fun `401 key is not permanently excluded and can be leased again after cooldown`() {
        // 401 只做有限冷却，不再永久失效：pool manager 层验证冷却到期后重新可选。
        val clockHolder = longArrayOf(1_000L)
        val manager = ApiKeyPoolManager(clock = { clockHolder[0] }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("a", "A", "secret-a"))
                )
            )
        }
        val first = manager.acquire("openai")!!
        manager.reportFailure(first, 401)
        assertFalse("401 key must stay in the pool, not be permanently dropped", manager.health("openai", "a").cooldownUntilEpochMs == Long.MAX_VALUE)
        assertNull(manager.acquire("openai"))
        // 单 Key 池首次 401 只冷却 30 秒。
        clockHolder[0] += 30_000L + 1
        assertEquals("a", manager.acquire("openai")?.keyId)
    }

    @Test fun `single key pool retries once after 401 instead of failing immediately`() {
        // ④ 单 Key 池首次 401 会穿透短冷却强制重试一次：delegate 必须被调用两次，第二次成功即返回。
        val clockHolder = longArrayOf(1_000L)
        val manager = ApiKeyPoolManager(clock = { clockHolder[0] }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        var calls = 0
        val pooled = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        calls += 1
                        // 第一次 401，第二次（穿透冷却的强制重试）成功。
                        if (calls == 1) throw ApiHttpException(401, null, message = "HTTP 401: bad key")
                        return NonStreamResponse()
                    }

                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
                }
            }
        )

        pooled.chat(ChatRequest(model = "test-model", messages = listOf(WireMessage("user", JsonPrimitive("ping")))))
        assertEquals(2, calls)
        // 重试成功后健康状态被清空，Key 立即可用。
        assertEquals(0, manager.health("openai", "only").consecutiveFailures)
        assertEquals(0L, manager.health("openai", "only").cooldownUntilEpochMs)
        assertEquals(1, manager.availableCount("openai"))
    }

    @Test fun `single key pool gives up after the forced retry also fails`() {
        // 强制重试只允许一次：两次 401 后必须抛出，不能死循环。
        val clockHolder = longArrayOf(1_000L)
        val manager = ApiKeyPoolManager(clock = { clockHolder[0] }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        var calls = 0
        val pooled = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        calls += 1
                        throw ApiHttpException(401, null, message = "HTTP 401: bad key")
                    }

                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
                }
            }
        )

        val error = runCatching {
            pooled.chat(ChatRequest(model = "test-model", messages = listOf(WireMessage("user", JsonPrimitive("ping")))))
        }.exceptionOrNull()
        assertTrue("expected 401 to surface", error is ApiHttpException)
        assertEquals("must stop after one forced retry", 2, calls)
    }

    @Test fun `auxiliary failure on a single key pool does not loop forever`() {
        // 旁路接口失败不再冷却 Key：轮换判断必须排除刚失败的 Key，否则单 Key 池会死循环。
        val manager = ApiKeyPoolManager(clock = { 1_000L }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        var calls = 0
        val pooled = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun listModels(): List<String> {
                        calls += 1
                        throw ApiHttpException(403, null, message = "HTTP 403: forbidden")
                    }
                }
            }
        )

        val error = runCatching { pooled.listModels() }.exceptionOrNull()
        assertTrue("expected 403 to surface", error is ApiHttpException)
        assertEquals("single key pool must not retry the same key", 1, calls)
        // 主对话健康状态不受影响。
        assertEquals(0, manager.health("openai", "only").consecutiveFailures)
        assertEquals(0L, manager.health("openai", "only").cooldownUntilEpochMs)
        assertFalse(manager.health("openai", "only").invalid)
    }

    @Test fun `model listing rotates on 429 without touching key health`() {
        val manager = manager()
        assertEquals(listOf("model-from-b"), client(manager).listModels())
        // 旁路接口失败与主对话健康解耦：只记 lastErrorCode，不冷却、不置 invalid。
        assertEquals(0L, manager.health("openai", "a").cooldownUntilEpochMs)
        assertEquals(429, manager.health("openai", "a").lastErrorCode)
        assertFalse(manager.health("openai", "a").invalid)
        assertEquals(0, manager.health("openai", "b").consecutiveFailures)
        assertEquals(2, manager.availableCount("openai"))
    }

    @Test fun `embedding rotates away from rejected key without poisoning it`() {
        val manager = manager()
        assertEquals(2, client(manager).embed(listOf("hello"), "embed").single().size)
        assertEquals(401, manager.health("openai", "a").lastErrorCode)
        assertFalse(manager.health("openai", "a").invalid)
        assertEquals(0, manager.health("openai", "a").consecutiveFailures)
        assertEquals(2, manager.availableCount("openai"))
        assertFalse(manager.health("openai", "b").invalid)
    }

    @Test fun `transcription rotates away from forbidden key without poisoning it`() {
        val manager = manager()
        assertEquals("transcribed-by-b", client(manager).transcribe(File("unused-audio"), "whisper"))
        // 转写端点的 403 通常是「未开通该模型」，不能因此判定整把 Key 鉴权失败。
        assertEquals(403, manager.health("openai", "a").lastErrorCode)
        assertFalse(manager.health("openai", "a").invalid)
        assertEquals(2, manager.availableCount("openai"))
    }

    @Test fun `image generation rotates on explicit rate limit without cooling key`() {
        val manager = manager()
        assertEquals(listOf<Byte>(1, 2, 3), client(manager).generateImage("a cat", "image", "1024x1024").toList())
        assertEquals(429, manager.health("openai", "a").lastErrorCode)
        assertEquals(0L, manager.health("openai", "a").cooldownUntilEpochMs)
        assertEquals(2, manager.availableCount("openai"))
    }


    @Test fun `image download failure does not poison provider key`() {
        val manager = manager()
        runCatching { client(manager).generateImage("download-fail", "image", "1024x1024") }
            .onSuccess { error("expected download failure") }
        assertFalse(manager.health("openai", "a").invalid)
        assertEquals(2, manager.availableCount("openai"))
    }

    @Test fun `Retry-After supports seconds and HTTP date`() {
        assertEquals(2_000L, parseRetryAfterMillis("2", nowEpochMs = 0L))
        assertEquals(5_000L, parseRetryAfterMillis("Thu, 01 Jan 1970 00:00:05 GMT", nowEpochMs = 0L))
        assertEquals(0L, parseRetryAfterMillis("Thu, 01 Jan 1970 00:00:05 GMT", nowEpochMs = 6_000L))
        assertEquals(null, parseRetryAfterMillis("not-a-date", nowEpochMs = 0L))
        assertEquals(Long.MAX_VALUE, parseRetryAfterMillis(Long.MAX_VALUE.toString(), nowEpochMs = 0L))
    }

    @Test fun `transient 429 waits briefly and succeeds on next request`() {
        // 短等待重取发生在两次请求之间：第一次 429 把单 Key 冷却 2s，第二次请求发现
        // minRemaining=2000∈(0,5000]，虚拟时间推进 2s 后冷却结束，重取成功。
        val clockHolder = longArrayOf(1_000L)
        val manager = ApiKeyPoolManager(clock = { clockHolder[0] }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        var calls = 0
        val pooled = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        calls += 1
                        if (calls == 1) throw ApiHttpException(429, 2_000L, message = "HTTP 429: rate limited")
                        return NonStreamResponse()
                    }

                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
                }
            },
            delayMs = { clockHolder[0] += it },
            waitRandom = { 0.5 }
        )
        val request = ChatRequest(model = "test-model", messages = listOf(WireMessage("user", JsonPrimitive("ping"))))
        val firstError = runCatching { pooled.chat(request) }.exceptionOrNull()
        assertTrue("first 429 must surface to caller", firstError is ApiHttpException)
        assertEquals(1_000L, clockHolder[0])
        // 第二次调用：acquireLease 内短等待后重取，第二次 chat 成功。
        pooled.chat(request)
        assertEquals(2, calls)
        assertEquals(3_000L, clockHolder[0])
    }

    @Test fun `long cooldown does not wait and error reports remaining seconds`() {
        // 冷却 120s > 5s：不等待，直接抛 IOException，文案带剩余秒数。
        val clockHolder = longArrayOf(1_000L)
        val manager = ApiKeyPoolManager(clock = { clockHolder[0] }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        var calls = 0
        var delayed = false
        val pooled = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        calls += 1
                        if (calls == 1) throw ApiHttpException(429, 120_000L, message = "HTTP 429: rate limited")
                        return NonStreamResponse()
                    }

                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
                }
            },
            delayMs = { delayed = true; clockHolder[0] += it },
            waitRandom = { 0.5 }
        )
        val request = ChatRequest(model = "test-model", messages = listOf(WireMessage("user", JsonPrimitive("ping"))))
        runCatching { pooled.chat(request) }
        val error = runCatching { pooled.chat(request) }.exceptionOrNull()
        assertTrue("second request must surface IOException for long cooldown", error is IOException)
        assertTrue("error must mention remaining seconds", error!!.message.orEmpty().contains("秒"))
        assertTrue("error must mention the wait duration", error.message.orEmpty().contains("120"))
        assertFalse("long cooldown must not trigger any delay", delayed)
        assertEquals(1_000L, clockHolder[0])
        assertEquals(1, calls)
    }

    @Test fun `Retry-After seconds and HTTP date set cooldown deadline through manager`() {
        // 端到端补测：parseRetryAfterMillis 的结果直接喂给 reportFailure，冷却截止时间是绝对时间戳。
        val m = ApiKeyPoolManager(clock = { 1_000L }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        val lease = m.acquire("openai")!!
        m.reportFailure(lease, 429, retryAfterMs = parseRetryAfterMillis("3", nowEpochMs = 1_000L))
        assertEquals(4_000L, m.health("openai", "only").cooldownUntilEpochMs)

        val m2 = ApiKeyPoolManager(clock = { 1_000L }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        val lease2 = m2.acquire("openai")!!
        m2.reportFailure(
            lease2, 429,
            retryAfterMs = parseRetryAfterMillis("Thu, 01 Jan 1970 00:00:05 GMT", nowEpochMs = 1_000L)
        )
        assertEquals(5_000L, m2.health("openai", "only").cooldownUntilEpochMs)
    }

    @Test fun `single cooled key with 429 bypass does not loop forever and throws after one wait-reacquire`() {
        // 历史 bug 真实形态：单 Key 池的主对话 429 把唯一 Key 冷却 2s，
        // 随后旁路 429 不冷却 Key（AUXILIARY 不动 cooldown），availableCount 不因此恢复。
        // acquireLease 只能短等待重取一次；重取仍冷却即须抛 IOException，不得无限重试。
        val clockHolder = longArrayOf(1_000L)
        val manager = ApiKeyPoolManager(clock = { clockHolder[0] }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        var delegateCalls = 0
        var delays = 0
        val pooled = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        delegateCalls += 1
                        throw ApiHttpException(429, 2_000L, message = "HTTP 429: rate limited")
                    }

                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)

                    override fun listModels(): List<String> {
                        delegateCalls += 1
                        throw ApiHttpException(429, 2_000L, message = "HTTP 429: rate limited")
                    }
                }
            },
            delayMs = { delays += 1; clockHolder[0] += it },
            waitRandom = { 0.0 } // jitter=0.8：2000ms * 0.8 = 1600ms，重取时冷却尚未结束
        )
        val request = ChatRequest(model = "test-model", messages = listOf(WireMessage("user", JsonPrimitive("ping"))))

        // 主对话先触发 429，把唯一 Key 冷却到 now+2000=3000。
        assertTrue(runCatching { pooled.chat(request) }.exceptionOrNull() is ApiHttpException)
        assertEquals(3_000L, manager.health("openai", "only").cooldownUntilEpochMs)

        // 旁路 429 走 withKeyLease：短等待重取一次后仍冷却，必须抛 IOException 而不是死循环。
        val error = runCatching { pooled.listModels() }.exceptionOrNull()
        assertTrue("cooled single key must surface IOException", error is IOException)
        assertEquals("wait-reacquire must happen exactly once", 1, delays)
        // 主对话 429 不触发 forcedRetry（仅 401 触发），旁路 listModels() 在 acquireLease 阶段就抛，delegate 只被主对话调用一次。
        assertEquals("delegate must not be retried infinitely", 1, delegateCalls)
        // 旁路 429 不冷却 Key：cooldown 未被旁路改写，仍是最初主对话设定的 3000。
        assertEquals(3_000L, manager.health("openai", "only").cooldownUntilEpochMs)
    }

    @Test fun `wait-reacquire happens at most once before giving up`() {
        // 与第 1 条同路径：单 Key 池 + 主对话 429 冷却唯一 Key + 旁路 429 不冷却。
        // 本条显式锁定「等待重取至多一次」：delayMs 恰好一次；acquire 重取恰好一次即放弃。
        // ApiKeyPoolManager 是 final 类、acquire 非 open，无法 spy；不改生产代码时唯一计数点是注入的 clock。
        // acquireLease 内每次 acquire / 冷却检查都会经 clock，故用旁路阶段 clock 调用总数锁定调用图。
        val clockHolder = longArrayOf(1_000L)
        var clockCalls = 0
        val countingClock: () -> Long = { clockCalls += 1; clockHolder[0] }
        val manager = ApiKeyPoolManager(clock = countingClock).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        var delegateCalls = 0
        var delays = 0
        val clockCallsAtEachWait = mutableListOf<Int>()
        val pooled = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        delegateCalls += 1
                        throw ApiHttpException(429, 2_000L, message = "HTTP 429: rate limited")
                    }

                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)

                    override fun listModels(): List<String> {
                        delegateCalls += 1
                        throw ApiHttpException(429, 2_000L, message = "HTTP 429: rate limited")
                    }
                }
            },
            delayMs = { delays += 1; clockCallsAtEachWait += clockCalls; clockHolder[0] += it },
            waitRandom = { 0.0 }
        )
        val request = ChatRequest(model = "test-model", messages = listOf(WireMessage("user", JsonPrimitive("ping"))))

        // 主对话先触发 429，把唯一 Key 冷却到 now+2000=3000。
        assertTrue(runCatching { pooled.chat(request) }.exceptionOrNull() is ApiHttpException)

        // 只观测旁路这一次调用：清零计数基线。
        clockCalls = 0
        clockCallsAtEachWait.clear()
        val delegateBeforeBypass = delegateCalls

        val error = runCatching { pooled.listModels() }.exceptionOrNull()
        assertTrue("cooled single key must surface IOException", error is IOException)

        // 显式断言一：等待（delayMs）恰好发生一次。
        assertEquals("wait must be issued exactly once", 1, delays)
        // 每次等待触发时，acquireLease 内 clock 已被调用 3 次：
        // acquireSpecific(1) + acquire 初次(1) + getMinCooldownRemainingMs(1)。
        // 只记录到一个等待点 → 重取路径只走一次，没有第二次循环。
        assertEquals("only one wait-reacquire pass", listOf(3), clockCallsAtEachWait)
        // 不锁 clock 总数：错误文案构造会再调 availabilityBreakdown / getMinCooldownRemainingMs，
        // 总数耦合实现细节；‘重取至多一次’由 delays==1 与等待点=[3] 直接锁定。
        // 旁路在 acquireLease 阶段就抛，delegate 不应被旁路触达。
        assertEquals("bypass must not reach delegate", delegateBeforeBypass, delegateCalls)
    }

    private data class WindowObservation(
        val delayCalls: Int,
        val succeeded: Boolean,
        val minRemainingObserved: Long
    )

    // 用可控 clock 快照精确设定 getMinCooldownRemainingMs 的返回剩余值：
    // 先以 base=1000 取得 lease 并按 429 写入 cooldownUntilEpochMs=deadline，
    // 再把 clock 调到 now=deadline-N，使 minRemaining=N。全程不碰生产代码。
    private fun observeCooldownWindow(deadline: Long, now: Long): WindowObservation {
        val clockHolder = longArrayOf(1_000L)
        val manager = ApiKeyPoolManager(clock = { clockHolder[0] }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        val lease = manager.acquire("openai")!!
        // reportFailure 会把 retryAfterMs coerceAtLeast(1000)；deadline 固定 10000 满足该下限。
        manager.reportFailure(lease, 429, retryAfterMs = deadline - 1_000L)
        check(manager.health("openai", "only").cooldownUntilEpochMs == deadline)

        clockHolder[0] = now
        val minRemaining = manager.getMinCooldownRemainingMs("openai")

        var delayCalls = 0
        val pooled = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse = NonStreamResponse()
                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
                    override fun listModels(): List<String> = listOf("model-from-only")
                }
            },
            delayMs = { delayCalls += 1; clockHolder[0] += it },
            waitRandom = { 0.0 } // jitter=0.8
        )
        val succeeded = runCatching { pooled.listModels() }.isSuccess
        return WindowObservation(delayCalls, succeeded, minRemaining)
    }

    @Test fun `short cooldown wait window covers boundaries correctly`() {
        val deadline = 10_000L
        // 核心只断言「是否等待」(delayMs 次数) 与结果，不断言等待毫秒数（jitter+coerce 会变）。

        // 边界 1ms：落在 1..5000 窗口内 → 等待一次；虚拟钟推进 1ms 后冷却结束，重取成功。
        val at1 = observeCooldownWindow(deadline, deadline - 1L)
        assertEquals("边界 1: minRemaining 应为 1", 1L, at1.minRemainingObserved)
        assertEquals("边界 1: 窗口内应等待一次", 1, at1.delayCalls)
        assertTrue("边界 1: 等待重取后成功", at1.succeeded)

        // 边界 5000ms：窗口上界，仍在窗口内 → 等待一次；
        // jitter=0.8 使虚拟钟只推进 4000ms（未到 deadline），重取仍冷却 → 抛 IOException。
        val at5000 = observeCooldownWindow(deadline, deadline - 5_000L)
        assertEquals("边界 5000: minRemaining 应为 5000", 5_000L, at5000.minRemainingObserved)
        assertEquals("边界 5000: 窗口内应等待一次", 1, at5000.delayCalls)
        assertFalse("边界 5000: 等待一次后重取仍冷却，应抛错", at5000.succeeded)

        // 边界 5001ms：超出窗口上界 → 不等待；未标记 override，直接抛 IOException。
        val at5001 = observeCooldownWindow(deadline, deadline - 5_001L)
        assertEquals("边界 5001: minRemaining 应为 5001", 5_001L, at5001.minRemainingObserved)
        assertEquals("边界 5001: 窗口外不等待", 0, at5001.delayCalls)
        assertFalse("边界 5001: 不等待直接抛错", at5001.succeeded)

        // 边界 0ms：getMinCooldownRemainingMs 对 remaining<=0 过滤为 0；
        // 此 deadline==now，Key 已可用，acquire 直接成功，不进入等待分支。
        val at0 = observeCooldownWindow(deadline, deadline)
        assertEquals("边界 0: minRemaining 应为 0", 0L, at0.minRemainingObserved)
        assertEquals("边界 0: 窗口外不等待", 0, at0.delayCalls)
        assertTrue("边界 0: 冷却已结束，acquire 直接成功", at0.succeeded)

        // 边界负值：源码 remaining.takeIf { it > 0L } 使 getMinCooldownRemainingMs 不可能返回负值，
        // 无法自然构造「Key 不可用但剩余为负」的状态；用 deadline<now（冷却已过期）构造，
        // 结果与 0ms 完全同一分支（归 0、不等待、acquire 成功）。这是等价验证，不硬造不存在的状态。
        val atNegative = observeCooldownWindow(deadline, deadline + 1L)
        assertEquals("负值边界: 剩余被过滤归 0（不可能为负）", 0L, atNegative.minRemainingObserved)
        assertEquals("负值边界: 窗口外不等待", 0, atNegative.delayCalls)
        assertTrue("负值边界: 与 0 同一分支，Key 可用直接成功", atNegative.succeeded)
    }

    @Test fun `single non-cooled key and multi-key pool serve requests normally`() {
        // 锁定行为：健康池的正常路径——单 Key 池首次请求直接成功、用到该 Key 且不被判失效/冷却；
        // 多 Key 池请求成功且用到健康 Key。与「冷却后恢复」「并发失效后轮换」是不同入口。
        val request = ChatRequest(model = "test-model", messages = listOf(WireMessage("user", JsonPrimitive("ping"))))

        // 场景一：单 Key 池，Key 从未冷却。
        val singleManager = ApiKeyPoolManager(clock = { 1_000L }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(ApiKeyEntry("only", "Only", "secret-only"))
                )
            )
        }
        val singleUsed = mutableListOf<String>()
        val singleClient = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = singleManager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        singleUsed += key
                        return NonStreamResponse()
                    }
                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
                }
            }
        )
        singleClient.chat(request)
        assertEquals("单 Key 池正常路径应直接用到该 Key", listOf("secret-only"), singleUsed)
        assertEquals("正常成功后不应有失效计数", 0, singleManager.health("openai", "only").consecutiveFailures)
        assertEquals("正常成功后不应有冷却", 0L, singleManager.health("openai", "only").cooldownUntilEpochMs)

        // 场景二：多 Key 池，健康 Key 直接服务。
        val multiManager = manager() // a=secret-a, b=secret-b；a 在无失败时为健康。
        val multiUsed = mutableListOf<String>()
        val multiClient = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = multiManager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        multiUsed += key
                        return NonStreamResponse()
                    }
                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
                }
            }
        )
        multiClient.chat(request)
        assertEquals("多 Key 池正常路径应用到一把健康 Key", 1, multiUsed.size)
        assertTrue("多 Key 池不应误判失效", multiUsed.first() in listOf("secret-a", "secret-b"))
    }
}
