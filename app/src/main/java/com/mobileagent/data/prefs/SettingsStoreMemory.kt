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
import com.mobileagent.data.repo.MemoryRecallConfig
import com.mobileagent.model.RecallPreset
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
 * SettingsStore 的 Memory 域扩展（WP-2.3 纯搬家，存储键与格式不变）。
 * 跨文件共享的 helper 仅放宽到 internal；调用形式与拆分类成员完全一致。
 */

    suspend fun SettingsStore.setAutoMemory(value: Boolean) = put(SettingsStore.Keys.AUTO_MEMORY, value)

    // ---- 记忆检索配置（1.19.0） ----
    // 单独读一道 dataStore 而不挂在 [settings] 大对象上：检索配置只在「选记忆」时用，
    // 没必要让每次 settings 变更都重新解码这两段 JSON。

    /** 当前记忆检索配置（类别顺序 / 触发词 / TopK / 每类配额 / 字符预算），坏 JSON 退回默认值。 */
    suspend fun SettingsStore.memoryRecallConfig(): MemoryRecallConfig {
        val prefs = context.dataStore.data.first()
        return MemoryRecallConfig(
            categoryOrder = decodeMemoryCategoryOrder(prefs[SettingsStore.Keys.MEMORY_CATEGORY_ORDER]),
            triggers = decodeMemoryTriggers(prefs[SettingsStore.Keys.MEMORY_TRIGGERS]),
            topK = prefs[SettingsStore.Keys.MEMORY_TOP_K] ?: MemoryRecallConfig.DEFAULT_TOP_K,
            perCategoryQuota = prefs[SettingsStore.Keys.MEMORY_PER_CATEGORY_QUOTA]
                ?: MemoryRecallConfig.DEFAULT_PER_CATEGORY_QUOTA,
            // 缺键回退默认值：这个字段此前没有存储，老用户升级后拿到的是与旧行为一致的 800。
            budgetChars = prefs[SettingsStore.Keys.MEMORY_BUDGET_CHARS]
                ?: MemoryRecallConfig.DEFAULT_BUDGET_CHARS
        )
    }

    suspend fun SettingsStore.setMemoryCategoryOrder(order: List<String>) = put(SettingsStore.Keys.MEMORY_CATEGORY_ORDER, encodeMemoryCategoryOrder(order))

    suspend fun SettingsStore.setMemoryTriggers(triggers: Map<String, List<String>>) = put(SettingsStore.Keys.MEMORY_TRIGGERS, encodeMemoryTriggers(triggers))

    suspend fun SettingsStore.setMemoryTopK(value: Int) = put(SettingsStore.Keys.MEMORY_TOP_K, value.coerceIn(MemoryRecallConfig.TOP_K_RANGE))

    suspend fun SettingsStore.setMemoryPerCategoryQuota(value: Int) = put(SettingsStore.Keys.MEMORY_PER_CATEGORY_QUOTA, value.coerceIn(MemoryRecallConfig.PER_CATEGORY_QUOTA_RANGE))

    /**
     * 注入字符预算（1.23.99）。
     *
     * 值域见 [MemoryRecallConfig.BUDGET_RANGE]：下限 200 是因为再低会被固定开销吃光，
     * 变成「一条都注不进去」，比不设更糟；上限 8000 是「一条长记忆 + 若干短条目」的
     * 实际上限，再往上该考虑精简记忆本身而不是放行更大的注入块。
     */
    suspend fun SettingsStore.setMemoryBudgetChars(value: Int) =
        put(SettingsStore.Keys.MEMORY_BUDGET_CHARS, value.coerceIn(MemoryRecallConfig.BUDGET_RANGE))

    /** 保存模板列表（1.19.3）。 */
    suspend fun SettingsStore.setRecallPresets(presets: List<RecallPreset>) = put(SettingsStore.Keys.RECALL_PRESETS, encodeRecallPresets(presets))

    /**
     * 激活一套模板：把模板内容**复制进**实际的检索配置，并记下激活的 id。
     *
     * 复制而不是「运行时再查模板」是有意的：记忆检索是每轮对话都会走的路径，
     * 环节越少越不容易出现「模板改了但没生效」。模板只是预置值。
     */
    suspend fun SettingsStore.activateRecallPreset(preset: RecallPreset) = put {
        it[SettingsStore.Keys.MEMORY_CATEGORY_ORDER] = encodeMemoryCategoryOrder(preset.categoryOrder)
        it[SettingsStore.Keys.MEMORY_TRIGGERS] = encodeMemoryTriggers(preset.triggers)
        it[SettingsStore.Keys.MEMORY_TOP_K] = preset.topK.coerceIn(MemoryRecallConfig.TOP_K_RANGE)
        it[SettingsStore.Keys.MEMORY_PER_CATEGORY_QUOTA] = preset.perCategoryQuota.coerceIn(MemoryRecallConfig.PER_CATEGORY_QUOTA_RANGE)
        // 预算也要跟着模板走（1.23.99）：少写这一行，激活任何模板都会把用户手调的
        // 字符预算静默打回默认值，而界面上看不出发生过什么。
        it[SettingsStore.Keys.MEMORY_BUDGET_CHARS] = preset.budgetChars.coerceIn(MemoryRecallConfig.BUDGET_RANGE)
        it[SettingsStore.Keys.ACTIVE_RECALL_PRESET] = preset.id
    }

    /** 取消激活：只清标记，当前配置原样保留（用户手调过的不该被回滚）。 */
    suspend fun SettingsStore.clearActiveRecallPreset() = put(SettingsStore.Keys.ACTIVE_RECALL_PRESET, "")
