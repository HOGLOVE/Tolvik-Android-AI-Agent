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
import com.mobileagent.model.Verbosity
import com.mobileagent.model.Defaults
import com.mobileagent.model.applyQuickStartDefaults
import com.mobileagent.model.PerfMode
import com.mobileagent.model.parseKeyPoolStrategy
import com.mobileagent.model.normalizeCleartextHosts
import com.mobileagent.model.toProviderConfig
import com.mobileagent.model.toStoredProviderConfig
import com.mobileagent.model.QuickPrompt
import com.mobileagent.model.SttEngine
import com.mobileagent.model.encodeQuickPrompts
import com.mobileagent.model.decodeQuickPrompts
import com.mobileagent.model.encodeSidecarEnabled
import com.mobileagent.model.decodeSidecarEnabled
import com.mobileagent.model.encodeSidecarPrompts
import com.mobileagent.model.decodeSidecarPrompts
import com.mobileagent.agent.sidecar.SidecarKind
import com.mobileagent.model.encodeToolSet
import com.mobileagent.model.normalizeQuickPrompts
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolTransportPreference
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * SettingsStore 的 Agent 域扩展（WP-2.3 纯搬家，存储键与格式不变）。
 * 跨文件共享的 helper 仅放宽到 internal；调用形式与拆分类成员完全一致。
 */

    suspend fun SettingsStore.setThinkingLevel(level: ThinkingLevel) =
        put { it[SettingsStore.Keys.THINKING_LEVEL] = level.name }

    suspend fun SettingsStore.setVerbosity(level: Verbosity) =
        put { it[SettingsStore.Keys.VERBOSITY] = level.name }

    suspend fun SettingsStore.setPerfMode(mode: PerfMode) =
        put { it[SettingsStore.Keys.PERF_MODE] = mode.name }

    /**
     * 联网总开关。开启时原子地把联网工具加入工具启用集合——
     * 工具名只是预授权，真正的联网访问仍由 searchEnabled 在执行层硬门控（T07）。
     * 关闭时不清除工具名，保留用户的工具偏好。
     */
    suspend fun SettingsStore.setSearchEnabled(enabled: Boolean) = put {
        it[SettingsStore.Keys.SEARCH_ENABLED] = enabled
        if (enabled) {
            it[SettingsStore.Keys.ENABLED_TOOLS] = (it[SettingsStore.Keys.ENABLED_TOOLS] ?: emptySet()) +
                setOf(Defaults.WEB_SEARCH_TOOL, Defaults.READ_URL_TOOL)
        }
    }

    /** 首选 Read URL 适配器 id；空串 = 按能力优先级自动选择。 */
    suspend fun SettingsStore.setPreferredReadUrlAdapter(adapterId: String) =
        put { it[SettingsStore.Keys.PREFERRED_READ_URL_ADAPTER] = adapterId.trim() }

    suspend fun SettingsStore.setToolTransportPreference(value: ToolTransportPreference) =
        put { it[SettingsStore.Keys.TOOL_TRANSPORT_PREFERENCE] = value.name }

    suspend fun SettingsStore.setTemperature(value: Double) = put(SettingsStore.Keys.TEMPERATURE, value)

    suspend fun SettingsStore.setMaxToolRounds(value: Int) = put(SettingsStore.Keys.MAX_ROUNDS, value)

    suspend fun SettingsStore.setStreamEnabled(value: Boolean) = put(SettingsStore.Keys.STREAM, value)

    suspend fun SettingsStore.setSystemPrompt(value: String) = put(SettingsStore.Keys.SYSTEM_PROMPT, value)

    suspend fun SettingsStore.setActivePersonaId(value: Long) = put(SettingsStore.Keys.ACTIVE_PERSONA, value)

    /** 20→21 存量会话回填是否已做过（幂等开关，见 [SettingsStore.Keys.PERSONA_BACKFILL_V21]）。 */
    suspend fun SettingsStore.personaBackfillDone(): Boolean =
        context.dataStore.data.first()[SettingsStore.Keys.PERSONA_BACKFILL_V21] ?: false

    suspend fun SettingsStore.markPersonaBackfillDone() = put(SettingsStore.Keys.PERSONA_BACKFILL_V21, true)

    suspend fun SettingsStore.setSubAgentModel(value: String) = put(SettingsStore.Keys.SUB_AGENT_MODEL, value)

    suspend fun SettingsStore.setSubAgentTools(names: Set<String>) =
        put { it[SettingsStore.Keys.SUB_AGENT_TOOLS] = encodeToolSet(names) }

    /** 子代理工具回到「跟随全局」（清空覆盖，而不是写一个空集合）。 */
    suspend fun SettingsStore.inheritSubAgentTools() = put(SettingsStore.Keys.SUB_AGENT_TOOLS, "")

    suspend fun SettingsStore.setSubAgentMaxRounds(value: Int) = put(SettingsStore.Keys.SUB_AGENT_MAX_ROUNDS, value)

    suspend fun SettingsStore.setSubAgentConcurrency(value: Int) = put(SettingsStore.Keys.SUB_AGENT_CONCURRENCY, value)

    /** 团队总 token 软预算；0 = 不限。低于 TeamPolicy.MIN_BUDGET_TOKENS 的输入由 Runner 统一抬高。 */
    suspend fun SettingsStore.setSubAgentTeamBudget(value: Int) = put(SettingsStore.Keys.SUB_AGENT_TEAM_BUDGET, value)

    /** 写入角色模板列表（编码成 JSON；空列表存空串）。 */
    suspend fun SettingsStore.setSubAgentRoles(roles: List<com.mobileagent.agent.SubAgentRole>) = put(SettingsStore.Keys.SUB_AGENT_ROLES, com.mobileagent.agent.encodeSubAgentRoles(roles))

    suspend fun SettingsStore.setAutoCompress(value: Boolean) = put(SettingsStore.Keys.AUTO_COMPRESS, value)

    suspend fun SettingsStore.setContextWindowTokens(value: Int) = put(SettingsStore.Keys.CONTEXT_WINDOW_TOKENS, value)

    /** 每日 token 预算上限（0 = 不限）。 */
    suspend fun SettingsStore.setDailyTokenLimit(value: Long) = put(SettingsStore.Keys.DAILY_TOKEN_LIMIT, value)

    /** 每会话 token 预算上限（0 = 不限）。 */
    suspend fun SettingsStore.setSessionTokenLimit(value: Long) = put(SettingsStore.Keys.SESSION_TOKEN_LIMIT, value)

    /** 每日费用上限（美元，0 = 不限）。 */
    suspend fun SettingsStore.setDailyCostLimitUsd(value: Double) = put(SettingsStore.Keys.DAILY_COST_LIMIT_USD, value)

    suspend fun SettingsStore.setShellAllowlist(value: String) = put(SettingsStore.Keys.SHELL_ALLOWLIST, value)

    suspend fun SettingsStore.setConfirmHighRisk(value: Boolean) = put(SettingsStore.Keys.CONFIRM_HIGH_RISK, value)

    /** 插件工具 schema 懒加载开关（默认关，保持向后兼容）。 */
    suspend fun SettingsStore.setLazyPluginSchemas(value: Boolean) = put(SettingsStore.Keys.LAZY_PLUGIN_SCHEMAS, value)

    /** 是否把宿主共享存储挂到容器 /sdcard。 */
    suspend fun SettingsStore.setMountSdcard(value: Boolean) = put(SettingsStore.Keys.MOUNT_SDCARD, value)

    suspend fun SettingsStore.setDeviceVision(value: Boolean) = put(SettingsStore.Keys.DEVICE_VISION, value)

    suspend fun SettingsStore.setRootChannel(value: Boolean) = put(SettingsStore.Keys.ROOT_CHANNEL, value)

    suspend fun SettingsStore.setVoiceSttEngine(value: SttEngine) = put(SettingsStore.Keys.VOICE_STT_ENGINE, value.name)

    suspend fun SettingsStore.setSttModel(value: String) = put(SettingsStore.Keys.STT_MODEL, value)

    /** 会话快捷提示词整体写回（列表短，不必做单条增删）。 */
    suspend fun SettingsStore.setQuickPrompts(value: List<QuickPrompt>) =
        put { it[SettingsStore.Keys.QUICK_PROMPTS] = encodeQuickPrompts(normalizeQuickPrompts(value)) }

    /**
     * 单个旁路能力开关（P2 第 1 步）。
     *
     * 在 edit 块内读现值再写回：四项可能被并发改（设置页 + settings 工具），
     * 读-改-写放在同一事务里才不会丢另一项的改动。
     */
    suspend fun SettingsStore.setSidecarEnabled(kind: SidecarKind, enabled: Boolean) =
        put { prefs ->
            val current = decodeSidecarEnabled(prefs[SettingsStore.Keys.SIDECAR_ENABLED])
            prefs[SettingsStore.Keys.SIDECAR_ENABLED] = encodeSidecarEnabled(current + (kind.key to enabled))
        }

    /**
     * 单个旁路能力的提示词覆盖；传空串（或全空白）= 清除覆盖，回退到内置默认。
     *
     * 清除用「删键」而不是「写空串」：落盘形态与「从没配过」一致，
     * 读回都是空 map，设置页不用为两种空态各写一套判断。
     */
    suspend fun SettingsStore.setSidecarPrompt(kind: SidecarKind, text: String) =
        put { prefs ->
            val current = decodeSidecarPrompts(prefs[SettingsStore.Keys.SIDECAR_PROMPTS])
            val next = if (text.isBlank()) current - kind.key else current + (kind.key to text)
            prefs[SettingsStore.Keys.SIDECAR_PROMPTS] = encodeSidecarPrompts(next)
        }

    /** 旁路能力开关表整体写回（P2 第 1 步）；空 map = 全部回默认语义（缺 key = 开启）。 */
    suspend fun SettingsStore.setSidecarEnabledMap(value: Map<String, Boolean>) =
        put { it[SettingsStore.Keys.SIDECAR_ENABLED] = encodeSidecarEnabled(value) }

    /** 旁路提示词覆盖表整体写回；空白值由 encodeSidecarPrompts 丢弃，落盘形态与「没配过」一致。 */
    suspend fun SettingsStore.setSidecarPromptsMap(value: Map<String, String>) =
        put { it[SettingsStore.Keys.SIDECAR_PROMPTS] = encodeSidecarPrompts(value) }

    /** browser_act 的 eval 开关（P5，默认关）。 */
    suspend fun SettingsStore.setBrowserEvalEnabled(value: Boolean) = put(SettingsStore.Keys.BROWSER_EVAL, value)

    suspend fun SettingsStore.setEnabledTools(names: Set<String>) = put(SettingsStore.Keys.ENABLED_TOOLS, names)

    /** 原子增删：避免「读旧值 → 算新值 → 整体写回」在并发时丢更新。 */
    suspend fun SettingsStore.addEnabledTools(names: Set<String>) =
        put { it[SettingsStore.Keys.ENABLED_TOOLS] = (it[SettingsStore.Keys.ENABLED_TOOLS] ?: emptySet()) + names }

    suspend fun SettingsStore.removeEnabledTools(names: Set<String>) =
        put { it[SettingsStore.Keys.ENABLED_TOOLS] = (it[SettingsStore.Keys.ENABLED_TOOLS] ?: emptySet()) - names }

    /** 原子迁移工具名：在单次 edit 事务内基于最新集合删旧加新，不覆盖并发开关修改。 */
    suspend fun SettingsStore.migrateEnabledTools(remove: Set<String>, add: Set<String>) =
        put {
            val current = it[SettingsStore.Keys.ENABLED_TOOLS] ?: emptySet()
            it[SettingsStore.Keys.ENABLED_TOOLS] = (current - remove) + add
        }

    /** 单个工具开关：同样在 edit 块内读现值，避免读-改-写丢更新。 */
    suspend fun SettingsStore.setToolEnabled(name: String, enabled: Boolean) =
        put {
            val current = it[SettingsStore.Keys.ENABLED_TOOLS] ?: emptySet()
            it[SettingsStore.Keys.ENABLED_TOOLS] = if (enabled) current + name else current - name
        }

    val SettingsStore.toolsVersion: Flow<Int> get() = context.dataStore.data.map { it[SettingsStore.Keys.TOOLS_VERSION] ?: 0 }

    suspend fun SettingsStore.setToolsVersion(value: Int) = put(SettingsStore.Keys.TOOLS_VERSION, value)

    suspend fun SettingsStore.setToolPermission(permission: ToolPermission) =
        put { it[SettingsStore.Keys.TOOL_PERMISSION] = permission.name }

    // ---- WP-3.2 模型参数预设 ----
    val SettingsStore.chatParamPresetsRaw: Flow<String>
        get() = context.dataStore.data.map { it[SettingsStore.Keys.CHAT_PARAM_PRESETS] ?: "" }

    val SettingsStore.chatParamBindingsRaw: Flow<String>
        get() = context.dataStore.data.map { it[SettingsStore.Keys.CHAT_PARAM_BINDINGS] ?: "" }

    suspend fun SettingsStore.setChatParamPresets(value: String) =
        put(SettingsStore.Keys.CHAT_PARAM_PRESETS, value)

    suspend fun SettingsStore.setChatParamBindings(value: String) =
        put(SettingsStore.Keys.CHAT_PARAM_BINDINGS, value)
