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
import com.mobileagent.model.encodeRecallPresets
import com.mobileagent.model.decodeMemoryCategoryOrder
import com.mobileagent.model.decodeMemoryTriggers
import com.mobileagent.model.encodeMemoryCategoryOrder
import com.mobileagent.model.encodeMemoryTriggers
import com.mobileagent.model.applyQuickStartDefaults
import com.mobileagent.model.parseKeyPoolStrategy
import com.mobileagent.model.normalizeCleartextHosts
import com.mobileagent.model.toProviderConfig
import com.mobileagent.model.toStoredProviderConfig
import com.mobileagent.model.encodeQuickPrompts
import com.mobileagent.model.decodeQuickPrompts
import com.mobileagent.model.encodeToolSet
import com.mobileagent.model.normalizeQuickPrompts
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * SettingsStore 的 Integration 域扩展（WP-2.3 纯搬家，存储键与格式不变）。
 * 跨文件共享的 helper 仅放宽到 internal；调用形式与拆分类成员完全一致。
 */

    suspend fun SettingsStore.setGithubToken(value: String) {
        val encoded = if (value.isBlank()) "" else withContext(kotlinx.coroutines.Dispatchers.Default) {
            writeApiKey(value)
        }
        put(SettingsStore.Keys.GITHUB_TOKEN, encoded)
    }

    suspend fun SettingsStore.setGithubLogin(value: String) = put(SettingsStore.Keys.GITHUB_LOGIN, value)

    suspend fun SettingsStore.setGithubName(value: String) = put(SettingsStore.Keys.GITHUB_NAME, value)

    suspend fun SettingsStore.setGithubClientId(value: String) = put(SettingsStore.Keys.GITHUB_CLIENT_ID, value)
