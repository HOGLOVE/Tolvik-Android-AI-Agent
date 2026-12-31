package com.mobileagent.agent.tools

import com.mobileagent.agent.sidecar.SidecarKind
import com.mobileagent.agent.sidecar.sidecarEnabledFor
import com.mobileagent.agent.stringArg
import com.mobileagent.data.prefs.*
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.ThemeCustomPalette
import kotlinx.coroutines.flow.first
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * 设置快照读取、脱敏与列表渲染协作者（从 [SettingsTool] 抽出）。
 */
internal class SettingsValueReader(
    private val settingsStore: SettingsStore,
    private val localBridge: LocalSettingsBridge?,
    private val encodeJson: Json
) {
    fun renderKeys(args: JsonObject): String {
        val query = args.stringArg("query").trim()
        val group = args.stringArg("group").trim()
        val filtered = SettingsPatch.filterSpecs(SettingsKeys.all, query = query, group = group)
        if (filtered.isEmpty()) {
            return "未找到匹配的设置键（query=${query.ifEmpty { "(无)" }}, group=${group.ifEmpty { "(无)" }}）"
        }
        return buildString {
            filtered.groupBy { it.group }.forEach { (grp, specs) ->
                append("## $grp\n")
                specs.forEach { spec ->
                    val patchTag = when {
                        spec.key in SettingsPatch.objectJsonKeys -> ", 支持patch对象"
                        spec.key in SettingsPatch.arrayJsonKeys -> ", 支持patch数组"
                        else -> ""
                    }
                    append("${spec.key} (${spec.typeLabel}, ${spec.level.label}$patchTag) — ${spec.description}\n")
                }
            }
            append("\n等级说明：auto=直接写；confirm=弹确认卡片后写；propose=权限/凭证类，需去设置页手动改。")
        }
    }

    suspend fun renderValues(args: JsonObject): String {
        val values = maskedValues()
        val requested = SettingsPatch.parseRequestedKeys(
            singleKey = args.stringArg("key"),
            keysArg = args.stringArg("keys")
        )
        if (requested.isNotEmpty()) {
            return buildString {
                requested.forEach { key ->
                    val spec = SettingsKeys.spec(key)
                    if (spec == null) {
                        append("$key = (未知设置项)\n")
                    } else {
                        val raw = values[key].orEmpty()
                        append("$key = ${raw.ifEmpty { "(空)" }}\n")
                    }
                }
            }.trimEnd()
        }

        val groupFilter = args.stringArg("group").trim()
        val specs = SettingsPatch.filterSpecs(SettingsKeys.all, group = groupFilter)
        if (specs.isEmpty()) {
            return "未找到分组「$groupFilter」的设置项"
        }
        return buildString {
            specs.groupBy { it.group }.forEach { (group, groupSpecs) ->
                append("## $group\n")
                groupSpecs.forEach { spec ->
                    val raw = values[spec.key].orEmpty()
                    val shown = when {
                        raw.isEmpty() -> "(空)"
                        raw.length > 120 -> raw.take(120) + "…（用 action=get, key=${spec.key} 查完整值）"
                        else -> raw
                    }
                    append("${spec.key} = $shown\n")
                }
            }
        }
    }

    suspend fun maskedValues(): Map<String, String> {
        val raw = currentValues().toMutableMap()
        raw["api_key"] = raw["api_key"].orEmpty().let { if (it.isEmpty()) "(未配置)" else SettingsMasking.secret(it) }
        raw["github_token"] =
            raw["github_token"].orEmpty().let { if (it.isEmpty()) "(未配置)" else SettingsMasking.secret(it) }
        raw["extra_headers"] = SettingsMasking.headers(raw["extra_headers"].orEmpty())
        raw["provider_configs"] = summarizeProviders()
        return raw
    }

    suspend fun summarizeProviders(): String =
        SettingsMasking.providerSummary(settingsStore.settings.first().providerConfigs.map { it.providerId })

    suspend fun currentValues(): Map<String, String> {
        val s = settingsStore.settings.first()
        val t = settingsStore.themeSettings.first()
        val memory = settingsStore.memoryRecallConfig()
        val chatParamPresets = settingsStore.chatParamPresetsRaw.first()
        val chatParamBindings = settingsStore.chatParamBindingsRaw.first()
        val json = encodeJson
        fun list(values: List<String>): String =
            json.encodeToString(ListSerializer(String.serializer()), values)
        return mapOf(
            "model" to s.model,
            "temperature" to s.temperature.toString(),
            "max_tool_rounds" to s.maxToolRounds.toString(),
            "thinking_level" to s.thinkingLevel.name,
            "verbosity" to s.verbosity.name,
            "stream_enabled" to s.streamEnabled.toString(),
            "auto_compress" to s.autoCompress.toString(),
            "context_window_tokens" to s.contextWindowTokens.toString(),
            "fallback_model" to s.fallbackModel,
            "image_model" to s.imageModel,
            "video_model" to s.videoModel,
            "quick_model" to s.quickModel,
            "translate_model" to s.translateModel,
            "ocr_model" to s.ocrModel,
            "compress_model" to s.compressModel,
            "task_model_overrides" to json.encodeToString(
                MapSerializer(String.serializer(), String.serializer()), s.taskModelOverrides
            ),
            "sub_agent_model" to s.subAgentModel,
            "stt_model" to s.sttModel,
            "embedding_model" to s.embeddingModel,
            "auto_memory" to s.autoMemory.toString(),
            "memory_top_k" to memory.topK.toString(),
            "memory_per_category_quota" to memory.perCategoryQuota.toString(),
            "memory_budget_chars" to memory.budgetChars.toString(),
            "memory_category_order" to list(memory.categoryOrder),
            "memory_triggers" to json.encodeToString(
                MapSerializer(String.serializer(), ListSerializer(String.serializer())), memory.triggers
            ),
            "recall_presets" to s.recallPresets,
            "active_recall_preset" to s.activeRecallPresetId,
            "sub_agent_enabled" to ("spawn_agent" in s.enabledTools).toString(),
            "sub_agent_concurrency" to s.subAgentConcurrency.toString(),
            "sub_agent_max_rounds" to s.subAgentMaxRounds.toString(),
            "sub_agent_team_budget" to s.subAgentTeamBudget.toString(),
            "sub_agent_tools" to s.subAgentTools,
            "sub_agent_roles" to s.subAgentRoles,
            "app_language" to (localBridge?.readLanguage() ?: "(未接入)"),
            "theme_mode" to t.mode.name,
            "theme_palette" to t.palette.name,
            "custom_theme_palette" to json.encodeToString(ThemeCustomPalette.serializer(), t.customPalette),
            "dynamic_color" to t.dynamicColor.toString(),
            "amoled" to t.amoled.toString(),
            "smooth_stream" to t.smoothStream.toString(),
            "bubble_opacity" to t.bubbleOpacity.toString(),
            "chat_font_scale" to t.chatFontScale.toString(),
            "show_model_name" to t.showModelName.toString(),
            "show_timestamp" to t.showTimestamp.toString(),
            "show_message_meta" to t.showMessageMeta.toString(),
            "show_user_avatar" to t.showUserAvatar.toString(),
            "show_task_progress" to t.showTaskProgress.toString(),
            "system_prompt" to s.systemPrompt,
            "active_persona_id" to s.activePersonaId.toString(),
            "quick_prompts" to json.encodeToString(
                ListSerializer(com.mobileagent.model.QuickPrompt.serializer()), s.quickPrompts
            ),
            "sidecar_enabled" to json.encodeToString(
                MapSerializer(String.serializer(), Boolean.serializer()),
                SidecarKind.entries.associate { it.key to s.sidecarEnabledFor(it) }
            ),
            "sidecar_prompts" to json.encodeToString(
                MapSerializer(String.serializer(), String.serializer()),
                s.sidecarPrompts
            ),
            "favorite_models" to list(s.favoriteModels),
            "chat_param_presets" to chatParamPresets,
            "chat_param_bindings" to chatParamBindings,
            "daily_token_limit" to s.dailyTokenLimit.toString(),
            "session_token_limit" to s.sessionTokenLimit.toString(),
            "daily_cost_limit_usd" to s.dailyCostLimitUsd.toString(),
            "input_price_per_m" to s.inputPricePerM.toString(),
            "output_price_per_m" to s.outputPricePerM.toString(),
            "workspaces" to json.encodeToString(
                ListSerializer(com.mobileagent.model.StoredWorkspace.serializer()), s.workspaces
            ),
            "local_workspaces" to json.encodeToString(
                ListSerializer(com.mobileagent.model.LocalWorkspace.serializer()), s.localWorkspaces
            ),
            "active_workspace" to s.activeWorkspaceUri,
            "active_local_workspace_id" to s.activeLocalWorkspaceId,
            "perf_mode" to s.perfMode.name,
            "browser_eval_enabled" to s.browserEvalEnabled.toString(),
            "tool_transport_preference" to s.toolTransportPreference.name,
            "model_capability_overrides" to s.modelCapabilityOverrides,
            "voice_stt_engine" to s.voiceSttEngine.name,
            "lazy_plugin_schemas" to s.lazyPluginSchemas.toString(),
            "container_compat_mode" to (localBridge?.readContainerCompat()?.toString() ?: "(未接入)"),
            "mount_sdcard" to s.mountSdcard.toString(),
            "base_url" to s.baseUrl,
            "api_path" to s.apiPath,
            "extra_headers" to s.extraHeaders,
            "provider_id" to s.providerId,
            "api_key" to s.apiKey,
            "github_token" to s.githubToken,
            "github_client_id" to s.githubClientId,
            "github_login" to s.githubLogin,
            "github_name" to s.githubName,
            "provider_key_pool" to "（按供应商配置，敏感不展开）",
            "provider_cleartext_hosts" to "（按供应商配置）",
            "tool_permission" to s.toolPermission.name,
            "enabled_tools" to json.encodeToString(SetSerializer(String.serializer()), s.enabledTools),
            "shell_allowlist" to s.shellAllowlist,
            "root_channel" to s.rootChannel.toString(),
            "search_enabled" to s.searchEnabled.toString(),
            "preferred_read_url_adapter" to s.preferredReadUrlAdapter,
            "device_vision" to s.deviceVision.toString(),
            "confirm_high_risk" to s.confirmHighRisk.toString()
        )
    }

    fun readProviderConfigField(cfg: ProviderConfig, field: String): String = when (field) {
        "display_name" -> cfg.displayName
        "model" -> cfg.model
        "enabled" -> cfg.enabled.toString()
        "base_url" -> cfg.baseUrl
        "api_path" -> cfg.apiPath
        "extra_headers" -> cfg.extraHeaders
        "replay_reasoning" -> cfg.replayReasoning.toString()
        "image_base_url" -> cfg.imageBaseUrl
        "image_api_path" -> cfg.imageApiPath
        "video_base_url" -> cfg.videoBaseUrl
        "video_api_path" -> cfg.videoApiPath
        "video_result_path" -> cfg.videoResultPath
        "models", "add_models", "remove_models" -> cfg.models.joinToString(", ")
        else -> ""
    }
}
