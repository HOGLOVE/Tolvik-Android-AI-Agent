package com.mobileagent.data.prefs

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mobileagent.security.CryptoBox
import com.mobileagent.model.encodeRecallPresets
import com.mobileagent.model.decodeMemoryCategoryOrder
import com.mobileagent.model.decodeMemoryTriggers
import com.mobileagent.model.encodeMemoryCategoryOrder
import com.mobileagent.model.encodeMemoryTriggers
import com.mobileagent.model.applyQuickStartDefaults
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.model.StoredApiKeyEntry
import com.mobileagent.model.StoredApiKeyHealth
import com.mobileagent.model.StoredProviderKeyPool
import com.mobileagent.model.LEGACY_PRIMARY_KEY_ID
import com.mobileagent.model.parseKeyPoolStrategy
import com.mobileagent.model.ProviderSlot
import com.mobileagent.model.StoredProviderConfig
import com.mobileagent.model.normalizeCleartextHosts
import com.mobileagent.model.toProviderConfig
import com.mobileagent.model.toStoredProviderConfig
import com.mobileagent.model.sanitizeApiKeyField
import com.mobileagent.model.encodeQuickPrompts
import com.mobileagent.model.decodeQuickPrompts
import com.mobileagent.model.encodeToolSet
import com.mobileagent.model.normalizeQuickPrompts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer

/**
 * SettingsStore 的 Provider 域扩展（WP-2.3 纯搬家，存储键与格式不变）。
 * 跨文件共享的 helper 仅放宽到 internal；调用形式与拆分类成员完全一致。
 */

    suspend fun SettingsStore.setBaseUrl(value: String) = put(SettingsStore.Keys.BASE_URL, value)

    suspend fun SettingsStore.setApiKey(value: String) {
        // 先算密文再进 edit：Keystore 首次访问（含生成密钥）是阻塞调用，
        // 不该压在 DataStore 的写锁里。
        val stored = writeApiKey(sanitizeApiKeyField(value))
        put { it[SettingsStore.Keys.API_KEY] = stored }
    }

    suspend fun SettingsStore.setApiPath(value: String) = put(SettingsStore.Keys.API_PATH, value)

    suspend fun SettingsStore.setExtraHeaders(value: String) = put(SettingsStore.Keys.EXTRA_HEADERS, value)

    suspend fun SettingsStore.setModel(value: String) = put(SettingsStore.Keys.MODEL, value)

    suspend fun SettingsStore.setQuickModel(value: String) = put(SettingsStore.Keys.QUICK_MODEL, value)

    suspend fun SettingsStore.setTranslateModel(value: String) = put(SettingsStore.Keys.TRANSLATE_MODEL, value)

    suspend fun SettingsStore.setOcrModel(value: String) = put(SettingsStore.Keys.OCR_MODEL, value)

    suspend fun SettingsStore.setCompressModel(value: String) = put(SettingsStore.Keys.COMPRESS_MODEL, value)

    /** 写入嵌入模型（P2-2 B）；空串表示关闭向量通道。 */
    suspend fun SettingsStore.setEmbeddingModel(value: String) = put(SettingsStore.Keys.EMBEDDING_MODEL, value)

    suspend fun SettingsStore.setProviderId(value: String) = put(SettingsStore.Keys.PROVIDER_ID, value)

    /**
     * 原子切换供应商槽位：providerId 与五个配置键在**同一次** edit 里写入，
     * 避免出现「providerId 已变、值还是上一个供应商」的中间态被界面读到。
     */
    suspend fun SettingsStore.switchProviderSlot(
        slot: ProviderSlot,
        expectedCurrentProviderId: String? = null
    ) {
        // 先从目标供应商自己的配置条目中寻找旧密文。若 Keystore 暂时不可用，
        // slot.apiKey 会是 UI 的空值；此时必须沿用目标供应商原密文，不能误把前一家
        // 全局槽位的密钥复制过来，也不能把目标密文覆盖为空串。
        val snapshot = context.dataStore.data.first()
        val targetCipher = decodeStoredConfigsForRead(snapshot[SettingsStore.Keys.PROVIDER_CONFIGS])
            .firstOrNull { it.providerId == slot.providerId }
            ?.apiKey
        val apiKey = if (
            slot.apiKey.isEmpty() &&
            targetCipher != null && CryptoBox.isEncrypted(targetCipher) &&
            readApiKey(targetCipher).isEmpty()
        ) {
            targetCipher
        } else {
            // Keystore 加密在 edit 之外做；六个键仍在同一笔 DataStore 事务中原子切换。
            writeApiKey(slot.apiKey)
        }
        put { prefs ->
            // 若调用方是因为某插件不可用而回退，只有当前仍在用那家插件时才切换；
            // 避免异步同步期间用户已手动选择另一供应商，却被旧回退动作覆盖。
            if (expectedCurrentProviderId != null && prefs[SettingsStore.Keys.PROVIDER_ID] != expectedCurrentProviderId) {
                return@put
            }
            prefs[SettingsStore.Keys.PROVIDER_ID] = slot.providerId
            prefs[SettingsStore.Keys.BASE_URL] = slot.baseUrl
            prefs[SettingsStore.Keys.API_KEY] = apiKey
            prefs[SettingsStore.Keys.API_PATH] = slot.apiPath
            prefs[SettingsStore.Keys.EXTRA_HEADERS] = slot.extraHeaders
            prefs[SettingsStore.Keys.MODEL] = slot.model
        }
    }

    /**
     * 在 DataStore edit 事务内更新落库供应商记录，适合只修改少数字段的宿主同步任务。
     * transform 接收密文形态，必须原样保留不关心的字段；可避免 ViewModel 旧快照整表写回。
     */
    suspend fun SettingsStore.updateStoredProviderConfigs(
        transform: (List<StoredProviderConfig>) -> List<StoredProviderConfig>
    ) {
        var updatedSnapshot: List<StoredProviderConfig>? = null
        put { prefs ->
            val previous = decodeStoredConfigsForWrite(prefs[SettingsStore.Keys.PROVIDER_CONFIGS])
            val updated = transform(previous)
            if (updated != previous) {
                prefs[SettingsStore.Keys.PROVIDER_CONFIGS] = lenientJson.encodeToString(
                    ListSerializer(StoredProviderConfig.serializer()),
                    updated
                )
            }
            updatedSnapshot = updated
        }
        updatedSnapshot?.let { lastGoodProviderConfigs = it }
    }

    /**
     * 整表写回供应商配置.
     *
     * 条目里的 `allowCleartextHosts` 不在 [ProviderConfig] 上（它在落库形态里），
     * 所以这里必须先从旧 JSON 把每家供应商的白名单捞出来再贴回去——
     * 否则「保存一次供应商配置」就会把用户配好的明文白名单静默清空。
     */
    suspend fun SettingsStore.setProviderConfigs(configs: List<ProviderConfig>) {
        val snapshotRaw = context.dataStore.data.first()[SettingsStore.Keys.PROVIDER_CONFIGS]
        var currentSnapshotRaw = snapshotRaw
        var savedSnapshot: List<StoredProviderConfig>? = null
        for (attempt in 0 until 3) {
            val preSealedKeys = withContext(Dispatchers.Default) {
                val prevCipher = decodeStoredConfigsForWrite(currentSnapshotRaw).associate { it.providerId to it.apiKey }
                configs.associate { it.providerId to sealApiKey(it.apiKey, prevCipher[it.providerId]) }
            }
            var collidedRaw: String? = null
            var collided = false
            put { prefs ->
                val currentRaw = prefs[SettingsStore.Keys.PROVIDER_CONFIGS]
                if (currentRaw != currentSnapshotRaw && attempt < 2) {
                    collided = true
                    collidedRaw = currentRaw
                    return@put
                }
                val previousStored = decodeStoredConfigsForWrite(currentRaw)
                val previous = previousStored.associate { it.providerId to it.allowCleartextHosts }
                val previousCipher = previousStored.associate { it.providerId to it.apiKey }
                val stored = configs.map {
                    val base = it.toStoredProviderConfig(previous[it.providerId] ?: emptyList())
                    val sealedKey = if (currentRaw == currentSnapshotRaw) {
                        preSealedKeys[it.providerId] ?: sealApiKey(base.apiKey, previousCipher[it.providerId])
                    } else {
                        sealApiKey(base.apiKey, previousCipher[it.providerId])
                    }
                    base.copy(apiKey = sealedKey)
                }
                prefs[SettingsStore.Keys.PROVIDER_CONFIGS] = lenientJson.encodeToString(
                    ListSerializer(StoredProviderConfig.serializer()),
                    stored
                )
                savedSnapshot = stored
            }
            if (!collided) break
            currentSnapshotRaw = collidedRaw
        }
        savedSnapshot?.let { lastGoodProviderConfigs = it }
    }

    /**
     * 读取所有供应商的多 Key 池。密钥解密失败时该条 secret 返回空串，不回写覆盖原密文。
     * 旧版本没有 api_key_pools 键时自然返回空列表，不涉及 Room/schema 迁移。
     */
    suspend fun SettingsStore.providerKeyPools(): List<ProviderKeyPool> = withContext(Dispatchers.Default) {
        // 逐条解密 Key（Keystore）+ JSON 解码，不能留在调用方的主线程上
        val prefs = context.dataStore.data.first()
        val encoded = prefs[SettingsStore.Keys.API_KEY_POOLS].orEmpty()
        val stored = if (encoded.isBlank()) emptyList() else runCatching {
            lenientJson.decodeFromString(ListSerializer(StoredProviderKeyPool.serializer()), encoded)
        }.getOrDefault(emptyList())
        val result = stored.map { pool ->
            ProviderKeyPool(
                providerId = pool.providerId,
                strategy = parseKeyPoolStrategy(pool.strategy),
                entries = pool.entries.map { entry ->
                    val decryptedSecret = readApiKey(entry.secret)
                    ApiKeyEntry(
                        id = entry.id,
                        label = entry.label,
                        secret = decryptedSecret,
                        enabled = entry.enabled,
                        priority = entry.priority,
                        createdAtEpochMs = entry.createdAtEpochMs,
                        // 不能只凭密文字符串非空就向 UI 宣称“已配置”：
                        // Keystore 丢失/密文解密失败时，运行时拿到的是空串，必须提示用户重新录入。
                        hasSecret = decryptedSecret.isNotBlank(),
                        health = entry.health
                    )
                }
            )
        }.toMutableList()

        // 无显式有效池时，把原有供应商单 Key 作为池的第一项；升级用户无需重新粘贴 Key。
        // 关键：备份恢复后会留下「条目都在但 secret 全空」的占位池；若用户在配置页重填了有效单 Key，
        // 不得被空占位池永久遮蔽，因此仅把「至少有一条有效密钥」的池视为 effectivePoolIds。
        val effectivePoolIds = result
            .filter { pool -> pool.entries.any { it.secret.isNotBlank() } }
            .map { it.providerId }
            .toSet()
        val configs = decodeStoredConfigsForRead(prefs[SettingsStore.Keys.PROVIDER_CONFIGS])
        configs.forEach { config ->
            if (config.providerId in effectivePoolIds) return@forEach
            val rawSecret = config.apiKey.takeIf { it.isNotBlank() }
                ?: prefs[SettingsStore.Keys.API_KEY].takeIf { prefs[SettingsStore.Keys.PROVIDER_ID] == config.providerId && !it.isNullOrBlank() }
                ?: return@forEach
            val decryptedSecret = readApiKey(rawSecret)
            if (decryptedSecret.isNotBlank()) {
                result.removeAll { it.providerId == config.providerId }
                result += ProviderKeyPool(
                    providerId = config.providerId,
                    entries = listOf(ApiKeyEntry(
                        id = LEGACY_PRIMARY_KEY_ID,
                        label = "",
                        secret = decryptedSecret,
                        hasSecret = true
                    ))
                )
            } else if (result.none { it.providerId == config.providerId }) {
                result += ProviderKeyPool(
                    providerId = config.providerId,
                    entries = listOf(ApiKeyEntry(
                        id = LEGACY_PRIMARY_KEY_ID,
                        label = "",
                        secret = "",
                        hasSecret = false
                    ))
                )
            }
        }
        val activeId = prefs[SettingsStore.Keys.PROVIDER_ID].orEmpty()
        if (activeId.isNotBlank() && activeId !in effectivePoolIds && result.none { it.providerId == activeId && it.entries.any { e -> e.secret.isNotBlank() } }) {
            val rawSecret = prefs[SettingsStore.Keys.API_KEY].orEmpty()
            if (rawSecret.isNotBlank()) {
                val decryptedSecret = readApiKey(rawSecret)
                if (decryptedSecret.isNotBlank()) {
                    result.removeAll { it.providerId == activeId }
                    result += ProviderKeyPool(
                        providerId = activeId,
                        entries = listOf(ApiKeyEntry(
                            id = LEGACY_PRIMARY_KEY_ID,
                            label = "",
                            secret = decryptedSecret,
                            hasSecret = true
                        ))
                    )
                } else if (result.none { it.providerId == activeId }) {
                    result += ProviderKeyPool(
                        providerId = activeId,
                        entries = listOf(ApiKeyEntry(
                            id = LEGACY_PRIMARY_KEY_ID,
                            label = "",
                            secret = "",
                            hasSecret = false
                        ))
                    )
                }
            }
        }
        result
    }

    /**
     * 原子保存单个供应商的 Key 池；其它供应商池保持不变。
     * Key 明文仅在方法参数/运行时对象中短暂存在，写入前复用 writeApiKey 加密。
     */
    suspend fun SettingsStore.setProviderKeyPool(pool: ProviderKeyPool) {
        require(pool.providerId.isNotBlank()) { "providerId 不能为空" }
        require(pool.entries.map { it.id }.distinct().size == pool.entries.size) { "Key ID 不能重复" }
        require(pool.entries.all { it.id.isNotBlank() }) { "Key ID 不能为空" }
        // Keystore 加密移出 DataStore 写锁外执行，避免阻塞并发偏好读写。
        val snapshotPrefs = context.dataStore.data.first()
        val preEncryptedSecrets = pool.entries.mapNotNull { entry ->
            val cleaned = sanitizeApiKeyField(entry.secret)
            if (cleaned.isNotEmpty()) entry.id to writeApiKey(cleaned) else null
        }.toMap()
        val preEncryptedLegacyPrimary = decodeStoredConfigsForRead(snapshotPrefs[SettingsStore.Keys.PROVIDER_CONFIGS])
            .firstOrNull { it.providerId == pool.providerId }
            ?.apiKey?.takeIf { it.isNotBlank() }
            ?: snapshotPrefs[SettingsStore.Keys.API_KEY].takeIf { snapshotPrefs[SettingsStore.Keys.PROVIDER_ID] == pool.providerId && !it.isNullOrBlank() }
        val sealedLegacyPrimary = preEncryptedLegacyPrimary?.let { raw ->
            if (com.mobileagent.security.CryptoBox.isEncrypted(raw)) raw else writeApiKey(raw)
        }.orEmpty()
        put { prefs ->
            val existing = decodeKeyPoolsForWrite(prefs[SettingsStore.Keys.API_KEY_POOLS]).toMutableList()
            // 对 UI 脱敏快照中的空 secret，原样保留 DataStore 里的旧密文。
            // Keystore 暂时不可用时，解密会返回空串；不能因此覆盖掉仍可恢复的原密文。
            val previousSecrets = existing.firstOrNull { it.providerId == pool.providerId }
                ?.entries?.associate { it.id to it.secret }.orEmpty()
            val legacyPrimarySecret = decodeStoredConfigsForRead(prefs[SettingsStore.Keys.PROVIDER_CONFIGS])
                .firstOrNull { it.providerId == pool.providerId }
                ?.apiKey?.takeIf { it.isNotBlank() }
                ?: prefs[SettingsStore.Keys.API_KEY].takeIf { prefs[SettingsStore.Keys.PROVIDER_ID] == pool.providerId && !it.isNullOrBlank() }
            val stored = StoredProviderKeyPool(
                providerId = pool.providerId,
                strategy = pool.strategy.name,
                entries = pool.entries.map { entry ->
                    val secret = preEncryptedSecrets[entry.id]
                        ?: previousSecrets[entry.id]
                        ?: if (entry.id == LEGACY_PRIMARY_KEY_ID) sealedLegacyPrimary.ifEmpty { legacyPrimarySecret?.takeIf { com.mobileagent.security.CryptoBox.isEncrypted(it) }.orEmpty() } else ""
                    StoredApiKeyEntry(
                        id = entry.id,
                        label = entry.label.trim().take(80),
                        secret = secret,
                        enabled = entry.enabled,
                        priority = entry.priority,
                        createdAtEpochMs = entry.createdAtEpochMs,
                        health = entry.health
                    )
                }
            )
            val index = existing.indexOfFirst { it.providerId == pool.providerId }
            if (index >= 0) existing[index] = stored else existing.add(stored)
            prefs[SettingsStore.Keys.API_KEY_POOLS] = lenientJson.encodeToString(
                ListSerializer(StoredProviderKeyPool.serializer()), existing
            )
        }
    }

    /** 写入前严格解析 Key 池 JSON：非空但损坏时抛异常，避免覆写清空其余供应商的 Key 池。 */
    private fun decodeKeyPoolsForWrite(raw: String?): List<StoredProviderKeyPool> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            lenientJson.decodeFromString(ListSerializer(StoredProviderKeyPool.serializer()), raw)
        }.getOrElse { e ->
            throw IllegalStateException("Key 池配置损坏，已拒绝覆盖写入", e)
        }
    }

    /** 删除单个供应商的 Key 池；不会触碰原有单 Key 配置。 */
    suspend fun SettingsStore.removeProviderKeyPool(providerId: String) {
        put { prefs ->
            val existing = decodeKeyPoolsForWrite(prefs[SettingsStore.Keys.API_KEY_POOLS])
            val remaining = existing.filterNot { it.providerId == providerId }
            if (remaining.isEmpty()) prefs.remove(SettingsStore.Keys.API_KEY_POOLS)
            else prefs[SettingsStore.Keys.API_KEY_POOLS] = lenientJson.encodeToString(
                ListSerializer(StoredProviderKeyPool.serializer()), remaining
            )
        }
    }

    /** 仅更新健康元数据；不解密、不重加密、不触碰 secret。 */
    suspend fun SettingsStore.persistApiKeyPoolHealth(
        snapshot: Map<String, Map<String, StoredApiKeyHealth>>
    ) {
        if (snapshot.isEmpty()) return
        put { prefs ->
            val encoded = prefs[SettingsStore.Keys.API_KEY_POOLS].orEmpty()
            if (encoded.isBlank()) return@put
            val existing = runCatching {
                lenientJson.decodeFromString(ListSerializer(StoredProviderKeyPool.serializer()), encoded)
            }.getOrDefault(emptyList())
            if (existing.isEmpty()) return@put
            val updated = existing.map { pool ->
                val healthById = snapshot[pool.providerId] ?: return@map pool
                pool.copy(entries = pool.entries.map { entry ->
                    entry.copy(health = healthById[entry.id] ?: entry.health)
                })
            }
            prefs[SettingsStore.Keys.API_KEY_POOLS] = lenientJson.encodeToString(
                ListSerializer(StoredProviderKeyPool.serializer()), updated
            )
        }
    }

    /** 某供应商允许明文 `http://` 的主机列表（设置页回显用；坏 JSON 按空表）。 */
    suspend fun SettingsStore.providerCleartextHosts(providerId: String): List<String> =
        decodeStoredConfigsForRead(context.dataStore.data.first()[SettingsStore.Keys.PROVIDER_CONFIGS])
            .firstOrNull { it.providerId == providerId }
            ?.allowCleartextHosts
            ?: emptyList()

    /**
     * 写入某供应商的明文白名单（规范化后落库，只动这一个字段）。
     *
     * 条目不存在时补一条只带 providerId + 白名单的骨架：用户可能先配主机再填 Key，
     * 后续 `saveCurrentProviderInto` 会用完整槽位覆盖其余字段。
     */
    suspend fun SettingsStore.setProviderCleartextHosts(providerId: String, hosts: List<String>) {
        val normalized = normalizeCleartextHosts(hosts)
        put { prefs ->
            val stored = decodeStoredConfigsForWrite(prefs[SettingsStore.Keys.PROVIDER_CONFIGS]).toMutableList()
            val index = stored.indexOfFirst { it.providerId == providerId }
            if (index >= 0) {
                stored[index] = stored[index].copy(allowCleartextHosts = normalized)
            } else {
                stored.add(StoredProviderConfig(providerId = providerId, allowCleartextHosts = normalized))
            }
            prefs[SettingsStore.Keys.PROVIDER_CONFIGS] = lenientJson.encodeToString(
                ListSerializer(StoredProviderConfig.serializer()),
                stored
            )
        }
    }

    /** 用户自定义模型能力覆盖 JSON（1.23.34）；空串 = 清除覆盖。 */
    suspend fun SettingsStore.setModelCapabilityOverrides(value: String) = put(SettingsStore.Keys.MODEL_CAPABILITY_OVERRIDES, value)

    /**
     * 写入任务级模型覆盖（1.23.85）：键为 [com.mobileagent.model.ModelTask] 常量，
     * 值为模型引用串（`providerId@model` 或纯模型名）。
     *
     * 空 map 落空串而不是 `"{}"`（见 [encodeTaskModelOverrides]）：整表清除只需
     * `setTaskModelOverrides(emptyMap())`，读回同样是空 map，语义上没有「清了一半」的状态。
     * 键/值里的空白在这里统一 trim 掉，避免 `" summary"` 这种脏键让覆盖静默失效。
     */
    suspend fun SettingsStore.setTaskModelOverrides(value: Map<String, String>) =
        put(SettingsStore.Keys.TASK_MODEL_OVERRIDES, encodeTaskModelOverrides(value))

    suspend fun SettingsStore.setFallbackModel(value: String) = put(SettingsStore.Keys.FALLBACK_MODEL, value)

    suspend fun SettingsStore.setImageModel(value: String) = put(SettingsStore.Keys.IMAGE_MODEL, value)
    suspend fun SettingsStore.setVideoModel(value: String) = put(SettingsStore.Keys.VIDEO_MODEL, value)

    suspend fun SettingsStore.setInputPricePerM(value: Double) = put(SettingsStore.Keys.INPUT_PRICE_PER_M, value)

    suspend fun SettingsStore.setOutputPricePerM(value: Double) = put(SettingsStore.Keys.OUTPUT_PRICE_PER_M, value)

    suspend fun SettingsStore.setFavoriteModels(value: List<String>) =
        put { it[SettingsStore.Keys.FAVORITE_MODELS] = value.joinToString(",") }

    /**
     * 收藏切换的原子读改写（1.23.74）：「读 settings.first() → 算 → setFavoriteModels」的旧写法
     * 在连点两次时会拿到同一份旧值，后写覆盖前写（表现为丢一次收藏）。这里在单次 DataStore
     * 事务内完成读、切换与写回，DataStore 的事务本身串行，不再有覆盖窗口。
     */
    suspend fun SettingsStore.toggleFavoriteModel(id: String) = put { prefs ->
        val current = com.mobileagent.model.FavoriteModels
            .decode(prefs[SettingsStore.Keys.FAVORITE_MODELS])
        prefs[SettingsStore.Keys.FAVORITE_MODELS] = com.mobileagent.model.FavoriteModels
            .encode(com.mobileagent.model.FavoriteModels.toggle(current, id))
    }
