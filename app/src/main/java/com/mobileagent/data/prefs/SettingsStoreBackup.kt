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
 * SettingsStore 的 Backup 域扩展（WP-2.3 纯搬家，存储键与格式不变）。
 * 跨文件共享的 helper 仅放宽到 internal；调用形式与拆分类成员完全一致。
 */

    /** 导出当前全部偏好（键名 → 带类型前缀的字符串），用于备份。 */
    suspend fun SettingsStore.snapshotPreferences(): Map<String, String> =
        context.dataStore.data.first().asMap()
            .mapNotNull { (key, value) -> encodePrefValue(value)?.let { key.name to it } }
            .toMap()

    /** 用备份内容整体覆盖偏好（未包含的键保持原样）。 */
    suspend fun SettingsStore.restorePreferences(values: Map<String, String>) {
        put { prefs ->
            values.forEach { (name, encoded) -> applyPrefValue(prefs, name, encoded) }
        }
    }
