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
import com.mobileagent.model.AppearanceLimits
import com.mobileagent.model.ThemeMode
import com.mobileagent.model.ThemePalette
import com.mobileagent.model.ThemeSettings
import com.mobileagent.model.ThemeCustomPalette
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * SettingsStore 的 Appearance 域扩展（WP-2.3 纯搬家，存储键与格式不变）。
 * 跨文件共享的 helper 仅放宽到 internal；调用形式与拆分类成员完全一致。
 */

    val SettingsStore.themeSettings: Flow<ThemeSettings> get() = context.dataStore.data.map { prefs ->
        ThemeSettings(
            mode = ThemeMode.fromName(prefs[SettingsStore.Keys.THEME_MODE]),
            palette = ThemePalette.fromName(prefs[SettingsStore.Keys.THEME_PALETTE]),
            customPalette = prefs[SettingsStore.Keys.THEME_CUSTOM_PALETTE]?.let { encoded ->
                runCatching { lenientJson.decodeFromString(ThemeCustomPalette.serializer(), encoded) }.getOrNull()
            } ?: ThemeCustomPalette(),
            dynamicColor = prefs[SettingsStore.Keys.DYNAMIC_COLOR] ?: false,
            amoled = prefs[SettingsStore.Keys.THEME_AMOLED] ?: false,
            smoothStream = prefs[SettingsStore.Keys.THEME_SMOOTH_STREAM] ?: false,
            showModelName = prefs[SettingsStore.Keys.SHOW_MODEL_NAME] ?: true,
            showTimestamp = prefs[SettingsStore.Keys.SHOW_TIMESTAMP] ?: true,
            showMessageMeta = prefs[SettingsStore.Keys.SHOW_MESSAGE_META] ?: true,
            showTaskProgress = prefs[SettingsStore.Keys.SHOW_TASK_PROGRESS] ?: true,
            showUserAvatar = prefs[SettingsStore.Keys.SHOW_USER_AVATAR] ?: true,
            bubbleOpacity = AppearanceLimits.clampBubbleOpacity(prefs[SettingsStore.Keys.BUBBLE_OPACITY] ?: 1f),
            chatFontScale = AppearanceLimits.clampChatFontScale(prefs[SettingsStore.Keys.CHAT_FONT_SCALE] ?: 1f),
            autoConvertLongTextToDoc = prefs[SettingsStore.Keys.AUTO_CONVERT_LONG_TEXT_TO_DOC] ?: false,
            longTextToDocThreshold = AppearanceLimits.clampLongTextToDocThreshold(
                prefs[SettingsStore.Keys.LONG_TEXT_TO_DOC_THRESHOLD]
                    ?: AppearanceLimits.DEFAULT_LONG_TEXT_TO_DOC_THRESHOLD
            )
        )
    }

    suspend fun SettingsStore.setThemeMode(mode: ThemeMode) = put(SettingsStore.Keys.THEME_MODE, mode.name)

    /** 用户主动选品牌配色时关闭动态色，避免预设被系统壁纸色覆盖。 */
    suspend fun SettingsStore.setThemePalette(palette: ThemePalette) = put {
        it[SettingsStore.Keys.THEME_PALETTE] = palette.name
        it[SettingsStore.Keys.DYNAMIC_COLOR] = false
    }

    /** 只新增一个隔离的外观偏好键；不改变任何业务设置或数据结构。 */
    suspend fun SettingsStore.setCustomThemePalette(palette: ThemeCustomPalette) = put {
        it[SettingsStore.Keys.THEME_CUSTOM_PALETTE] = lenientJson.encodeToString(ThemeCustomPalette.serializer(), palette)
        it[SettingsStore.Keys.THEME_PALETTE] = ThemePalette.CUSTOM.name
        it[SettingsStore.Keys.DYNAMIC_COLOR] = false
    }

    suspend fun SettingsStore.setDynamicColor(enabled: Boolean) = put(SettingsStore.Keys.DYNAMIC_COLOR, enabled)

    suspend fun SettingsStore.setAmoled(enabled: Boolean) = put(SettingsStore.Keys.THEME_AMOLED, enabled)

    suspend fun SettingsStore.setSmoothStream(enabled: Boolean) = put(SettingsStore.Keys.THEME_SMOOTH_STREAM, enabled)

    suspend fun SettingsStore.setShowModelName(value: Boolean) = put(SettingsStore.Keys.SHOW_MODEL_NAME, value)

    suspend fun SettingsStore.setShowTimestamp(value: Boolean) = put(SettingsStore.Keys.SHOW_TIMESTAMP, value)

    suspend fun SettingsStore.setShowMessageMeta(value: Boolean) = put(SettingsStore.Keys.SHOW_MESSAGE_META, value)

    suspend fun SettingsStore.setShowTaskProgress(value: Boolean) =
        put(SettingsStore.Keys.SHOW_TASK_PROGRESS, value)

    suspend fun SettingsStore.setShowUserAvatar(value: Boolean) = put(SettingsStore.Keys.SHOW_USER_AVATAR, value)

    suspend fun SettingsStore.setBubbleOpacity(value: Float) =
        put { it[SettingsStore.Keys.BUBBLE_OPACITY] = AppearanceLimits.clampBubbleOpacity(value) }

    suspend fun SettingsStore.setChatFontScale(value: Float) =
        put { it[SettingsStore.Keys.CHAT_FONT_SCALE] = AppearanceLimits.clampChatFontScale(value) }

    suspend fun SettingsStore.setAutoConvertLongTextToDoc(value: Boolean) =
        put(SettingsStore.Keys.AUTO_CONVERT_LONG_TEXT_TO_DOC, value)

    suspend fun SettingsStore.setLongTextToDocThreshold(value: Int) =
        put(
            SettingsStore.Keys.LONG_TEXT_TO_DOC_THRESHOLD,
            AppearanceLimits.clampLongTextToDocThreshold(value)
        )
