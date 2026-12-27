package com.mobileagent.net

import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.KeyPoolStrategy
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.model.StoredApiKeyHealth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 线程安全的 Key 租用与健康状态管理器。
 * 不持有持久化职责；调用方负责从加密存储加载池，并在编辑池后调用 [replacePool]。
 */
class ApiKeyPoolManager(
    private val clock: () -> Long = System::currentTimeMillis,
    private val randomIndex: (Int) -> Int = { Random.nextInt(it) },
    private val random: Random = Random
) {
    @ConsistentCopyVisibility
    data class Lease internal constructor(
        val providerId: String,
        val keyId: String,
        val secret: String,
        internal val token: Long
    )

    data class KeyHealth(
        val consecutiveFailures: Int = 0,
        val cooldownUntilEpochMs: Long = 0L,
        val invalid: Boolean = false,
        val totalUses: Long = 0L,
        val lastUsedAtEpochMs: Long = 0L,
        val lastErrorCode: Int? = null
    )

    /**
     * 失败来源。旁路接口（Embedding / 模型列表 / 语音转写 / 图片生成）的失败不能牵连主对话的
     * Key 健康状态：这些接口常因「该模型或端点未开通」返回 403，与密钥本身是否有效无关。
     */
    enum class FailureScope { PRIMARY, AUXILIARY }

    /** 不含密钥明文的可用性诊断快照，供错误信息明确指出候选 Key 被排除的原因。 */
    data class AvailabilityBreakdown(
        val total: Int = 0,
        val available: Int = 0,
        val disabled: Int = 0,
        val missingSecret: Int = 0,
        val invalid: Int = 0,
        val coolingDown: Int = 0
    )

    private data class PoolState(
        var pool: ProviderKeyPool,
        var cursor: Int = 0,
        val health: MutableMap<String, KeyHealth> = mutableMapOf(),
        val activeLeases: MutableMap<Long, String> = mutableMapOf()
    )

    private val lock = Any()
    private val tokenSource = AtomicLong(1L)
    private val pools = mutableMapOf<String, PoolState>()
    private val _healthVersion = MutableStateFlow(0L)

    /** 每次健康快照变化递增；UI 与持久化观察者据此刷新，不轮询明文 Key。 */
    val healthVersion: StateFlow<Long> = _healthVersion.asStateFlow()

    private fun signalHealthChanged() {
        _healthVersion.value = _healthVersion.value + 1L
    }

    /** 整体替换所有供应商池（如备份恢复后同步磁盘状态，清除恢复前残留的内存池）。 */
    fun replaceAllPools(newPools: List<ProviderKeyPool>) = synchronized(lock) {
        pools.clear()
        newPools.forEach { pool ->
            val next = PoolState(pool = pool)
            pool.entries.forEach { entry ->
                next.health[entry.id] = entry.health.toRuntimeHealth()
            }
            pools[pool.providerId] = next
        }
        signalHealthChanged()
    }

    fun replacePool(pool: ProviderKeyPool) = synchronized(lock) {
        val previous = pools[pool.providerId]
        val next = PoolState(pool = pool)
        pool.entries.forEach { entry ->
            val oldEntry = previous?.pool?.entries?.firstOrNull { it.id == entry.id }
            // 同一 ID 的 Key 内容发生变化时，不能继承旧密钥的 401/冷却状态。
            if (oldEntry?.secret == entry.secret) {
                previous.health.get(entry.id)?.let { next.health[entry.id] = it }
            }
            if (entry.id !in next.health) {
                next.health[entry.id] = entry.health.toRuntimeHealth()
            }
        }
        pools[pool.providerId] = next
        signalHealthChanged()
    }

    /** 是否存在非空池配置；用于区分「未启用 Key 池」与「池内 Key 暂时全部不可用」。 */
    fun hasConfiguredPool(providerId: String): Boolean = synchronized(lock) {
        pools[providerId]?.pool?.entries?.isNotEmpty() == true
    }

    /** 无状态 Rendezvous Hash：同一 sessionId 始终映射到同一把可用 Key；Key 增删只影响命中该 Key 的会话。 */
    private fun rendezvousHash(sessionId: Long, keyId: String): ULong {
        var h = sessionId.toULong() xor 0x9e3779b97f4a7c15uL
        for (ch in keyId) {
            h = (h xor ch.code.toULong()) * 0x100000001b3uL
        }
        h = (h xor (h shr 30)) * 0xbf58476d1ce4e5b9uL
        h = (h xor (h shr 27)) * 0x94d049bb133111ebuL
        return h xor (h shr 31)
    }

    /** 未配置池时兼容原单 Key 路径；该租约不进入健康状态表。 */
    fun acquireFallback(providerId: String, secret: String): Lease =
        Lease(providerId, "__legacy_single_key__", secret, -1L)

    /** 取得一个 Key 租约；所有候选 Key 均不可用时返回 null。 */
    fun acquire(providerId: String, sessionId: Long? = null): Lease? = synchronized(lock) {
        val state = pools[providerId] ?: return null
        val now = clock()
        // 冷却已结束的 401 标记就地清除，使 UI 与持久化口径恢复为可用；只在确有变化时刷新版本。
        if (clearExpiredInvalid(state, now)) signalHealthChanged()
        val candidates = state.pool.entries.filter { entry ->
            val health = state.health[entry.id] ?: KeyHealth()
            entry.enabled && entry.secret.isNotBlank() && health.cooldownUntilEpochMs <= now
        }
        if (candidates.isEmpty()) return null
        val selected = when (state.pool.strategy) {
            KeyPoolStrategy.ROUND_ROBIN -> {
                val chosen = candidates[state.cursor.mod(candidates.size)]
                state.cursor = (state.cursor + 1) % candidates.size
                chosen
            }
            KeyPoolStrategy.PRIORITY -> candidates.minWith(compareBy<ApiKeyEntry> { it.priority }.thenBy { it.createdAtEpochMs })
            KeyPoolStrategy.RANDOM -> candidates[randomIndex(candidates.size).coerceIn(0, candidates.lastIndex)]
            KeyPoolStrategy.LEAST_USED -> candidates.minWith(compareBy<ApiKeyEntry> { state.health[it.id]?.totalUses ?: 0L }.thenBy { it.createdAtEpochMs })
            KeyPoolStrategy.SESSION_STICKY -> if (sessionId != null) {
                candidates.maxWith(
                    compareBy<ApiKeyEntry> { rendezvousHash(sessionId, it.id) }
                        .thenByDescending { it.priority }
                        .thenBy { it.createdAtEpochMs }
                )
            } else {
                candidates.minWith(compareBy<ApiKeyEntry> { it.priority }.thenBy { it.createdAtEpochMs })
            }
        }
        val token = tokenSource.getAndIncrement()
        state.activeLeases[token] = selected.id
        val old = state.health[selected.id] ?: KeyHealth()
        state.health[selected.id] = old.copy(totalUses = old.totalUses + 1, lastUsedAtEpochMs = now)
        signalHealthChanged()
        Lease(providerId, selected.id, selected.secret, token)
    }

    /**
     * 忽略冷却强制取一把 Key，仅供「单 Key 池首次 401 后强制重试一次」使用。
     * 候选只要求已启用且有密钥，冷却时间不参与过滤；多把候选时取冷却最早结束的那把。
     * 记账与 [acquire] 完全一致，且**不清除**该 Key 的冷却与 invalid 标记，
     * 因此重试仍失败时健康状态照常按 [reportFailure] 累加，不会掩盖真实问题。
     */
    fun acquireIgnoringCooldown(providerId: String): Lease? = synchronized(lock) {
        val state = pools[providerId] ?: return null
        val now = clock()
        val candidates = state.pool.entries.filter { it.enabled && it.secret.isNotBlank() }
        if (candidates.isEmpty()) return null
        val selected = candidates.minWith(
            compareBy<ApiKeyEntry> { (state.health[it.id] ?: KeyHealth()).cooldownUntilEpochMs }
                .thenBy { it.createdAtEpochMs }
        )
        val token = tokenSource.getAndIncrement()
        state.activeLeases[token] = selected.id
        val old = state.health[selected.id] ?: KeyHealth()
        state.health[selected.id] = old.copy(totalUses = old.totalUses + 1, lastUsedAtEpochMs = now)
        signalHealthChanged()
        Lease(providerId, selected.id, selected.secret, token)
    }

    /** 为同一 run 后续轮次继续租用固定 Key，保证 Anthropic 工具调用原始内容块状态不串 Key。 */
    fun acquireSpecific(providerId: String, keyId: String): Lease? = synchronized(lock) {
        val state = pools[providerId] ?: return null
        val entry = state.pool.entries.firstOrNull { it.id == keyId && it.enabled && it.secret.isNotBlank() }
            ?: return null
        val now = clock()
        if (clearExpiredInvalid(state, now)) signalHealthChanged()
        val health = state.health[keyId] ?: KeyHealth()
        if (health.cooldownUntilEpochMs > now) return null
        val token = tokenSource.getAndIncrement()
        state.activeLeases[token] = entry.id
        state.health[entry.id] = health.copy(totalUses = health.totalUses + 1, lastUsedAtEpochMs = now)
        signalHealthChanged()
        Lease(providerId, entry.id, entry.secret, token)
    }

    /** 取消请求时只归还租约，不把用户主动取消误判为 Key 故障。 */
    fun release(lease: Lease): Boolean = synchronized(lock) {
        val state = pools[lease.providerId] ?: return false
        state.activeLeases.remove(lease.token) == lease.keyId
    }

    /**
     * 租约作用域助手（P2 防泄漏）：拿到租约后执行 [block]，无论正常返回、抛普通异常还是
     * 被取消，都在 finally 里归还租约。
     *
     * 为什么需要它：直接 `acquire()` + `try/finally release()` 的成对写法依赖每个调用点都写对，
     * 漏一个 finally 就会让 activeLeases 永久泄漏该 token，池会被「幽灵租约」耗尽。
     * 把配对内聚到这里后，新调用点只需 `withLease(acquire(...)) { ... }` 即不可能漏还。
     *
     * - [lease] 为 null（无可用 Key / 全在冷却）时 [block] 不执行，函数返回 null；
     * - [block] 内若已调用 reportSuccess/reportFailure 归还过，则 finally 的 release 幂等返回 false；
     * - 取消（CancellationException）原样透传，只归还租约、不误判为 Key 故障。
     */
    inline fun <T> withLease(lease: Lease?, block: (Lease) -> T): T? {
        if (lease == null) return null
        try {
            return block(lease)
        } finally {
            release(lease)
        }
    }

    /** 成功只清理本次租约对应 Key 的错误状态；重复/过期 lease 不会影响新请求。 */
    fun reportSuccess(lease: Lease): Boolean = synchronized(lock) {
        val state = pools[lease.providerId] ?: return false
        if (state.activeLeases.remove(lease.token) != lease.keyId) return false
        state.health[lease.keyId] = (state.health[lease.keyId] ?: KeyHealth()).copy(
            consecutiveFailures = 0, cooldownUntilEpochMs = 0L, invalid = false, lastErrorCode = null
        )
        signalHealthChanged()
        true
    }

    /**
     * 根据 HTTP 状态分类记录失败，冷却一律有界：
     * - 401：密钥鉴权失败，置 [KeyHealth.invalid] 诊断标记。单 Key 池首次失败只冷却 30 秒
     *   （客户端可据此强制重试一次，不至于把只有一把 Key 的用户锁死 5 分钟）；
     *   池内还有其它可用 Key 时按 5 分钟起指数退避，让多 Key 池立即轮换。
     * - 403：模型/端点权限或策略拒绝，**不代表密钥失效**，不置 invalid，只做 2 秒起、封顶 30 秒的短冷却。
     * - 429：按 Retry-After 冷却（1 秒起、封顶 15 分钟）；5xx：10 秒起退避；网络错误：5 秒起退避。
     *
     * [scope] 为 [FailureScope.AUXILIARY] 时只记录 [KeyHealth.lastErrorCode]，
     * 不递增失败计数、不设冷却、不置 invalid——旁路接口的失败与主对话可用性完全解耦。
     * retryAfterMs 可由 Retry-After 响应头解析后传入。
     */
    fun reportFailure(
        lease: Lease,
        httpCode: Int?,
        retryAfterMs: Long? = null,
        scope: FailureScope = FailureScope.PRIMARY
    ): Boolean = synchronized(lock) {
        val state = pools[lease.providerId] ?: return false
        if (state.activeLeases.remove(lease.token) != lease.keyId) return false
        val now = clock()
        val old = state.health[lease.keyId] ?: KeyHealth()
        if (scope == FailureScope.AUXILIARY) {
            // 旁路接口失败只留诊断线索，不动任何影响可用性的字段。
            state.health[lease.keyId] = old.copy(lastErrorCode = httpCode)
            signalHealthChanged()
            return true
        }
        val isHealthFailure = httpCode == null || httpCode == 401 || httpCode == 403 || httpCode == 429 || httpCode in 500..599
        val failures = if (isHealthFailure) old.consecutiveFailures + 1 else old.consecutiveFailures
        val cooldown = when {
            httpCode == 401 -> {
                // 单 Key 池没有别的 Key 可换，长冷却等于把用户锁死；首次只冷却 30 秒。
                val hasAlternative = state.pool.entries.any { entry ->
                    entry.id != lease.keyId && entry.enabled && entry.secret.isNotBlank() &&
                        (state.health[entry.id] ?: KeyHealth()).cooldownUntilEpochMs <= now
                }
                if (failures == 1 && !hasAlternative) 30_000L
                else backoff(failures, 5 * 60_000L, 15 * 60_000L)
            }
            httpCode == 403 -> backoff(failures, 2_000L, 30_000L)
            httpCode == 429 -> retryAfterMs?.coerceIn(1_000L, 15 * 60_000L) ?: 60_000L
            httpCode != null && httpCode in 500..599 -> backoff(failures, 10_000L, 5 * 60_000L)
            // 网络/null：不视为密钥失效，仅做带抖动的短软退避（不置 invalid）
            httpCode == null -> backoffWithJitter(failures, 5_000L, 60_000L)
            else -> 0L
        }
        state.health[lease.keyId] = old.copy(
            consecutiveFailures = failures,
            cooldownUntilEpochMs = if (cooldown >= Long.MAX_VALUE - now.coerceAtLeast(0L)) {
                Long.MAX_VALUE
            } else {
                now + cooldown
            },
            // invalid 只表示「最近一次 401 鉴权失败」；403 是权限问题，不再污染该标记。
            invalid = httpCode == 401,
            lastErrorCode = httpCode
        )
        signalHealthChanged()
        true
    }

    /** 用户手动重新启用/验证 Key 时清除健康状态。 */
    fun resetKey(providerId: String, keyId: String): Boolean = synchronized(lock) {
        val state = pools[providerId] ?: return false
        if (state.pool.entries.none { it.id == keyId }) return false
        state.health[keyId] = KeyHealth()
        signalHealthChanged()
        true
    }

    fun health(providerId: String, keyId: String): KeyHealth = synchronized(lock) {
        pools[providerId]?.health?.get(keyId) ?: KeyHealth()
    }

    /** 健康快照不包含密钥；由 DataStore 持久化和设置页展示使用。 */
    fun healthSnapshot(): Map<String, Map<String, StoredApiKeyHealth>> = synchronized(lock) {
        pools.mapValues { (_, state) ->
            state.health.mapValues { (_, value) -> value.toStoredHealth() }
        }
    }

    /** 返回该 provider 下冷却中的可用 Key 里最短剩余毫秒；没有正在冷却的 Key 时返回 0。供错误文案提示还要等多久。 */
    fun getMinCooldownRemainingMs(providerId: String): Long = synchronized(lock) {
        val state = pools[providerId] ?: return 0L
        val now = clock()
        state.pool.entries.filter { it.enabled && it.secret.isNotBlank() }
            .mapNotNull { entry ->
                val remaining = (state.health[entry.id]?.cooldownUntilEpochMs ?: 0L) - now
                remaining.takeIf { it > 0L }
            }
            .minOrNull() ?: 0L
    }

    fun availableCount(providerId: String): Int = synchronized(lock) {
        val state = pools[providerId] ?: return 0
        val now = clock()
        state.pool.entries.count { entry ->
            val health = state.health[entry.id] ?: KeyHealth()
            entry.enabled && entry.secret.isNotBlank() && health.cooldownUntilEpochMs <= now
        }
    }

    /**
     * 除 [keyId] 之外还有多少把可用 Key。
     * 旁路接口失败不再冷却 Key，若沿用 [availableCount] 判断「是否还有 Key 可换」，
     * 单 Key 池会把同一把 Key 反复重试成死循环；轮换判断必须排除刚才失败的 Key。
     */
    fun availableCountExcluding(providerId: String, keyId: String): Int = synchronized(lock) {
        val state = pools[providerId] ?: return 0
        val now = clock()
        state.pool.entries.count { entry ->
            val health = state.health[entry.id] ?: KeyHealth()
            entry.id != keyId && entry.enabled && entry.secret.isNotBlank() && health.cooldownUntilEpochMs <= now
        }
    }

    /** 将“没有可用 Key”拆解成不泄露凭据的数量，避免只给用户一个无法定位的笼统错误。 */
    fun availabilityBreakdown(providerId: String): AvailabilityBreakdown = synchronized(lock) {
        val state = pools[providerId] ?: return AvailabilityBreakdown()
        val now = clock()
        var available = 0
        var disabled = 0
        var missingSecret = 0
        var invalid = 0
        var coolingDown = 0
        state.pool.entries.forEach { entry ->
            val health = state.health[entry.id] ?: KeyHealth()
            when {
                !entry.enabled -> disabled++
                entry.secret.isBlank() -> missingSecret++
                health.cooldownUntilEpochMs > now -> {
                    coolingDown++
                    // invalid 仅为诊断标记（最近一次 401 鉴权失败），保留历史计数，但不再从可用性里排除 key。
                    if (health.invalid) invalid++
                }
                else -> {
                    available++
                    if (health.invalid) invalid++
                }
            }
        }
        AvailabilityBreakdown(
            total = state.pool.entries.size,
            available = available,
            disabled = disabled,
            missingSecret = missingSecret,
            invalid = invalid,
            coolingDown = coolingDown
        )
    }

    /** 冷却已结束的 401 标记就地清除；返回是否有任何 key 发生变化。 */
    private fun clearExpiredInvalid(state: PoolState, now: Long): Boolean {
        var changed = false
        state.health.keys.toList().forEach { id ->
            val h = state.health[id] ?: return@forEach
            if (h.invalid && h.cooldownUntilEpochMs <= now) {
                state.health[id] = h.copy(invalid = false, lastErrorCode = null)
                changed = true
            }
        }
        return changed
    }

    private fun backoff(failures: Int, base: Long, cap: Long): Long {
        val shift = (failures - 1).coerceIn(0, 10)
        return (base * (1L shl shift)).coerceAtMost(cap)
    }

    /** 网络/瞬时故障的软退避：在指数退避上叠加 ±20% 抖动，打散并发请求的同步重试；结果始终落在 [1, cap]。 */
    private fun backoffWithJitter(failures: Int, base: Long, cap: Long): Long {
        val raw = backoff(failures, base, cap)
        val jitter = 1.0 + (random.nextDouble() - 0.5) * 0.4
        return (raw * jitter).toLong().coerceIn(1L, cap)
    }

    private fun StoredApiKeyHealth.toRuntimeHealth(): KeyHealth {
        val now = clock()
        // 存量数据自愈：旧版本把 401/403 写成 Long.MAX_VALUE（永久失效），重启后仍卡死。
        // 这类不可能的远期冷却值统一归一化为「已到期」，让加载进来的 key 立即恢复可用。
        val normalizedCooldown = if (cooldownUntilEpochMs >= Long.MAX_VALUE - 1L ||
            cooldownUntilEpochMs > now + 15 * 60_000L) 0L else cooldownUntilEpochMs
        return KeyHealth(
            consecutiveFailures = consecutiveFailures,
            cooldownUntilEpochMs = normalizedCooldown,
            invalid = invalid,
            totalUses = totalUses,
            lastUsedAtEpochMs = lastUsedAtEpochMs,
            lastErrorCode = lastErrorCode
        )
    }

    private fun KeyHealth.toStoredHealth() = StoredApiKeyHealth(
        consecutiveFailures = consecutiveFailures,
        cooldownUntilEpochMs = cooldownUntilEpochMs,
        invalid = invalid,
        totalUses = totalUses,
        lastUsedAtEpochMs = lastUsedAtEpochMs,
        lastErrorCode = lastErrorCode
    )
}
