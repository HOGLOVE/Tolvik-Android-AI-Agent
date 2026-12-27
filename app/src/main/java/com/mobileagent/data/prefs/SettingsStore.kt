package com.mobileagent.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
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
import com.mobileagent.security.ApiKeyStore
import com.mobileagent.security.CryptoBox
import com.mobileagent.security.KeySealing
import com.mobileagent.model.encodeRecallPresets
import com.mobileagent.model.decodeMemoryCategoryOrder
import com.mobileagent.model.decodeMemoryTriggers
import com.mobileagent.model.encodeMemoryCategoryOrder
import com.mobileagent.model.encodeMemoryTriggers
import com.mobileagent.model.Verbosity
import com.mobileagent.model.AppSettings
import com.mobileagent.model.applyQuickStartDefaults
import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.PerfMode
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.parseKeyPoolStrategy
import com.mobileagent.model.StoredProviderConfig
import com.mobileagent.model.normalizeCleartextHosts
import com.mobileagent.model.toProviderConfig
import com.mobileagent.model.toStoredProviderConfig
import com.mobileagent.model.SttEngine
import com.mobileagent.model.encodeQuickPrompts
import com.mobileagent.model.decodeQuickPrompts
import com.mobileagent.model.encodeSidecarEnabled
import com.mobileagent.model.decodeSidecarEnabled
import com.mobileagent.model.encodeSidecarPrompts
import com.mobileagent.model.decodeSidecarPrompts
import com.mobileagent.model.encodeToolSet
import com.mobileagent.model.normalizeQuickPrompts
import com.mobileagent.model.StoredWorkspace
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolTransportPreference
import com.mobileagent.util.AppLog
import com.mobileagent.util.WireJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

internal val Context.dataStore by preferencesDataStore(
    name = "settings",
    corruptionHandler = androidx.datastore.core.handlers.ReplaceFileCorruptionHandler { err ->
        AppLog.error("SettingsStore", "设置文件损坏，已重置为默认空配置", err)
        androidx.datastore.preferences.core.emptyPreferences()
    }
)

/** 宽容解码：多一个或少一个字段都不应丢掉整份配置（否则会静默清空供应商/工作区）。 */
internal val lenientJson = WireJson.encoding

/**
 * 任务级模型覆盖的 JSON 形态（1.23.85）：`{"title":"kimi@kimi-k2","plan":"gpt-4o"}`。
 *
 * 用 `Map<String, String>` 直接序列化，不建 @Serializable 包装类：键是动态的任务角色，
 * 未来加角色只需改 [com.mobileagent.model.ModelTask]，解析/落盘两侧都不用动。
 */
internal val taskModelOverrideSerializer: KSerializer<Map<String, String>> =
    MapSerializer(String.serializer(), String.serializer())

/**
 * 把任务级覆盖编码成 DataStore 用的 JSON 串。
 *
 * 空 map 编码成空串（而不是 `"{}"`）：这样「没配过」与「配了个空对象」在落盘上同形，
 * 读回都是空 map，省得设置页为两种空态各写一套判断。
 */
internal fun encodeTaskModelOverrides(value: Map<String, String>): String {
    val cleaned: Map<String, String> = value.entries.mapNotNull { entry ->
        val key = entry.key.trim()
        val raw = entry.value.trim()
        if (key.isEmpty() || raw.isEmpty()) null else key to raw
    }.toMap()
    return if (cleaned.isEmpty()) "" else lenientJson.encodeToString(taskModelOverrideSerializer, cleaned)
}

internal const val TAG = "SettingsStore"

/** 解密结果缓存的条数上限（满了整体清空重来）。 */
internal const val DECRYPT_CACHE_MAX = 128

class SettingsStore(internal val context: Context) {

    companion object {
        /**
         * 「当前供应商允许明文 HTTP 的主机」快照（小写、去重）。
         *
         * 为什么要有这份缓存：OkHttp 的拦截器是**同步**的、不能挂起，而三个客户端
         * （http_fetch / 声明式插件工具 / JS 插件的 host.http）的构造点在
         * ServiceLocator 与 PluginLoader 里，拿不到可注入的设置来源。
         * DataStore 仍是唯一真相，这里只是它的投影：
         * **唯一写入点是下面 [settings] 流**，用户保存后下一次发射就更新，
         * 所以「设置改完立刻生效」不需要重建客户端。
         *
         * 进程启动后若从未收集过 [settings]（例如后台 Worker 直接发请求），
         * 快照为空 = 明文一律拒绝（fail closed），不会误放行。
         */
        @Volatile
        private var cleartextHostsCache: Set<String> = emptySet()

        /** 当前生效的明文允许主机；拦截器每跳请求都会读一次。 */
        fun cleartextHostsSnapshot(): Set<String> = cleartextHostsCache
    }

    internal object Keys {
        val BASE_URL = stringPreferencesKey("base_url")
        val API_KEY = stringPreferencesKey("api_key")
        val API_PATH = stringPreferencesKey("api_path")
        val EXTRA_HEADERS = stringPreferencesKey("extra_headers")
        val MODEL = stringPreferencesKey("model")
        val QUICK_MODEL = stringPreferencesKey("quick_model")
        val TRANSLATE_MODEL = stringPreferencesKey("translate_model")
        val OCR_MODEL = stringPreferencesKey("ocr_model")
        val COMPRESS_MODEL = stringPreferencesKey("compress_model")
        /**
         * 任务级模型覆盖（1.23.85）：JSON 对象 `{"title":"kimi@kimi-k2"}`，
         * 键为 [com.mobileagent.model.ModelTask] 常量；空串 = 未配置，全部走默认槽位。
         */
        val TASK_MODEL_OVERRIDES = stringPreferencesKey("task_model_overrides")
        /** 嵌入模型（P2-2 B）：记忆向量通道；空串 = 未启用。 */
        val EMBEDDING_MODEL = stringPreferencesKey("embedding_model")
        val PROVIDER_ID = stringPreferencesKey("provider_id")
        val PROVIDER_CONFIGS = stringPreferencesKey("provider_configs")
        /** 每供应商多 Key 池；每条 secret 单独使用现有 Keystore/AES-GCM 加密。 */
        val API_KEY_POOLS = stringPreferencesKey("api_key_pools")
        val THINKING_LEVEL = stringPreferencesKey("thinking_level")
        val VERBOSITY = stringPreferencesKey("reply_verbosity")
        val PERF_MODE = stringPreferencesKey("perf_mode")
        val SEARCH_ENABLED = booleanPreferencesKey("search_enabled")
        /** 首选 Read URL 适配器 id；空 = 自动选择（1.23.35 整合修复）。 */
        val PREFERRED_READ_URL_ADAPTER = stringPreferencesKey("preferred_read_url_adapter")
        val TOOL_TRANSPORT_PREFERENCE = stringPreferencesKey("tool_transport_preference")
        val TEMPERATURE = doublePreferencesKey("temperature")
        val MAX_ROUNDS = intPreferencesKey("max_tool_rounds")
        val STREAM = booleanPreferencesKey("stream_enabled")
        val ENABLED_TOOLS = stringSetPreferencesKey("enabled_tools")
        val TOOLS_VERSION = intPreferencesKey("tools_version")
        val TOOL_PERMISSION = stringPreferencesKey("tool_permission")
        val WORKSPACES = stringPreferencesKey("workspaces")
        val ACTIVE_WORKSPACE = stringPreferencesKey("active_workspace_uri")
        val LOCAL_WORKSPACES = stringPreferencesKey("local_workspaces")
        val ACTIVE_LOCAL_WORKSPACE = stringPreferencesKey("active_local_workspace_id")
        val SYSTEM_PROMPT = stringPreferencesKey("system_prompt")
        val ACTIVE_PERSONA = longPreferencesKey("active_persona_id")
        /**
         * 20→21 迁移后「存量会话回填到当前助手」的一次性标记。
         * 用一次性标记而不是「每次都按 personaId=-1 判空回填」：否则用户后来故意建的
         * 无助手会话会在下次启动时被吞进活跃助手。
         */
        val PERSONA_BACKFILL_V21 = booleanPreferencesKey("session_persona_backfill_v21")
        val AUTO_MEMORY = booleanPreferencesKey("auto_memory")
        val SUB_AGENT_MODEL = stringPreferencesKey("sub_agent_model")
        val SUB_AGENT_TOOLS = stringPreferencesKey("sub_agent_tools")
        val SUB_AGENT_MAX_ROUNDS = intPreferencesKey("sub_agent_max_rounds")
        val SUB_AGENT_CONCURRENCY = intPreferencesKey("sub_agent_concurrency")
        /** 子代理角色模板（1.19.0）：JSON 数组，见 [com.mobileagent.agent.SubAgentRole]。 */
        val SUB_AGENT_ROLES = stringPreferencesKey("sub_agent_roles")
        val SUB_AGENT_TEAM_BUDGET = intPreferencesKey("sub_agent_team_budget")
        val AUTO_COMPRESS = booleanPreferencesKey("auto_compress")
        val CONTEXT_WINDOW_TOKENS = intPreferencesKey("context_window_tokens")
        /** 用户自定义模型能力覆盖 JSON（1.23.34）；空 = 未配置。 */
        val MODEL_CAPABILITY_OVERRIDES = stringPreferencesKey("model_capability_overrides")
        /** 每日 token 预算上限（1.21.52）；0 = 不限。用 Long：上限可能配到亿级。 */
        val DAILY_TOKEN_LIMIT = longPreferencesKey("daily_token_limit")
        /** 每会话 token 预算上限（1.21.52）；0 = 不限。 */
        val SESSION_TOKEN_LIMIT = longPreferencesKey("session_token_limit")
        /** 每日费用上限（美元，1.23.44）；0 = 不限。 */
        val DAILY_COST_LIMIT_USD = doublePreferencesKey("daily_cost_limit_usd")
        val FALLBACK_MODEL = stringPreferencesKey("fallback_model")
        val IMAGE_MODEL = stringPreferencesKey("image_model")
        val VIDEO_MODEL = stringPreferencesKey("video_model")
        val SHELL_ALLOWLIST = stringPreferencesKey("shell_allowlist")
        val CONFIRM_HIGH_RISK = booleanPreferencesKey("confirm_high_risk")
        val LAZY_PLUGIN_SCHEMAS = booleanPreferencesKey("lazy_plugin_schemas")
        /** 是否把宿主共享存储挂到容器 /sdcard；缺省 true（向后兼容）。 */
        val MOUNT_SDCARD = booleanPreferencesKey("mount_sdcard")
        val INPUT_PRICE_PER_M = doublePreferencesKey("input_price_per_m")
        val OUTPUT_PRICE_PER_M = doublePreferencesKey("output_price_per_m")
        val DEVICE_VISION = booleanPreferencesKey("device_vision")
        val ROOT_CHANNEL = booleanPreferencesKey("root_channel")
        val VOICE_STT_ENGINE = stringPreferencesKey("voice_stt_engine")
        val STT_MODEL = stringPreferencesKey("stt_model")
        val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val THEME_PALETTE = stringPreferencesKey("theme_palette")
        val THEME_CUSTOM_PALETTE = stringPreferencesKey("theme_custom_palette")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val THEME_AMOLED = booleanPreferencesKey("theme_amoled")
        val THEME_SMOOTH_STREAM = booleanPreferencesKey("theme_smooth_stream")
        val SHOW_MODEL_NAME = booleanPreferencesKey("chat_show_model_name")
        val SHOW_TIMESTAMP = booleanPreferencesKey("chat_show_timestamp")
        val SHOW_MESSAGE_META = booleanPreferencesKey("chat_show_message_meta")
        /** 任务进度条开关：缺键按开启读，保持升级前后表现一致。 */
        val SHOW_TASK_PROGRESS = booleanPreferencesKey("chat_show_task_progress")
        val AUTO_CONVERT_LONG_TEXT_TO_DOC = booleanPreferencesKey("chat_auto_convert_long_text_to_doc")
        val LONG_TEXT_TO_DOC_THRESHOLD = intPreferencesKey("chat_long_text_to_doc_threshold")
        val SHOW_USER_AVATAR = booleanPreferencesKey("chat_show_user_avatar")
        val BUBBLE_OPACITY = floatPreferencesKey("chat_bubble_opacity")
        val CHAT_FONT_SCALE = floatPreferencesKey("chat_font_scale")
        val GITHUB_TOKEN = stringPreferencesKey("github_token")
        val GITHUB_LOGIN = stringPreferencesKey("github_login")
        val GITHUB_NAME = stringPreferencesKey("github_name")
        val GITHUB_CLIENT_ID = stringPreferencesKey("github_client_id")
        val QUICK_PROMPTS = stringPreferencesKey("quick_prompts")
        /**
         * 四项旁路能力开关（P2 第 1 步）：JSON 对象 `{"title":false}`，键见 SidecarKind.key。
         * 缺键 = 开启；空串 = 一项都没关过。
         */
        val SIDECAR_ENABLED = stringPreferencesKey("sidecar_enabled")
        /**
         * 四项旁路能力提示词覆盖：JSON 对象 `{"summary":"..."}`，键同上。
         * 缺键/空白 = 用内置默认（SidecarPrompts.Default）。
         */
        val SIDECAR_PROMPTS = stringPreferencesKey("sidecar_prompts")
        /** browser_act 的 eval 开关（P5）：默认关，开启后才允许模型在页面里执行 JS。 */
        val BROWSER_EVAL = booleanPreferencesKey("browser_js_eval")
        /** 记忆检索模板列表（1.19.3）。 */
        val RECALL_PRESETS = stringPreferencesKey("recall_presets")
        /** 当前激活的记忆检索模板 id。 */
        val ACTIVE_RECALL_PRESET = stringPreferencesKey("active_recall_preset")
        // ---- 记忆检索（1.19.0）：不进 Room，纯 prefs ----
        /** 类别检索顺序，JSON 数组 `["环境兼容","偏好"]`。 */
        val MEMORY_CATEGORY_ORDER = stringPreferencesKey("memory_category_order")
        /** 触发词标签，JSON 对象 `{"环境兼容":["BusyBox"]}`。 */
        val MEMORY_TRIGGERS = stringPreferencesKey("memory_triggers")
        /** 模型参数预设列表 JSON（WP-3.2）。 */
        val CHAT_PARAM_PRESETS = stringPreferencesKey("chat_param_presets")
        /** personaId -> 预设 id 绑定 JSON（WP-3.2）。 */
        val CHAT_PARAM_BINDINGS = stringPreferencesKey("chat_param_bindings")
        /** 每轮注入的记忆条数上限。 */
        val MEMORY_TOP_K = intPreferencesKey("memory_top_k")
        /** 同一类别最多注入几条。 */
        val MEMORY_PER_CATEGORY_QUOTA = intPreferencesKey("memory_per_category_quota")
        /**
         * 注入内容的总字符预算（1.23.99）。
         *
         * 缺键时回退 [com.mobileagent.data.repo.MemoryRecallConfig.DEFAULT_BUDGET_CHARS]：
         * 这个值此前只有常量没有存储，界面与模型工具都改不了，等于写死 800。
         */
        val MEMORY_BUDGET_CHARS = intPreferencesKey("memory_budget_chars")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        // provider_configs 的落库形态含「允许明文主机」，这里解一次，两处共用：
        // 1) 映射成运行时条目交给界面；2) 顺手把当前供应商的白名单投影进进程内快照
        //    （拦截器不能挂起，只能读快照，见 companion 里的说明）。
        val rawProviderConfigs = prefs[Keys.PROVIDER_CONFIGS]
        val decodedProviderConfigs = tryDecodeStoredConfigs(rawProviderConfigs)
        val storedConfigs = decodedProviderConfigs ?: lastGoodProviderConfigs ?: emptyList()
        if (decodedProviderConfigs != null) lastGoodProviderConfigs = decodedProviderConfigs
        val currentProviderId = prefs[Keys.PROVIDER_ID] ?: AppSettings().providerId
        // 1.23.35：模型缺失时按「用户保存值 > DeepSeek Flash / 供应商预设 > 已拉取目录第一项」解析，
        // 保证切到 DeepSeek 后不会把别家的预设模型名发到 DeepSeek 端点，也不会产生目录外的无效 ID。
        val resolvedModel = com.mobileagent.model.DefaultModelPolicy.resolveModel(
            providerId = currentProviderId,
            savedModel = prefs[Keys.MODEL],
            models = storedConfigs.firstOrNull { it.providerId == currentProviderId }?.models.orEmpty()
        )
        cleartextHostsCache = storedConfigs
            .firstOrNull { it.providerId == currentProviderId }
            ?.allowCleartextHosts
            ?.toSet()
            ?: emptySet()
        AppSettings(
            baseUrl = prefs[Keys.BASE_URL] ?: AppSettings().baseUrl,
            apiKey = readApiKey(prefs[Keys.API_KEY]),
            apiPath = prefs[Keys.API_PATH] ?: "",
            extraHeaders = prefs[Keys.EXTRA_HEADERS] ?: "",
            model = resolvedModel.ifBlank { AppSettings().model },
            quickModel = prefs[Keys.QUICK_MODEL] ?: "",
            translateModel = prefs[Keys.TRANSLATE_MODEL] ?: "",
            ocrModel = prefs[Keys.OCR_MODEL] ?: "",
            compressModel = prefs[Keys.COMPRESS_MODEL] ?: "",
            taskModelOverrides = parseTaskModelOverrides(prefs[Keys.TASK_MODEL_OVERRIDES] ?: ""),
            embeddingModel = prefs[Keys.EMBEDDING_MODEL] ?: "",
            providerId = prefs[Keys.PROVIDER_ID] ?: AppSettings().providerId,
            providerConfigs = storedConfigs.map { it.copy(apiKey = readApiKey(it.apiKey)).toProviderConfig() },
            thinkingLevel = ThinkingLevel.entries
                .firstOrNull { it.name == prefs[Keys.THINKING_LEVEL] }
                ?: ThinkingLevel.AUTO,
            verbosity = Verbosity.fromName(prefs[Keys.VERBOSITY]),
            perfMode = PerfMode.fromName(prefs[Keys.PERF_MODE]),
            searchEnabled = prefs[Keys.SEARCH_ENABLED] ?: false,
            preferredReadUrlAdapter = prefs[Keys.PREFERRED_READ_URL_ADAPTER] ?: "",
            toolTransportPreference = ToolTransportPreference.fromName(prefs[Keys.TOOL_TRANSPORT_PREFERENCE]),
            temperature = prefs[Keys.TEMPERATURE] ?: AppSettings().temperature,
            maxToolRounds = prefs[Keys.MAX_ROUNDS] ?: AppSettings().maxToolRounds,
            streamEnabled = prefs[Keys.STREAM] ?: true,
            enabledTools = prefs[Keys.ENABLED_TOOLS] ?: emptySet(),
            toolPermission = ToolPermission.entries
                .firstOrNull { it.name == prefs[Keys.TOOL_PERMISSION] }
                ?: ToolPermission.ALLOW,
            workspaces = decodeWorkspaces(prefs[Keys.WORKSPACES]),
            activeWorkspaceUri = prefs[Keys.ACTIVE_WORKSPACE] ?: "",
            localWorkspaces = decodeLocalWorkspaces(prefs[Keys.LOCAL_WORKSPACES]),
            activeLocalWorkspaceId = prefs[Keys.ACTIVE_LOCAL_WORKSPACE] ?: "",
            systemPrompt = prefs[Keys.SYSTEM_PROMPT] ?: AppSettings().systemPrompt,
            activePersonaId = prefs[Keys.ACTIVE_PERSONA] ?: -1L,
            autoMemory = prefs[Keys.AUTO_MEMORY] ?: true,
            subAgentModel = prefs[Keys.SUB_AGENT_MODEL] ?: "",
            subAgentTools = prefs[Keys.SUB_AGENT_TOOLS] ?: "",
            subAgentMaxRounds = prefs[Keys.SUB_AGENT_MAX_ROUNDS] ?: 0,
            subAgentConcurrency = prefs[Keys.SUB_AGENT_CONCURRENCY] ?: 4,
            subAgentRoles = prefs[Keys.SUB_AGENT_ROLES] ?: "",
            subAgentTeamBudget = prefs[Keys.SUB_AGENT_TEAM_BUDGET]
                ?: com.mobileagent.agent.TeamPolicy.DEFAULT_BUDGET_TOKENS,
            autoCompress = prefs[Keys.AUTO_COMPRESS] ?: true,
            contextWindowTokens = prefs[Keys.CONTEXT_WINDOW_TOKENS] ?: 0,
            modelCapabilityOverrides = prefs[Keys.MODEL_CAPABILITY_OVERRIDES] ?: "",
            dailyTokenLimit = prefs[Keys.DAILY_TOKEN_LIMIT] ?: 0L,
            sessionTokenLimit = prefs[Keys.SESSION_TOKEN_LIMIT] ?: 0L,
            dailyCostLimitUsd = prefs[Keys.DAILY_COST_LIMIT_USD] ?: 0.0,
            fallbackModel = prefs[Keys.FALLBACK_MODEL] ?: "",
            imageModel = prefs[Keys.IMAGE_MODEL] ?: "",
            videoModel = prefs[Keys.VIDEO_MODEL] ?: "",
            shellAllowlist = prefs[Keys.SHELL_ALLOWLIST] ?: "",
            confirmHighRisk = prefs[Keys.CONFIRM_HIGH_RISK] ?: true,
            lazyPluginSchemas = prefs[Keys.LAZY_PLUGIN_SCHEMAS] ?: true,
            mountSdcard = prefs[Keys.MOUNT_SDCARD] ?: true,
            inputPricePerM = prefs[Keys.INPUT_PRICE_PER_M] ?: 0.0,
            outputPricePerM = prefs[Keys.OUTPUT_PRICE_PER_M] ?: 0.0,
            deviceVision = prefs[Keys.DEVICE_VISION] ?: false,
            rootChannel = prefs[Keys.ROOT_CHANNEL] ?: false,
            voiceSttEngine = SttEngine.entries
                .firstOrNull { it.name == prefs[Keys.VOICE_STT_ENGINE] }
                ?: SttEngine.SYSTEM,
            sttModel = prefs[Keys.STT_MODEL] ?: "",
            favoriteModels = prefs[Keys.FAVORITE_MODELS]
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList(),
            githubToken = readApiKey(prefs[Keys.GITHUB_TOKEN]),
            githubLogin = prefs[Keys.GITHUB_LOGIN] ?: "",
            githubName = prefs[Keys.GITHUB_NAME] ?: "",
            githubClientId = prefs[Keys.GITHUB_CLIENT_ID] ?: "",
            quickPrompts = decodeQuickPrompts(prefs[Keys.QUICK_PROMPTS]),
            // 旁路能力（P2 第 1 步）：开关与提示词覆盖各存一条 JSON；解码失败退回空表，
            // 即「四项全开 + 全用内置默认」，与新增字段前的行为一致。
            sidecarEnabled = decodeSidecarEnabled(prefs[Keys.SIDECAR_ENABLED]),
            sidecarPrompts = decodeSidecarPrompts(prefs[Keys.SIDECAR_PROMPTS]),
            browserEvalEnabled = prefs[Keys.BROWSER_EVAL] ?: false,
            recallPresets = prefs[Keys.RECALL_PRESETS] ?: "",
            activeRecallPresetId = prefs[Keys.ACTIVE_RECALL_PRESET] ?: ""
        ).let { settings ->
            // 只要 DataStore 中已有供应商条目，就不能因 Key 暂时无法解密而套用快速开始默认值；
            // 否则后续插件同步写回时会把用户原来的供应商列表替换成默认供应商。
            // 同理，provider_id 已落库说明用户显式选择过供应商，不得被默认值覆盖（计划书 3.2）。
            if (storedConfigs.isNotEmpty() || decodedProviderConfigs == null && !rawProviderConfigs.isNullOrBlank()) {
                settings
            } else {
                applyQuickStartDefaults(settings, isNewUser = prefs[Keys.PROVIDER_ID] == null)
            }
        }.let { settings ->
            // 1.23.35：用户从未显式选择供应商（provider_id 未落库）且首选 DeepSeek 不可用时，
            // 回退到配置列表里另一家可用供应商；显式选择过的 provider_id 绝不改写。
            if (prefs[Keys.PROVIDER_ID] == null) {
                com.mobileagent.model.DefaultModelPolicy.fallbackToConfigured(settings)
            } else {
                settings
            }
        }.let { settings ->
            // WP-3.2：若当前助手绑定了参数预设，用预设值覆盖采样/风格参数，让预设真正生效。
            // 没有绑定或预设 id 找不到时原样返回——默认（绝大多数用户）行为完全不变。
            val bindings = com.mobileagent.model.decodeChatParamBindings(prefs[Keys.CHAT_PARAM_BINDINGS])
            val presetId = com.mobileagent.model.bindingForPersona(bindings, settings.activePersonaId)
            val preset = presetId?.let { id ->
                com.mobileagent.model.decodeChatParamPresets(prefs[Keys.CHAT_PARAM_PRESETS]).firstOrNull { it.id == id }
            } ?: return@let settings
            settings.copy(
                temperature = com.mobileagent.model.effectiveTemperature(preset, settings.model)
                    ?: settings.temperature,
                thinkingLevel = runCatching { ThinkingLevel.valueOf(preset.thinkingLevel) }.getOrDefault(settings.thinkingLevel),
                verbosity = Verbosity.fromName(preset.verbosity),
                perfMode = PerfMode.fromName(preset.perfMode)
            )
        }
    }
        // 解密 API Key（Keystore binder 调用）与 JSON 解码放到后台线程：
        // 这个 map 原本跑在收集方的线程上，而收集方是各 ViewModel 的 viewModelScope（主线程），
        // 每进一个设置页都会新建一份 SettingsViewModel，在主线程上把所有供应商的 Key 解密一遍 → 切页卡顿。
        .flowOn(Dispatchers.Default)

    /**
     * 读 `api_key`：密文解密后返回明文；旧明文（无 `enc:` 前缀）原样返回，下次写入自然升级为密文。
     *
     * 解密失败只返回空串，**不**回写覆盖原文——原文可能是密钥失效前的有效密文，
     * 覆盖掉就永久丢了；留空串最多让用户重填一次。
     */
    internal fun readApiKey(raw: String?): String {
        val token = raw ?: return ""
        if (!CryptoBox.isEncrypted(token)) return token
        // 同一条密文反复解密没有意义：每次 Cipher.init + doFinal 都要过 Keystore（跨进程）。
        // 只缓存成功的结果（失败不缓存，Keystore 恢复后能自然读到）；明文本来就已在各处 state 里，这里不增加新的暴露面。
        decryptedKeyCache[token]?.let { return it }
        val key = ApiKeyStore.key()
        if (key == null) {
            AppLog.info(TAG, "API Key 解密失败：Keystore 密钥不可用，本次按空值处理")
            return ""
        }
        val plain = CryptoBox.decrypt(token, key)
        if (plain == null) {
            AppLog.info(TAG, "API Key 解密失败：密文损坏或密钥已更换，本次按空值处理")
            return ""
        }
        if (decryptedKeyCache.size >= DECRYPT_CACHE_MAX) {
            synchronized(decryptedKeyCache) {
                if (decryptedKeyCache.size >= DECRYPT_CACHE_MAX) decryptedKeyCache.clear()
            }
        }
        decryptedKeyCache[token] = plain
        return plain
    }

    /** 密文 → 明文 的解密结果缓存（有上限，满了整体清空重来）。 */
    internal val decryptedKeyCache = ConcurrentHashMap<String, String>()

    /** 最近一次成功解码的供应商表；损坏数据不能让运行时状态突然退化为空表。 */
    @Volatile
    internal var lastGoodProviderConfigs: List<StoredProviderConfig>? = null

    @Volatile
    internal var lastInvalidProviderConfigs: String? = null

    /** Key 没变就沿用已有密文，避免每次保存配置都对所有供应商重新做 Keystore 加密。 */
    internal fun sealApiKey(plain: String, existingCipher: String?): String =
        KeySealing.seal(plain, existingCipher, ::readApiKey, ::writeApiKey)

    /**
     * 写 `api_key`：返回可直接落库的密文。
     *
     * 新写入必须 fail-closed：Keystore 不可用或加密失败就中止本次设置写入，不能把凭据
     * 降级成明文。旧版本已存在的明文仍可读取，用户下次主动保存时会升级为密文。
     */
    internal fun writeApiKey(plain: String): String =
        CryptoBox.encryptOrThrow(plain, ApiKeyStore.key())

    internal suspend fun put(block: (MutablePreferences) -> Unit) {
        context.dataStore.edit(block)
    }

    /**
     * 单键写入的短形式（1.23.45）：80 个 setter 里 56 个都是「一个键、一个值」，
     * 原先每个都要写 `put { it[Keys.X] = value }` 的 lambda 样板。这里只剥壳，
     * 写入语义与上面完全一致（仍是 DataStore.edit 的一次事务）。
     */
    internal suspend fun <T> put(key: Preferences.Key<T>, value: T) {
        context.dataStore.edit { it[key] = value }
    }

    /**
     * 解析任务级模型覆盖（`task_model_overrides`）。
     *
     * 宽容原则与其它设置一致：**任何**异常都退回空 map，绝不抛——这是设置读取路径，
     * 一条坏 JSON 不能把整份设置（供应商、工作区）一起带崩。
     * 空串直接返回空 map，省掉一次解析；非对象（例如用户手改成数组）同样按空处理。
     * 值只做 trim + 去空，引用是否合法留给 roleModelFor/withRoleModel 判定。
     */
    private fun parseTaskModelOverrides(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        // 用 try/catch 而不是 runCatching + getOrElse：后者在这里推不出 K/V 与 T
        // （实测报 "Not enough information to infer type argument for 'K'/'T'"），
        // 显式声明 decoded 类型并把失败分支写成 null 才稳。宽容原则不变：
        // 这是设置读取路径，一条坏 JSON 不能把整份设置（供应商、工作区）带崩。
        val decoded: Map<String, String>? = try {
            lenientJson.decodeFromString<Map<String, String>>(taskModelOverrideSerializer, raw)
        } catch (e: Exception) {
            AppLog.error(TAG, "task_model_overrides 解析失败，按未配置处理", e)
            null
        }
        if (decoded == null) return emptyMap()
        return decoded.entries.mapNotNull { entry ->
            val key = entry.key.trim()
            val model = entry.value.trim()
            if (key.isEmpty() || model.isEmpty()) null else key to model
        }.toMap()
    }

    internal fun decodeWorkspaces(encoded: String?): List<StoredWorkspace> {
        if (encoded.isNullOrBlank()) return emptyList()
        return runCatching {
            lenientJson.decodeFromString(ListSerializer(StoredWorkspace.serializer()), encoded)
        }.getOrDefault(emptyList())
    }

    internal fun decodeLocalWorkspaces(encoded: String?): List<LocalWorkspace> {
        if (encoded.isNullOrBlank()) return emptyList()
        return runCatching {
            lenientJson.decodeFromString(ListSerializer(LocalWorkspace.serializer()), encoded)
        }.getOrDefault(emptyList())
    }

    /**
     * 解码 provider_configs（落库形态）。
     *
     * 用 [StoredProviderConfig] 而不是 [ProviderConfig]：后者没有「允许明文主机」字段，
     * 直接按它解码会让这个字段在每次读-写循环里被丢掉。两边字段名一致 + 默认值，
     * 旧数据（无该字段）照样能解出来。
     */
    internal fun tryDecodeStoredConfigs(encoded: String?): List<StoredProviderConfig>? {
        if (encoded.isNullOrBlank()) return emptyList()
        return runCatching {
            lenientJson.decodeFromString(ListSerializer(StoredProviderConfig.serializer()), encoded)
        }.onFailure { error ->
            if (lastInvalidProviderConfigs != encoded) {
                lastInvalidProviderConfigs = encoded
                AppLog.error(TAG, "provider_configs 解码失败；已阻止将损坏数据当作空列表写回", error)
            }
        }.getOrNull()?.also { lastInvalidProviderConfigs = null }
    }

    /** 仅供读取：坏数据回退到最近一次成功快照，但绝不因此允许写回空列表。 */
    internal fun decodeStoredConfigsForRead(encoded: String?): List<StoredProviderConfig> =
        tryDecodeStoredConfigs(encoded)?.also { lastGoodProviderConfigs = it }
            ?: lastGoodProviderConfigs
            ?: emptyList()

    /** 供应商表是整表写回：若旧值非空但解码失败，必须拒绝本次写入以保护原始 JSON。 */
    internal fun decodeStoredConfigsForWrite(encoded: String?): List<StoredProviderConfig> =
        tryDecodeStoredConfigs(encoded)
            ?: throw IllegalStateException("供应商配置数据无法解析，已阻止覆盖原配置；请先导出诊断/恢复备份")

}
