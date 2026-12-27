package com.mobileagent.net

import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.KeyPoolStrategy
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.model.StoredApiKeyHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiKeyPoolManagerTest {
    private class FakeClock(var now: Long = 1_000L) { fun read() = now }

    private fun pool(strategy: KeyPoolStrategy = KeyPoolStrategy.ROUND_ROBIN) = ProviderKeyPool(
        providerId = "openai",
        strategy = strategy,
        entries = listOf(
            ApiKeyEntry("a", "A", "secret-a", priority = 1, createdAtEpochMs = 1),
            ApiKeyEntry("b", "B", "secret-b", priority = 9, createdAtEpochMs = 2),
            ApiKeyEntry("c", "C", "secret-c", priority = 4, createdAtEpochMs = 3)
        )
    )

    @Test fun `round robin distributes leases`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool())
        val leases = List(3) { manager.acquire("openai")!! }
        assertEquals(listOf("a", "b", "c"), leases.map { it.keyId })
    }

    @Test fun `priority chooses lowest numeric priority first`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool(KeyPoolStrategy.PRIORITY))
        assertEquals("a", manager.acquire("openai")?.keyId)
    }

    @Test fun `least used spreads calls`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool(KeyPoolStrategy.LEAST_USED))
        assertEquals("a", manager.acquire("openai")?.keyId)
        assertEquals("b", manager.acquire("openai")?.keyId)
        assertEquals("c", manager.acquire("openai")?.keyId)
    }

    @Test fun `pinned lease keeps same key across tool continuation rounds`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool())
        val first = manager.acquire("openai")!!
        manager.reportSuccess(first)
        val nextRound = manager.acquireSpecific("openai", first.keyId)!!
        assertEquals(first.keyId, nextRound.keyId)
        assertEquals(first.secret, nextRound.secret)
    }

    @Test fun `401 marks only leased key invalid`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool())
        val lease = manager.acquire("openai")!!
        assertTrue(manager.reportFailure(lease, 401))
        assertEquals(2, manager.availableCount("openai"))
        assertTrue(manager.health("openai", lease.keyId).invalid)
    }

    @Test fun `429 cools key and it becomes available after cooldown`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(pool())
        val lease = manager.acquire("openai")!!
        manager.reportFailure(lease, 429, retryAfterMs = 5_000)
        assertEquals(2, manager.availableCount("openai"))
        clock.now += 5_001
        assertEquals(3, manager.availableCount("openai"))
    }

    @Test fun `stale lease cannot release or poison a replacement pool`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool())
        val old = manager.acquire("openai")!!
        manager.replacePool(pool())
        assertFalse(manager.reportFailure(old, 401))
        assertEquals(3, manager.availableCount("openai"))
    }

    @Test fun `disabled and blank keys are never leased`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(
            ApiKeyEntry("off", "", "secret", enabled = false),
            ApiKeyEntry("blank", "", "  "),
            ApiKeyEntry("ok", "", "secret-ok")
        )))
        assertEquals("ok", manager.acquire("openai")?.keyId)
        assertNull(manager.acquire("missing"))
    }

    @Test fun `availability breakdown counts invalid as diagnostic but keeps availability by cooldown`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool(
            providerId = "openai",
            entries = listOf(
                ApiKeyEntry("ok", "OK", "secret-ok"),
                ApiKeyEntry("off", "Off", "secret-off", enabled = false),
                ApiKeyEntry("missing", "Missing", ""),
                // 401 标记但冷却已结束：算可用，invalid 仅作诊断计数。
                ApiKeyEntry("invalid", "Invalid", "secret-invalid", health = StoredApiKeyHealth(invalid = true, cooldownUntilEpochMs = 500L, lastErrorCode = 401)),
                ApiKeyEntry("cooling", "Cooling", "secret-cooling", health = StoredApiKeyHealth(cooldownUntilEpochMs = 5_000L, lastErrorCode = 429))
            )
        ))

        assertEquals(
            ApiKeyPoolManager.AvailabilityBreakdown(
                total = 5, available = 2, disabled = 1, missingSecret = 1, invalid = 1, coolingDown = 1
            ),
            manager.availabilityBreakdown("openai")
        )
    }

    @Test fun `single key pool cools thirty seconds on first 401 and recovers`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(ApiKeyEntry("a", "A", "secret-a"))))
        val lease = manager.acquire("openai")!!
        manager.reportFailure(lease, 401)
        // 单 Key 池没有别的 Key 可换，首次 401 只做 30 秒短冷却，不把用户锁死 5 分钟。
        assertEquals(1_000L + 30_000L, manager.health("openai", "a").cooldownUntilEpochMs)
        assertTrue(manager.health("openai", "a").invalid)
        assertEquals(0, manager.availableCount("openai"))
        clock.now += 30_000L + 1
        assertEquals("a", manager.acquire("openai")?.keyId)
        assertFalse(manager.health("openai", "a").invalid)
    }

    @Test fun `repeated 401 backs off up to fifteen minutes`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(ApiKeyEntry("a", "A", "secret-a"))))
        fun failOnce(cooldownMs: Long) {
            val lease = manager.acquire("openai") ?: error("key should be available at cooldown boundary")
            assertTrue(manager.reportFailure(lease, 401))
            assertEquals(cooldownMs, manager.health("openai", "a").cooldownUntilEpochMs - clock.now)
            clock.now += cooldownMs + 1
        }
        failOnce(30_000L)          // 单 Key 首次：短冷却
        failOnce(10 * 60_000L)     // 第 2 次：5 分钟 base × 2
        failOnce(15 * 60_000L)     // 第 3 次：20 分钟封顶到 15
        failOnce(15 * 60_000L)     // 封顶
    }

    @Test fun `403 does not mark key invalid and cools at most thirty seconds`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(ApiKeyEntry("a", "A", "secret-a"))))
        val lease = manager.acquire("openai")!!
        assertTrue(manager.reportFailure(lease, 403))
        val health = manager.health("openai", "a")
        // 403 是模型/端点权限拒绝，不代表密钥失效：不置 invalid，只做很短的有界冷却。
        assertFalse(health.invalid)
        assertEquals(403, health.lastErrorCode)
        val cooldown = health.cooldownUntilEpochMs - clock.now
        assertTrue("cooldown should be positive but bounded, was $cooldown", cooldown in 1..30_000L)
        clock.now += cooldown + 1
        assertEquals("a", manager.acquire("openai")?.keyId)
    }

    @Test fun `401 with another healthy key uses full backoff so pool can rotate`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(
            ApiKeyEntry("a", "A", "secret-a"),
            ApiKeyEntry("b", "B", "secret-b")
        )))
        val lease = manager.acquire("openai")!!
        assertTrue(manager.reportFailure(lease, 401))
        // 池里还有可用的 b，短冷却无意义——直接按 5 分钟退避并让客户端换 Key。
        assertEquals(1_000L + 5 * 60_000L, manager.health("openai", lease.keyId).cooldownUntilEpochMs)
        assertEquals(1, manager.availableCount("openai"))
    }

    @Test fun `auxiliary failure does not poison primary key health`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(ApiKeyEntry("a", "A", "secret-a"))))
        val lease = manager.acquire("openai")!!
        assertTrue(manager.reportFailure(
            lease, 403, null, ApiKeyPoolManager.FailureScope.AUXILIARY
        ))
        val health = manager.health("openai", "a")
        // 旁路接口（Embedding / 模型列表 / 转写 / 图片）失败只留诊断线索，主对话照旧可用。
        assertEquals(403, health.lastErrorCode)
        assertEquals(0, health.consecutiveFailures)
        assertEquals(0L, health.cooldownUntilEpochMs)
        assertFalse(health.invalid)
        assertEquals(1, manager.availableCount("openai"))
    }

    @Test fun `auxiliary failure leaves an already cooling key untouched`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(ApiKeyEntry("a", "A", "secret-a"))))
        val primary = manager.acquire("openai")!!
        manager.reportFailure(primary, 401)
        val cooldownBefore = manager.health("openai", "a").cooldownUntilEpochMs
        val failuresBefore = manager.health("openai", "a").consecutiveFailures
        // 主对话已被 401 冷却时，再来一次旁路失败不能延长冷却或累加失败次数。
        val auxiliary = manager.acquireIgnoringCooldown("openai")!!
        manager.reportFailure(auxiliary, 401, null, ApiKeyPoolManager.FailureScope.AUXILIARY)
        assertEquals(cooldownBefore, manager.health("openai", "a").cooldownUntilEpochMs)
        assertEquals(failuresBefore, manager.health("openai", "a").consecutiveFailures)
    }

    @Test fun `acquireIgnoringCooldown leases a cooling key without clearing its cooldown`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(ApiKeyEntry("a", "A", "secret-a"))))
        val lease = manager.acquire("openai")!!
        manager.reportFailure(lease, 401)
        val cooling = manager.health("openai", "a").cooldownUntilEpochMs
        assertEquals(0, manager.availableCount("openai"))

        val forced = manager.acquireIgnoringCooldown("openai")
        // 强制重试通道能拿到冷却中的 Key，但不得篡改冷却/失效标记，否则真实故障会被掩盖。
        assertEquals("a", forced?.keyId)
        assertEquals("secret-a", forced?.secret)
        assertEquals(cooling, manager.health("openai", "a").cooldownUntilEpochMs)
        assertTrue(manager.health("openai", "a").invalid)
        assertEquals(0, manager.availableCount("openai"))
        // 未配置池时返回 null，而不是凭空造租约。
        assertNull(manager.acquireIgnoringCooldown("missing"))
    }

    @Test fun `acquireIgnoringCooldown prefers the key that recovers earliest`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(
            ApiKeyEntry("soon", "Soon", "secret-soon", health = StoredApiKeyHealth(cooldownUntilEpochMs = 2_000L)),
            ApiKeyEntry("late", "Late", "secret-late", health = StoredApiKeyHealth(cooldownUntilEpochMs = 9_000L))
        )))
        assertEquals("soon", manager.acquireIgnoringCooldown("openai")?.keyId)
    }

    @Test fun `stored MAX_VALUE cooldown self heals on load`() {
        val manager = ApiKeyPoolManager(clock = { 1_000L })
        manager.replacePool(ProviderKeyPool(
            providerId = "openai",
            entries = listOf(ApiKeyEntry(
                "stuck", "Stuck", "secret", health = StoredApiKeyHealth(invalid = true, cooldownUntilEpochMs = Long.MAX_VALUE, lastErrorCode = 403)
            ))
        ))
        assertEquals("stuck", manager.acquire("openai")?.keyId)
        assertFalse(manager.health("openai", "stuck").invalid)
    }

    @Test fun `acquireSpecific recovers expired 401 key`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(ApiKeyEntry("a", "A", "secret-a"))))
        val lease = manager.acquire("openai")!!
        manager.reportFailure(lease, 403)
        assertNull(manager.acquireSpecific("openai", "a"))
        clock.now += 15 * 60_000L + 1
        assertEquals("a", manager.acquireSpecific("openai", "a")?.keyId)
    }

    @Test fun `expiring invalid cooldown increments health version`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(ApiKeyEntry("a", "A", "secret-a"))))
        val lease = manager.acquire("openai")!!
        manager.reportFailure(lease, 401)
        val before = manager.healthVersion.value
        clock.now += 5 * 60_000L + 1
        manager.acquire("openai")
        assertTrue(manager.healthVersion.value > before)
    }

    @Test fun `stored health is restored and included in snapshots`() {
        val stored = StoredApiKeyHealth(
            consecutiveFailures = 2,
            cooldownUntilEpochMs = 9_000L,
            invalid = true,
            totalUses = 17,
            lastUsedAtEpochMs = 8_000L,
            lastErrorCode = 401
        )
        val manager = ApiKeyPoolManager(clock = { 1_000L })
        manager.replacePool(ProviderKeyPool(
            providerId = "openai",
            entries = listOf(ApiKeyEntry("persisted", "Persisted", "secret", health = stored))
        ))

        assertTrue(manager.health("openai", "persisted").invalid)
        assertEquals(0, manager.availableCount("openai"))
        assertEquals(stored, manager.healthSnapshot()["openai"]?.get("persisted"))
    }

    @Test fun `success clears previous cooldown state`() {
        val clock = FakeClock()
        val manager = ApiKeyPoolManager(clock = clock::read)
        manager.replacePool(ProviderKeyPool("openai", entries = listOf(ApiKeyEntry("only", "Only", "secret"))))
        val failed = manager.acquire("openai")!!
        manager.reportFailure(failed, 503)
        clock.now += 11_000
        val retry = manager.acquire("openai")!!
        assertEquals("only", retry.keyId)
        manager.reportSuccess(retry)
        assertEquals(0, manager.health("openai", "only").consecutiveFailures)
        assertEquals(0L, manager.health("openai", "only").cooldownUntilEpochMs)
    }

    @Test fun `huge retry after caps at fifteen minutes and near-limit cooldown saturates`() {
        val manager = ApiKeyPoolManager(clock = { 1_000L })
        manager.replacePool(
            ProviderKeyPool(
                providerId = "openai",
                entries = listOf(ApiKeyEntry("a", "A", "secret-a"))
            )
        )
        val lease = manager.acquire("openai")!!

        assertTrue(manager.reportFailure(lease, 429, retryAfterMs = Long.MAX_VALUE))

        // 429 的 Retry-After 自 3beb4f0 起统一封顶 15 分钟（coerceIn(1s, 15min)），异常大的值不再写成 Long.MAX_VALUE。
        assertEquals(901_000L, manager.health("openai", "a").cooldownUntilEpochMs)
        assertEquals(0, manager.availableCount("openai"))

        val nearLimit = ApiKeyPoolManager(clock = { Long.MAX_VALUE - 500L })
        nearLimit.replacePool(
            ProviderKeyPool(
                providerId = "openai",
                entries = listOf(ApiKeyEntry("b", "B", "secret-b"))
            )
        )
        val nearLimitLease = nearLimit.acquire("openai")!!
        nearLimit.reportFailure(nearLimitLease, 429, retryAfterMs = 1_000L)
        assertEquals(Long.MAX_VALUE, nearLimit.health("openai", "b").cooldownUntilEpochMs)
    }

    // ---------------------------------------------------------------- withLease 防泄漏

    @Test fun `withLease releases on normal return`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool())
        assertEquals(3, manager.availableCount("openai"))
        val result = manager.withLease(manager.acquire("openai")) { it.secret }
        assertEquals("secret-a", result)
        // 租约已归还，池仍满额可用
        assertEquals(3, manager.availableCount("openai"))
    }

    @Test fun `withLease releases on exception`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool())
        val thrown = runCatching {
            manager.withLease(manager.acquire("openai")) { error("boom") }
        }.exceptionOrNull()
        assertTrue(thrown?.message == "boom")
        assertEquals("异常路径也必须归还租约", 3, manager.availableCount("openai"))
    }

    @Test fun `withLease releases on cancellation`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool())
        val thrown = runCatching {
            manager.withLease(manager.acquire("openai")) {
                throw kotlinx.coroutines.CancellationException("stop")
            }
        }.exceptionOrNull()
        assertTrue(thrown is kotlinx.coroutines.CancellationException)
        assertEquals("取消路径也必须归还租约", 3, manager.availableCount("openai"))
    }

    @Test fun `withLease with null lease skips block`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool())
        var called = false
        val result = manager.withLease(null) { called = true; it }
        assertNull(result)
        assertFalse("无可用租约时不应执行 block", called)
    }

    @Test fun `withLease release is idempotent after reportSuccess`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(pool())
        val result = manager.withLease(manager.acquire("openai")) { lease ->
            // block 内已归还一次；finally 再 release 应幂等，不影响池可用性
            manager.reportSuccess(lease)
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, manager.availableCount("openai"))
    }
}
