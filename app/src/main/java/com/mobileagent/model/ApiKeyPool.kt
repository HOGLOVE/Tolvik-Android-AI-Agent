package com.mobileagent.model

import kotlinx.serialization.Serializable

/** 旧版单 Key 自动纳入池时使用的稳定 ID。 */
const val LEGACY_PRIMARY_KEY_ID = "legacy-primary"

/** 非敏感的 Key 健康元数据；与密钥密文分开管理，可安全持久化到 DataStore。 */
@Serializable
data class StoredApiKeyHealth(
    val consecutiveFailures: Int = 0,
    val cooldownUntilEpochMs: Long = 0L,
    val invalid: Boolean = false,
    val totalUses: Long = 0L,
    val lastUsedAtEpochMs: Long = 0L,
    val lastErrorCode: Int? = null
)

/** API Key 池的选择策略。策略只影响下一次租用，不改变供应商模型配置。 */
enum class KeyPoolStrategy {
    ROUND_ROBIN,
    PRIORITY,
    RANDOM,
    LEAST_USED,
    SESSION_STICKY
}

/** DataStore 中的安全落库形态；secret 必须是 CryptoBox 密文，旧版/降级明文由 SettingsStore 兼容读取。 */
@Serializable
data class StoredApiKeyEntry(
    val id: String,
    val label: String = "",
    val secret: String,
    val enabled: Boolean = true,
    val priority: Int = 0,
    val createdAtEpochMs: Long = 0L,
    val health: StoredApiKeyHealth = StoredApiKeyHealth()
)

@Serializable
data class StoredProviderKeyPool(
    val providerId: String,
    val strategy: String = KeyPoolStrategy.ROUND_ROBIN.name,
    val entries: List<StoredApiKeyEntry> = emptyList()
)

/** 运行时对象含明文 Key，仅用于请求调度；不得直接写日志或渲染到 UI。 */
data class ApiKeyEntry(
    val id: String,
    val label: String,
    val secret: String,
    val enabled: Boolean = true,
    val priority: Int = 0,
    val createdAtEpochMs: Long = 0L,
    /** UI 脱敏快照使用：不携带 secret 明文，但仍能显示是否已配置。 */
    val hasSecret: Boolean = secret.isNotBlank(),
    val health: StoredApiKeyHealth = StoredApiKeyHealth()
)

data class ProviderKeyPool(
    val providerId: String,
    val strategy: KeyPoolStrategy = KeyPoolStrategy.ROUND_ROBIN,
    val entries: List<ApiKeyEntry> = emptyList()
)

fun parseKeyPoolStrategy(value: String): KeyPoolStrategy =
    runCatching { KeyPoolStrategy.valueOf(value) }.getOrDefault(KeyPoolStrategy.ROUND_ROBIN)

/** 按当前优先级顺序移动一把 Key，并将 priority 归一化为从 0 开始的连续序号。 */
fun reorderApiKeyPriority(entries: List<ApiKeyEntry>, fromIndex: Int, toIndex: Int): List<ApiKeyEntry> {
    val ordered = entries.sortedWith(compareBy<ApiKeyEntry> { it.priority }.thenBy { it.createdAtEpochMs })
    if (fromIndex !in ordered.indices || toIndex !in ordered.indices) return entries
    return ordered.toMutableList().apply {
        add(toIndex, removeAt(fromIndex))
    }.mapIndexed { index, entry -> entry.copy(priority = index) }
}
