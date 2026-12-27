package com.mobileagent.agent.tools

import com.mobileagent.data.prefs.*
import com.mobileagent.model.PerfMode
import com.mobileagent.model.QuickPrompt
import com.mobileagent.model.RecallPreset
import com.mobileagent.model.SttEngine
import com.mobileagent.model.ThemeCustomPalette
import com.mobileagent.model.ThemeMode
import com.mobileagent.model.ThemePalette
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.ToolTransportPreference
import com.mobileagent.model.Verbosity
import com.mobileagent.agent.SubAgentRole
import com.mobileagent.model.decodeSidecarEnabled
import com.mobileagent.model.decodeRecallPresets
import com.mobileagent.model.decodeSidecarPrompts
import kotlinx.coroutines.flow.first
import com.mobileagent.util.WireJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer

/**
 * 设置键 → 写入动作的注册表（1.23.40 阶段 3）。
 *
 * 为什么单独抽出来：此前「白名单」和「applyValue 的 when 分支」是两份手工维护的清单，
 * 新增设置项只要漏改一边，就会出现「keys 里能看到、set 时崩」或「能写但列举不到」。
 * 现在 [all] 的键集合就是真实实现的全部键，由 `SettingsKeysTest.writersCoverEveryWritableKey`
 * 断言它与 [SettingsKeys.writable] 中所有可写键完全一致——漂移会在单测里直接失败。
 *
 * PROPOSE 级不进本表：它们在 [SettingsTool] 里已被拒写，永远走不到这里。
 */
internal object SettingsWriters {

    private val json = WireJson.encoding

    /** 键 -> (store, 规范化后的字符串值) -> Unit。 */
    val all: Map<String, suspend (SettingsStore, String) -> Unit> = mapOf(
        // 模型与生成
        "model" to { s, v -> s.setModel(v) },
        "temperature" to { s, v -> s.setTemperature(v.toDouble()) },
        "max_tool_rounds" to { s, v -> s.setMaxToolRounds(v.toInt()) },
        "thinking_level" to { s, v -> s.setThinkingLevel(ThinkingLevel.valueOf(v)) },
        "verbosity" to { s, v -> s.setVerbosity(Verbosity.valueOf(v)) },
        "stream_enabled" to { s, v -> s.setStreamEnabled(v.toBoolean()) },
        "auto_compress" to { s, v -> s.setAutoCompress(v.toBoolean()) },
        "context_window_tokens" to { s, v -> s.setContextWindowTokens(v.toInt()) },
        "fallback_model" to { s, v -> s.setFallbackModel(v) },
        "image_model" to { s, v -> s.setImageModel(v) },
        "video_model" to { s, v -> s.setVideoModel(v) },

        // 分工模型
        "quick_model" to { s, v -> s.setQuickModel(v) },
        "translate_model" to { s, v -> s.setTranslateModel(v) },
        "ocr_model" to { s, v -> s.setOcrModel(v) },
        "compress_model" to { s, v -> s.setCompressModel(v) },
        "sub_agent_model" to { s, v -> s.setSubAgentModel(v) },
        "stt_model" to { s, v -> s.setSttModel(v) },
        "embedding_model" to { s, v -> s.setEmbeddingModel(v) },
        "task_model_overrides" to { s, v ->
            val map = if (v.isBlank()) emptyMap() else json.decodeFromString(
                MapSerializer(String.serializer(), String.serializer()), v
            )
            s.setTaskModelOverrides(map)
        },

        // 记忆
        "auto_memory" to { s, v -> s.setAutoMemory(v.toBoolean()) },
        "memory_top_k" to { s, v -> s.setMemoryTopK(v.toInt()) },
        "memory_per_category_quota" to { s, v -> s.setMemoryPerCategoryQuota(v.toInt()) },
        // 注入字符预算（1.23.99）：此前只有常量、没有任何写入通道。
        "memory_budget_chars" to { s, v -> s.setMemoryBudgetChars(v.toInt()) },
        "memory_category_order" to { s, v ->
            s.setMemoryCategoryOrder(json.decodeFromString(ListSerializer(String.serializer()), v))
        },
        "memory_triggers" to { s, v ->
            s.setMemoryTriggers(
                json.decodeFromString(MapSerializer(String.serializer(), ListSerializer(String.serializer())), v)
            )
        },
        "recall_presets" to { s, v ->
            s.setRecallPresets(json.decodeFromString(ListSerializer(RecallPreset.serializer()), v))
        },
        "active_recall_preset" to { s, v ->
            val target = v.trim()
            if (target.isEmpty()) {
                s.clearActiveRecallPreset()
            } else {
                val presets = decodeRecallPresets(s.settings.first().recallPresets)
                val matched = presets.firstOrNull { it.id == target || it.name == target }
                    ?: throw IllegalArgumentException("未找到历史召回预设「$target」")
                s.activateRecallPreset(matched)
            }
        },

        // 子代理
        "sub_agent_enabled" to { s, v -> s.setToolEnabled("spawn_agent", v.toBoolean()) },
        "sub_agent_concurrency" to { s, v -> s.setSubAgentConcurrency(v.toInt()) },
        "sub_agent_max_rounds" to { s, v -> s.setSubAgentMaxRounds(v.toInt()) },
        "sub_agent_team_budget" to { s, v -> s.setSubAgentTeamBudget(v.toInt()) },
        "sub_agent_tools" to { s, v ->
            s.setSubAgentTools(json.decodeFromString(SetSerializer(String.serializer()), v))
        },
        "sub_agent_roles" to { s, v ->
            s.setSubAgentRoles(json.decodeFromString(ListSerializer(SubAgentRole.serializer()), v))
        },

        // 旁路能力（P2 第 1 步）：两个 JSON 对象整体写回；空串/空对象 = 清空（读回按缺 key 的默认语义）。
        "sidecar_enabled" to { s, v -> s.setSidecarEnabledMap(decodeSidecarEnabled(v)) },
        "sidecar_prompts" to { s, v -> s.setSidecarPromptsMap(decodeSidecarPrompts(v)) },

        // 外观
        "app_language" to { _, _ ->
            error("app_language 存储在 LanguageStore，需通过 SettingsTool 的 LocalSettingsBridge 写入")
        },
        "theme_mode" to { s, v -> s.setThemeMode(ThemeMode.valueOf(v)) },
        "theme_palette" to { s, v -> s.setThemePalette(ThemePalette.valueOf(v)) },
        "custom_theme_palette" to { s, v ->
            s.setCustomThemePalette(json.decodeFromString(ThemeCustomPalette.serializer(), v))
        },
        "dynamic_color" to { s, v -> s.setDynamicColor(v.toBoolean()) },
        "amoled" to { s, v -> s.setAmoled(v.toBoolean()) },
        "smooth_stream" to { s, v -> s.setSmoothStream(v.toBoolean()) },
        "bubble_opacity" to { s, v -> s.setBubbleOpacity(v.toFloat()) },
        "chat_font_scale" to { s, v -> s.setChatFontScale(v.toFloat()) },
        "show_model_name" to { s, v -> s.setShowModelName(v.toBoolean()) },
        "show_timestamp" to { s, v -> s.setShowTimestamp(v.toBoolean()) },
        "show_message_meta" to { s, v -> s.setShowMessageMeta(v.toBoolean()) },
        "show_user_avatar" to { s, v -> s.setShowUserAvatar(v.toBoolean()) },
        "show_task_progress" to { s, v -> s.setShowTaskProgress(v.toBoolean()) },

        // 对话与助手
        "system_prompt" to { s, v -> s.setSystemPrompt(v) },
        "quick_prompts" to { s, v ->
            s.setQuickPrompts(json.decodeFromString(ListSerializer(QuickPrompt.serializer()), v))
        },
        "favorite_models" to { s, v ->
            s.setFavoriteModels(json.decodeFromString(ListSerializer(String.serializer()), v))
        },
        "chat_param_presets" to { s, v -> s.setChatParamPresets(v) },
        "chat_param_bindings" to { s, v -> s.setChatParamBindings(v) },

        // 预算与统计
        "daily_token_limit" to { s, v -> s.setDailyTokenLimit(v.toLong()) },
        "session_token_limit" to { s, v -> s.setSessionTokenLimit(v.toLong()) },
        "daily_cost_limit_usd" to { s, v -> s.setDailyCostLimitUsd(v.toDouble()) },
        "input_price_per_m" to { s, v -> s.setInputPricePerM(v.toDouble()) },
        "output_price_per_m" to { s, v -> s.setOutputPricePerM(v.toDouble()) },

        // 工作区四项不在此表：它们走 WorkspaceProvider 的激活路径（见 SettingsKeys 注释），
        // 直写 DataStore 不会刷新内存态，已定为 PROPOSE 级。

        // 性能与工具
        "perf_mode" to { s, v -> s.setPerfMode(PerfMode.valueOf(v)) },
        "browser_eval_enabled" to { s, v -> s.setBrowserEvalEnabled(v.toBoolean()) },
        "tool_transport_preference" to { s, v -> s.setToolTransportPreference(ToolTransportPreference.valueOf(v)) },
        "model_capability_overrides" to { s, v -> s.setModelCapabilityOverrides(v) },
        "voice_stt_engine" to { s, v -> s.setVoiceSttEngine(SttEngine.valueOf(v)) },
        "lazy_plugin_schemas" to { s, v -> s.setLazyPluginSchemas(v.toBoolean()) },
        "container_compat_mode" to { _, _ ->
            error("container_compat_mode 存储在 LinuxCompatStore，需通过 SettingsTool 的 LocalSettingsBridge 写入")
        },
        "mount_sdcard" to { s, v -> s.setMountSdcard(v.toBoolean()) },

        // 供应商与网络（CONFIRM 级：确认后写入）
        "base_url" to { s, v -> s.setBaseUrl(v) },
        "api_path" to { s, v -> s.setApiPath(v) },
        "extra_headers" to { s, v -> s.setExtraHeaders(v) },
        // provider_configs 不在此表：整体替换且含密钥，AI 只拿到掩码，写回会毁掉真实 key（PROPOSE 级）。
    )
}
