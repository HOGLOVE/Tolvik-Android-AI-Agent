package com.mobileagent.ui.settings

import com.mobileagent.data.prefs.*
import com.mobileagent.data.backup.BackupCrypto
import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.agent.TokenBudget
import com.mobileagent.agent.ToolInfo
import com.mobileagent.util.humanizeError
import com.mobileagent.util.parseHeaders
import com.mobileagent.model.Verbosity
import com.mobileagent.data.github.DeviceFlowPrompt
import com.mobileagent.data.github.GitHubAuth

import com.mobileagent.data.repo.MemoryRecallConfig
import com.mobileagent.model.RecallPreset
import com.mobileagent.model.decodeRecallPresets
import com.mobileagent.model.nextRecallPresetId
import com.mobileagent.model.upsertRecallPreset
import com.mobileagent.data.stats.StatsRange
import com.mobileagent.device.DeviceAccessibilityService
import com.mobileagent.device.RootChannel
import com.mobileagent.device.ShizukuState
import com.mobileagent.agent.web.WebAdapterOption
import rikka.shizuku.Shizuku
import com.mobileagent.model.AppSettings
import com.mobileagent.model.DeviceScriptEntity
import com.mobileagent.model.FavoriteEntity
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.data.prefs.LanguageStore
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.McpServerConfig
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.PerfMode
import com.mobileagent.model.PluginUiScreen
import com.mobileagent.model.QuickPrompt
import com.mobileagent.model.toolSetDelta
import com.mobileagent.model.resolveSyncedPluginDisplayName
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.model.ScheduledTaskEntity
import com.mobileagent.model.ScheduledRunEntity
import com.mobileagent.model.ChatParamPreset
import com.mobileagent.model.ChatParamBindings
import com.mobileagent.model.decodeChatParamPresets
import com.mobileagent.model.encodeChatParamPresets
import com.mobileagent.model.decodeChatParamBindings
import com.mobileagent.model.encodeChatParamBindings
import com.mobileagent.model.upsertChatParamPreset
import com.mobileagent.model.setPersonaBinding
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SttEngine
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.isPluginProviderId
import com.mobileagent.model.pluginProviderId
import com.mobileagent.model.mergeProviderConfig
import com.mobileagent.model.ProviderDraft
import com.mobileagent.model.applyProviderDraft
import com.mobileagent.model.resolveProviderSlot
import com.mobileagent.model.saveCurrentProviderInto
import com.mobileagent.model.saveProviderModelsInto
import com.mobileagent.model.ToolPermission
import com.mobileagent.net.createProviderClient
import com.mobileagent.net.upsertMaxOutputOverride
import com.mobileagent.model.AppLanguage
import com.mobileagent.model.ThemeMode
import com.mobileagent.model.ThemeSettings
import com.mobileagent.model.ThemePalette
import com.mobileagent.model.ThemeCustomPalette
import com.mobileagent.util.AppLog
import com.mobileagent.util.LogEntry
import com.mobileagent.util.AttachmentCleaner
import com.mobileagent.util.CacheCleaner
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 模型连通性测试结果（1.20.0）。 */
sealed interface ModelTestResult {
    data object Testing : ModelTestResult
    data class Ok(val latencyMs: Long) : ModelTestResult
    data class Failed(val message: String) : ModelTestResult
}

/**
 * Embedding 模型自动探测的界面状态（1.23.108）。
 *
 * 语义刻意区分「候选」与「已验证」：
 * - [candidates] 只是从 `/models` 里按词族挑出来的**可疑**向量模型，不代表能用；
 * - [verifiedModel] 才是真发过一次 `/embeddings` 并成功的模型名，可以回填到设置里。
 *
 * 这样界面永远不会把「名字像 embedding」说成「语义通道已开启」。
 */
data class EmbeddingProbeState(
    /** 探测中（界面显示进度、禁用按钮）。 */
    val probing: Boolean = false,
    /** 从 `/models` 挑出的候选（已按可信度排序，未验证）。 */
    val candidates: List<String> = emptyList(),
    /** 已通过真实 `/embeddings` 请求验证的模型名；空 = 还没验证出可用的。 */
    val verifiedModel: String? = null,
    /** 验证成功时拿到的向量维度（给用户一个「真的通了」的实证）。 */
    val verifiedDim: Int? = null,
    /** 本次探测是否尝试过 `/models`；false 表示该供应商不支持或返回空。 */
    val modelsAvailable: Boolean = true,
    /** 探测失败或没有可用候选时的人话说明。 */
    val message: String? = null
) {
    /** 是否已有可直接回填的模型名。 */
    val hasVerified: Boolean get() = !verifiedModel.isNullOrBlank()
}


class SettingsViewModel(app: Application) : AndroidViewModel(app) {

    private val locator = ServiceLocator.from(app)
    private val store = locator.settingsStore

    private fun str(id: Int, vararg args: Any?): String =
        getApplication<Application>().getString(id, *args)

    private val deviceSelfCheck = DeviceSelfCheckHolder(app)

    private val _state = MutableStateFlow(AppSettings())
    val state: StateFlow<AppSettings> = _state.asStateFlow()


    /**
     * 供应商与 Key 池配置委托（第 4 阶段从本类抽出）：校验、保存与状态同步。
     * 用 lazy 延迟到首次访问时构造（此时 _state / viewModelScope 已就绪）。
     */
    private val providerConfig by lazy {
        ProviderConfigDelegate(
            locator = locator,
            scope = viewModelScope,
            app = getApplication(),
            currentSettings = { _state.value }
        )
    }
    val apiKeyPools: StateFlow<List<ProviderKeyPool>> get() = providerConfig.apiKeyPools
    val apiKeyTestResults: StateFlow<Map<String, String>> get() = providerConfig.apiKeyTestResults

    private val _themeState = MutableStateFlow(ThemeSettings())
    val themeState: StateFlow<ThemeSettings> = _themeState.asStateFlow()

    /** 缓存 / 未引用附件占用：整块搬到了 [StorageUsage]（拆分第 1 步），这里只转发。 */
    private val storage = StorageUsage(app)

    val cacheSize: StateFlow<Long> = storage.cacheSize
    val attachBytes: StateFlow<Long> = storage.attachBytes

    val fetchingModels: StateFlow<Boolean> get() = providerConfig.fetchingModels
    val fetchedModels: StateFlow<List<String>> get() = providerConfig.fetchedModels
    val fetchError: StateFlow<String?> get() = providerConfig.fetchError

    val embeddingProbe: StateFlow<EmbeddingProbeState> get() = providerConfig.embeddingProbe

    /** 模型连通性测试（1.20.0）：null = 未测过；Testing 中；Ok 带延迟；Failed 带人话错误。 */
    val testState: StateFlow<ModelTestResult?> get() = providerConfig.testState

    private val _personas = MutableStateFlow<List<PersonaEntity>>(emptyList())
    val personas: StateFlow<List<PersonaEntity>> = _personas.asStateFlow()

    private val _memories = MutableStateFlow<List<MemoryEntity>>(emptyList())
    val memories: StateFlow<List<MemoryEntity>> = _memories.asStateFlow()

    /** 记忆检索策略（TopK / 每类配额 / 类别顺序 / 触发词）。prefs 变更后重新读一次。 */
    private val _recallConfig = MutableStateFlow(MemoryRecallConfig())

    /** 检索模板与当前激活的模板 id（1.19.3）。 */
    private val _recallPresets = MutableStateFlow<List<RecallPreset>>(emptyList())
    private val _activeRecallPresetId = MutableStateFlow("")
    val activeRecallPresetId: StateFlow<String> = _activeRecallPresetId.asStateFlow()

    /** 模型参数预设列表（WP-3.2）。 */
    private val _chatParamPresets = MutableStateFlow<List<ChatParamPreset>>(emptyList())
    val chatParamPresets: StateFlow<List<ChatParamPreset>> = _chatParamPresets.asStateFlow()

    /** personaId -> 预设 id 绑定（WP-3.2）。 */
    private val _chatParamBindings = MutableStateFlow(ChatParamBindings())
    val chatParamBindings: StateFlow<ChatParamBindings> = _chatParamBindings.asStateFlow()

    private val _tasks = MutableStateFlow<List<ScheduledTaskEntity>>(emptyList())
    val tasks: StateFlow<List<ScheduledTaskEntity>> = _tasks.asStateFlow()

    /** 定时任务执行历史（WP-3.3）；按 startedAt 倒序，供任务卡片内展开查看。 */
    private val _taskRuns = MutableStateFlow<List<ScheduledRunEntity>>(emptyList())
    val taskRuns: StateFlow<List<ScheduledRunEntity>> = _taskRuns.asStateFlow()

    private val _mcpServers = MutableStateFlow<List<McpServerConfig>>(emptyList())
    val mcpServers: StateFlow<List<McpServerConfig>> = _mcpServers.asStateFlow()

    private val _skills = MutableStateFlow<List<SkillConfig>>(emptyList())
    val skills: StateFlow<List<SkillConfig>> = _skills.asStateFlow()

    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()

    /** 扩展（MCP / 技能 / 插件）管理已拆到 [ExtensionSettingsController]，这里只转发。 */
    private val extensions = ExtensionSettingsController(
        app = app,
        locator = locator,
        scope = viewModelScope,
        str = { id, args -> getApplication<Application>().getString(id, *args) }
    )

    val pluginUi: StateFlow<PluginUiScreen?> get() = extensions.pluginUi
    val mcpBusy: StateFlow<Boolean> get() = extensions.mcpBusy
    val extensionMessage: StateFlow<String?> get() = extensions.extensionMessage

    /** Linux 容器状态与操作已拆到 LinuxEnvController，这里只暴露与转发。 */
    private val linux = LinuxEnvController(
        scope = viewModelScope,
        backend = locator.manageableBackend,
        str = { id, args -> getApplication<Application>().getString(id, *args) }
    )

    val linuxReady: StateFlow<Boolean> get() = linux.ready
    val linuxBusy: StateFlow<Boolean> get() = linux.busy
    val linuxProgress: StateFlow<String?> get() = linux.progress
    val linuxSize: StateFlow<Long> get() = linux.size
    val linuxMessage: StateFlow<String?> get() = linux.message
    val linuxCompatMode: StateFlow<Boolean> get() = linux.compatMode
    val linuxShimReady: StateFlow<Boolean> get() = linux.shimReady

    private val _storageGranted = MutableStateFlow(false)
    val storageGranted: StateFlow<Boolean> = _storageGranted.asStateFlow()

    /** 无障碍服务连接状态（设备自动化通道）。 */
    val deviceConnected: StateFlow<Boolean> = DeviceAccessibilityService.isConnected

    val deviceChannel: StateFlow<String?> = deviceSelfCheck.channel
    val deviceCapabilities: StateFlow<List<String>> = deviceSelfCheck.capabilities
    val deviceMessage: StateFlow<String?> = deviceSelfCheck.message

    /** 设备自动化通道、Shizuku / Root 检测与录制脚本已拆到 [DeviceAutomationController]，这里只转发。 */
    private val deviceAutomation = DeviceAutomationController(
        locator = locator,
        store = store,
        deviceSelfCheck = deviceSelfCheck,
        scope = viewModelScope,
        str = { id, args -> getApplication<Application>().getString(id, *args) }
    )

    val deviceScripts: StateFlow<List<DeviceScriptEntity>> get() = deviceAutomation.scripts
    val deviceRecording: StateFlow<Boolean> get() = deviceAutomation.recording

    /** 界面语言（存 SharedPreferences，因为 attachBaseContext 需要同步读）。 */
    private val _language = MutableStateFlow(LanguageStore.read(getApplication()))
    val language: StateFlow<AppLanguage> = _language.asStateFlow()

    val shizukuState: StateFlow<ShizukuState> get() = deviceAutomation.shizukuState
    /** 是否检测到 su（只说明设备可能已 root，不触发授权弹窗）。 */
    val rootDetected: StateFlow<Boolean> get() = deviceAutomation.rootDetected
    val rootMessage: StateFlow<String?> get() = deviceAutomation.rootMessage
    val deviceScriptMessage: StateFlow<String?> get() = deviceAutomation.scriptMessage

    /** Token 统计读写已拆到 [TokenStatsController]（拆分第 2 步），这里只转发。 */
    private val stats = TokenStatsController(
        locator = locator,
        scope = viewModelScope,
        str = { id, args -> getApplication<Application>().getString(id, *args) }
    )

    val statsUi: StateFlow<TokenStatsUi> get() = stats.ui

    /** 备份与运行日志读写已拆到 [BackupLogController]，这里只转发。 */
    private val backupLog = BackupLogController(
        app = app,
        locator = locator,
        scope = viewModelScope,
        onRefreshCacheSize = ::refreshCacheSize,
        str = { id, args -> getApplication<Application>().getString(id, *args) }
    )

    val logContent: StateFlow<String> get() = backupLog.logContent
    val logEntries: StateFlow<List<LogEntry>> get() = backupLog.logEntries
    val backupBusy: StateFlow<Boolean> get() = backupLog.backupBusy
    val backupMessage: StateFlow<String?> get() = backupLog.backupMessage

    private val _favorites = MutableStateFlow<List<FavoriteEntity>>(emptyList())
    val favorites: StateFlow<List<FavoriteEntity>> = _favorites.asStateFlow()

    /** GitHub 登录的状态与轮询已拆到 GithubLoginController，这里只转发。 */
    private val github = GithubLoginController(
        store = store,
        scope = viewModelScope,
        auth = GitHubAuth(),
        str = { id, args -> getApplication<Application>().getString(id, *args) },
        readClientId = { _state.value.githubClientId }
    )

    val githubBusy: StateFlow<Boolean> get() = github.busy
    val githubMessage: StateFlow<String?> get() = github.message
    val githubDeviceCode: StateFlow<DeviceFlowPrompt?> get() = github.deviceCode

    init {
        viewModelScope.launch {
            var lastRecallPresetsRaw: String? = null
            store.settings.collect { settings ->
                _state.value = settings
                _recallConfig.value = store.memoryRecallConfig()
                if (settings.recallPresets != lastRecallPresetsRaw) {
                    lastRecallPresetsRaw = settings.recallPresets
                    _recallPresets.value = decodeRecallPresets(settings.recallPresets)
                }
                _activeRecallPresetId.value = settings.activeRecallPresetId
            }
        }
        providerConfig.start()
        viewModelScope.launch {
            store.themeSettings.collect { _themeState.value = it }
        }
        viewModelScope.launch {
            locator.personaRepository.observeAll().collect { _personas.value = it }
        }
        // 收藏页与聊天气泡共用同一份 Room 数据；必须订阅数据库 Flow，不能只保留空 StateFlow。
        viewModelScope.launch {
            locator.favoriteRepository.observeAll().collect { _favorites.value = it }
        }
        viewModelScope.launch {
            locator.memoryRepository.observeAll().collect { _memories.value = it }
        }
        // WP-3.2：参数预设与绑定存在 prefs，订阅原始 Flow 让改完界面立刻反映
        viewModelScope.launch {
            store.chatParamPresetsRaw.collect { _chatParamPresets.value = decodeChatParamPresets(it) }
        }
        viewModelScope.launch {
            store.chatParamBindingsRaw.collect { _chatParamBindings.value = decodeChatParamBindings(it) }
        }
        viewModelScope.launch {
            locator.scheduledTaskRepository.observeAll().collect { _tasks.value = it }
        }
        viewModelScope.launch {
            locator.scheduledTaskRepository.observeRuns()?.collect { _taskRuns.value = it }
        }
        viewModelScope.launch {
            locator.extensionRepository.mcpServers.collect { _mcpServers.value = it }
        }
        viewModelScope.launch {
            locator.extensionRepository.skillList.collect { _skills.value = it }
        }
        viewModelScope.launch {
            locator.extensionRepository.pluginList.collect { plugins ->
                _plugins.value = plugins
                // ServiceLocator 已在应用级维持 pluginProviderRegistry.sync，此处移至 IO 线程避免阻塞主线程
                withContext(Dispatchers.IO) {
                    runCatching { locator.pluginProviderRegistry.sync(plugins) }
                }
                try {
                    providerConfig.syncPluginProviderConfigs(plugins)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AppLog.error("SettingsViewModel", "同步插件供应商配置失败", error)
                    android.widget.Toast.makeText(
                        getApplication<Application>(),
                        str(R.string.settings_save_failed, error.message ?: error::class.simpleName ?: "Error"),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        refreshCacheSize()
        refreshAttachmentBytes()
        refreshLinux()
        refreshStorage()
        deviceAutomation.registerShizukuListener()
        refreshShizuku()
    }

    fun refreshCacheSize() {
        viewModelScope.launch { storage.refreshCacheSize() }
    }

    /** 清空可清理的应用缓存目录（见 [CacheCleaner]），保留数据库、设置、工作区与 Linux 环境。
     * 返回实际清理的字节数。 */
    suspend fun clearCache(): Long = storage.clearCache()

    /**
     * 手动清理全部子代理会话（1.23.108，批次 B-4）。
     *
     * 走 [com.mobileagent.data.repo.ChatRepository.deleteAllSubAgentSessions]：
     * 先删消息再删会话（Room 默认不开启外键强制，级联不会真的生效）。
     *
     * @return (删除的会话数, 删除的消息数)；失败返回 null 由调用方提示。
     */
    suspend fun clearSubAgentSessions(): Pair<Int, Int>? = com.mobileagent.util.runCatchingCancellable {
        locator.chatRepository.deleteAllSubAgentSessions()
    }.getOrNull()

    /** 当前子代理会话条数，设置页入口的副标题用。 */
    suspend fun subAgentSessionCount(): Int = com.mobileagent.util.runCatchingCancellable {
        locator.chatRepository.countSubAgentSessions()
    }.getOrDefault(0)

    /** 回收聊天附件目录里不再被任何消息引用的文件（见 [AttachmentCleaner]），返回释放字节数。 */
    suspend fun reclaimOrphanAttachments(): Long = storage.reclaimOrphanAttachments()

    /** 当前可回收的未引用附件字节数。 */
    fun refreshAttachmentBytes() {
        viewModelScope.launch { storage.refreshAttachmentBytes() }
    }

    // 三个文本字段都去首尾空白：粘贴 Key/URL 带换行或空格时，
    // 校验看着通过、请求却 401（`Bearer sk-xxx `）或 URL 解析失败。
    fun setBaseUrl(value: String) = providerConfig.setBaseUrl(value)
    fun setApiKey(value: String) = providerConfig.setApiKey(value)
    fun setModel(value: String) = providerConfig.setModel(value)
    fun setModel(providerId: String, model: String) = providerConfig.setModel(providerId, model)
    fun setQuickModel(value: String) = providerConfig.setQuickModel(value)
    fun setTranslateModel(value: String) = providerConfig.setTranslateModel(value)
    fun setOcrModel(value: String) = providerConfig.setOcrModel(value)
    fun setCompressModel(value: String) = providerConfig.setCompressModel(value)

    /**
     * 写入任务级模型覆盖（键见 model.ModelTask，落在 AppSettings.taskModelOverrides）。
     *
     * 空值＝删除该键：界面上「恢复继承」就是靠这个语义表达的——没有该键时
     * AppSettings.roleModelFor 会回退到对应角色槽位（title/memory 走快速模型，
     * summary/plan 走压缩模型）。值统一 trim：带前导空白的引用（" gpt-4o-mini"）
     * 解析不出供应商，会静默退化成对话模型，等于覆盖没生效却看不出来。
     * 整张 map 整写而不是单键写：setTaskModelOverrides 的落盘口径就是整表。
     */
    private val taskOverrideMutex = kotlinx.coroutines.sync.Mutex()

    fun setTaskModelOverride(task: String, value: String) {
        val trimmed = value.trim()
        update {
            taskOverrideMutex.withLock {
                val latest = store.settings.first().taskModelOverrides.toMutableMap()
                if (trimmed.isEmpty()) latest.remove(task) else latest[task] = trimmed
                store.setTaskModelOverrides(latest)
            }
        }
    }

    fun saveProviderModels(models: List<String>) = providerConfig.saveProviderModels(models)

    fun saveSelectedProviderModels(models: List<String>) = providerConfig.saveSelectedProviderModels(models)

    fun saveSelectedProviderModels(providerId: String, models: List<String>) =
        providerConfig.saveSelectedProviderModels(providerId, models)

    private val presetMutationMutex = kotlinx.coroutines.sync.Mutex()

    /** 新增或更新一个参数预设（WP-3.2）。 */
    fun saveChatParamPreset(preset: ChatParamPreset) = update {
        presetMutationMutex.withLock {
            val existing = decodeChatParamPresets(store.chatParamPresetsRaw.first())
            val next = upsertChatParamPreset(existing, preset)
            store.setChatParamPresets(encodeChatParamPresets(next))
        }
    }

    /** 删除参数预设并清理所有指向它的绑定（WP-3.2）。 */
    fun deleteChatParamPreset(id: String) = update {
        presetMutationMutex.withLock {
            val existing = decodeChatParamPresets(store.chatParamPresetsRaw.first())
            val next = existing.filterNot { it.id == id }
            store.setChatParamPresets(encodeChatParamPresets(next))
            val currentBindings = decodeChatParamBindings(store.chatParamBindingsRaw.first())
            val cleaned = ChatParamBindings(currentBindings.byPersona.filterValues { it != id })
            store.setChatParamBindings(encodeChatParamBindings(cleaned))
        }
    }

    /** 把某个助手绑定到一个参数预设（presetId 为 null 表示解除绑定，WP-3.2）。 */
    fun bindChatParamPreset(personaId: Long, presetId: String?) = update {
        presetMutationMutex.withLock {
            val currentBindings = decodeChatParamBindings(store.chatParamBindingsRaw.first())
            val next = setPersonaBinding(currentBindings, personaId, presetId)
            store.setChatParamBindings(encodeChatParamBindings(next))
        }
    }

    fun nextChatParamPresetId(): String = com.mobileagent.model.nextChatParamPresetId(_chatParamPresets.value)

    fun setTemperature(value: Double) = update { store.setTemperature(value) }
    fun setMaxRounds(value: Int) = update { store.setMaxToolRounds(value) }
    fun setStreamEnabled(value: Boolean) = update { store.setStreamEnabled(value) }
    fun setBrowserEvalEnabled(value: Boolean) = update { store.setBrowserEvalEnabled(value) }
    fun setSystemPrompt(value: String) = update { store.setSystemPrompt(value) }

    fun setToolPermission(permission: ToolPermission) =
        update { store.setToolPermission(permission) }

    fun setApiPath(value: String) = providerConfig.setApiPath(value)
    fun setExtraHeaders(value: String) = providerConfig.setExtraHeaders(value)


    fun setProviderEnabled(enabled: Boolean) = providerConfig.setProviderEnabled(enabled)

    fun setProviderEnabled(providerId: String, enabled: Boolean) =
        providerConfig.setProviderEnabled(providerId, enabled)

    fun setReplayReasoning(enabled: Boolean) = providerConfig.setReplayReasoning(enabled)

    fun setReplayReasoning(providerId: String, enabled: Boolean) =
        providerConfig.setReplayReasoning(providerId, enabled)

    fun setDisplayName(name: String) = providerConfig.setDisplayName(name)

    fun setDisplayName(providerId: String, name: String) = providerConfig.setDisplayName(providerId, name)

    fun saveProviderDraft(providerId: String, draft: ProviderDraft) = providerConfig.saveProviderDraft(providerId, draft)

    fun refreshApiKeyPools() = providerConfig.refreshApiKeyPools()



    fun saveApiKeyPool(pool: ProviderKeyPool, onComplete: (Result<Unit>) -> Unit = {}) = providerConfig.saveApiKeyPool(pool, onComplete)

    fun testApiKeyIndividually(providerId: String, keyId: String) = providerConfig.testApiKeyIndividually(providerId, keyId)

    fun resetApiKeyHealth(providerId: String, keyId: String) = providerConfig.resetApiKeyHealth(providerId, keyId)

    fun setEmbeddingModel(value: String) = providerConfig.setEmbeddingModel(value)

    fun probeEmbeddingModel() = providerConfig.probeEmbeddingModel()

    fun applyProbedEmbeddingModel() = providerConfig.applyProbedEmbeddingModel()

    fun deleteApiKeyPool(providerId: String) = providerConfig.deleteApiKeyPool(providerId)

    fun saveProviderConfig() = providerConfig.saveProviderConfig()

    fun saveProviderConfig(providerId: String) = providerConfig.saveProviderConfig(providerId)

    fun addProviderModel(model: String) = providerConfig.addProviderModel(model)

    fun addProviderModel(providerId: String, model: String) = providerConfig.addProviderModel(providerId, model)

    fun removeProviderModel(model: String) = providerConfig.removeProviderModel(model)

    fun removeProviderModel(providerId: String, model: String) =
        providerConfig.removeProviderModel(providerId, model)

    fun addPersona(name: String, systemPrompt: String) {
        viewModelScope.launch { locator.personaRepository.add(name, systemPrompt) }
    }

    fun updatePersona(persona: PersonaEntity) {
        viewModelScope.launch { locator.personaRepository.update(persona) }
    }

    fun deletePersona(id: Long) {
        viewModelScope.launch {
            // 删助手必须连带删掉它的会话（消息靠外键 CASCADE）。AI 的 assistant 工具走
            // 同一条 PersonaRepository.deleteWithSessions，两条入口行为靠这里对齐。
            locator.personaRepository.deleteWithSessions(id)
            if (_state.value.activePersonaId == id) store.setActivePersonaId(-1L)
        }
    }

    fun setThinkingLevel(level: ThinkingLevel) = update { store.setThinkingLevel(level) }

    fun setAutoMemory(value: Boolean) = update { store.setAutoMemory(value) }

    // ---- 记忆检索配置（1.19.3）：之前只有 prefs 键与纯函数，没有任何界面入口 ----
    /** 检索策略的当前值；界面打开时读一次，改动走下面四个 setter 即刻落 prefs。 */
    val recallConfig: StateFlow<MemoryRecallConfig> = _recallConfig.asStateFlow()

    fun setRecallTopK(value: Int) = update { store.setMemoryTopK(value) }

    fun setRecallQuota(value: Int) = update { store.setMemoryPerCategoryQuota(value) }

    /** 注入字符预算（1.23.99）：此前只有常量，界面与模型工具都没有入口。 */
    fun setRecallBudget(value: Int) = update { store.setMemoryBudgetChars(value) }

    fun setRecallCategoryOrder(order: List<String>) = update { store.setMemoryCategoryOrder(order) }

    fun setRecallTriggers(triggers: Map<String, List<String>>) = update { store.setMemoryTriggers(triggers) }

    /** 当前模板列表（1.19.3）；直接由 settings 解析，不额外维护一份状态。 */
    val recallPresets: StateFlow<List<RecallPreset>> = _recallPresets.asStateFlow()

    fun saveRecallPreset(name: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            presetMutationMutex.withLock {
                val current = store.memoryRecallConfig()
                val existing = decodeRecallPresets(store.settings.first().recallPresets)
                // 同名视为「覆盖」：用户按名字认模板，两份同名只会选错
                val sameName = existing.firstOrNull { it.name == name.trim() }
                val preset = RecallPreset(
                    id = sameName?.id ?: nextRecallPresetId(existing),
                    name = name.trim(),
                    categoryOrder = current.categoryOrder,
                    triggers = current.triggers,
                    topK = current.topK,
                    perCategoryQuota = current.perCategoryQuota,
                    // 预算一并存进模板（1.23.99）：漏了它，模板就只记住「条数」而丢掉
                    // 「总字符」，激活时两者对不上，用户会看到条数回了但预算没回。
                    budgetChars = current.budgetChars
                )
                store.setRecallPresets(upsertRecallPreset(existing, preset))
            }
        }
    }

    fun activateRecallPreset(preset: RecallPreset) {
        viewModelScope.launch { store.activateRecallPreset(preset) }
    }

    fun deleteRecallPreset(preset: RecallPreset) {
        viewModelScope.launch {
            presetMutationMutex.withLock {
                val settings = store.settings.first()
                val existing = decodeRecallPresets(settings.recallPresets)
                store.setRecallPresets(existing.filterNot { it.id == preset.id })
                // 删的是当前激活的那套：解除激活标记，但配置原样留着（用户手调的值不该被清掉）
                if (settings.activeRecallPresetId == preset.id) store.clearActiveRecallPreset()
            }
        }
    }

    fun addMemory(content: String, category: String = MEMORY_OTHER, personaId: Long? = null) {
        val value = content.trim()
        if (value.isEmpty()) return
        viewModelScope.launch { locator.memoryRepository.add(value, category, personaId) }
    }

    fun updateMemory(memory: MemoryEntity) {
        viewModelScope.launch { locator.memoryRepository.update(memory) }
    }

    fun deleteMemory(id: Long) {
        viewModelScope.launch { locator.memoryRepository.delete(id) }
    }

    /** 一键把这几条记忆提升为全局（清空归属助手，所有助手共享，1.21.20 M4）。 */
    fun promoteMemoriesToGlobal(ids: List<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch { locator.memoryRepository.promoteToGlobal(ids) }
    }

    fun saveTask(task: ScheduledTaskEntity) {
        viewModelScope.launch {
            if (task.id == 0L) {
                locator.scheduledTaskRepository.add(task)
            } else {
                locator.scheduledTaskRepository.update(task)
            }
        }
    }

    fun deleteTask(id: Long) {
        viewModelScope.launch { locator.scheduledTaskRepository.delete(id) }
    }

    fun setTaskEnabled(task: ScheduledTaskEntity, enabled: Boolean) {
        viewModelScope.launch {
            locator.scheduledTaskRepository.update(
                task.copy(enabled = enabled, updatedAt = System.currentTimeMillis())
            )
        }
    }

    fun runTaskNow(id: Long) {
        locator.scheduledTaskRepository.runNow(id)
    }

    /** 清空某任务的执行历史（WP-3.3）。 */
    fun clearTaskHistory(id: Long) {
        viewModelScope.launch { locator.scheduledTaskRepository.clearRunsForTask(id) }
    }

    fun saveMcpServer(server: McpServerConfig) = extensions.saveMcpServer(server)

    fun deleteMcpServer(id: String) = extensions.deleteMcpServer(id)

    fun setMcpServerEnabled(server: McpServerConfig, enabled: Boolean) =
        extensions.setMcpServerEnabled(server, enabled)

    fun refreshMcpServer(id: String) = extensions.refreshMcpServer(id)

    fun dismissExtensionMessage() = extensions.dismissExtensionMessage()

    /** 保存设备码流程的 client_id（空=未配置）。 */
    fun setGithubClientId(value: String) {
        val id = value.trim()
        // 先同步更新内存态再持久化：提交与 startDeviceFlow 之间不能有异步窗口，否则会读到旧值
        _state.update { it.copy(githubClientId = id) }
        viewModelScope.launch { store.setGithubClientId(id) }
    }

    fun dismissGithubMessage() = github.clearMessage()

    fun loginWithToken(token: String) = github.loginWithToken(token)

    fun startDeviceFlow() = github.startDeviceFlow()

    fun cancelDeviceFlow() = github.cancelDeviceFlow()

    fun logoutGithub() = github.logout()

    fun setSkillEnabled(skill: SkillConfig, enabled: Boolean) = extensions.setSkillEnabled(skill, enabled)

    fun deleteSkill(id: String) = extensions.deleteSkill(id)

    fun saveSkill(skill: SkillConfig) = extensions.saveSkill(skill)

    fun duplicateSkill(id: String) = extensions.duplicateSkill(id)

    fun revokePluginTrust(plugin: InstalledPlugin) = extensions.revokePluginTrust(plugin)

    fun updateDeclarativePlugin(pluginId: String, manifest: com.mobileagent.model.PluginManifest) =
        extensions.updateDeclarativePlugin(pluginId, manifest)

    suspend fun listPluginFiles(id: String): List<com.mobileagent.agent.extension.PluginFileEntry> =
        extensions.listPluginFiles(id)

    suspend fun readPluginTextFile(id: String, path: String): Result<String> =
        extensions.readPluginTextFile(id, path)

    fun notifyNoPluginUi() = extensions.notifyNoPluginUi()

    fun importSkill(uri: android.net.Uri) = extensions.importSkill(uri)

    fun installPlugin(uri: android.net.Uri) = extensions.installPlugin(uri)

    fun installBundledPlugin(assetId: String) = extensions.installBundledPlugin(assetId)

    fun deletePlugin(id: String) = extensions.deletePlugin(id)

    fun setPluginEnabled(plugin: InstalledPlugin, enabled: Boolean) = extensions.setPluginEnabled(plugin, enabled)

    fun importExternalPlugin(uri: android.net.Uri) = extensions.importExternalPlugin(uri)

    fun openPluginUi(id: String) = extensions.openPluginUi(id)

    fun runPluginUiAction(id: String, action: String, valuesJson: String) =
        extensions.runPluginUiAction(id, action, valuesJson)

    fun closePluginUi() = extensions.closePluginUi()

    fun refreshLinux() = linux.refresh()

    fun initLinux() = linux.init()

    fun resetLinux() = linux.reset()

    fun dismissLinuxMessage() = linux.dismissMessage()

    fun setLinuxCompatMode(enabled: Boolean) = linux.setCompatMode(enabled)

    fun selfCheckLinux() = linux.selfCheck()

    fun installPackages(preset: String) = linux.installPackages(preset)

    fun refreshStorage() {
        _storageGranted.value = locator.execBackend.storageRoot() != null
    }

    fun refreshDevice() = deviceAutomation.refreshDevice()

    fun refreshShizuku() = deviceAutomation.refreshShizuku()

    fun refreshRoot() = deviceAutomation.refreshRoot()

    fun selfCheckDevice() = deviceAutomation.selfCheckDevice()

    fun requestShizukuPermission() = deviceAutomation.requestShizukuPermission()

    fun refreshDeviceScripts() = deviceAutomation.refreshDeviceScripts()

    fun startDeviceRecording() = deviceAutomation.startDeviceRecording()

    fun saveDeviceRecording(name: String) = deviceAutomation.saveDeviceRecording(name)

    fun cancelDeviceRecording() = deviceAutomation.cancelDeviceRecording()

    fun runDeviceScript(name: String) = deviceAutomation.runDeviceScript(name)

    fun deleteDeviceScript(id: Long) = deviceAutomation.deleteDeviceScript(id)

    fun renameDeviceScript(id: Long, name: String) = deviceAutomation.renameDeviceScript(id, name)

    /** 切换语言：写入偏好后由界面重建 Activity 生效。 */
    fun setLanguage(language: AppLanguage) {
        LanguageStore.write(getApplication(), language)
        _language.value = language
    }

    fun setDeviceVision(enabled: Boolean) = deviceAutomation.setDeviceVision(enabled)

    fun setRootChannel(enabled: Boolean) = deviceAutomation.setRootChannel(enabled)

    fun selfCheckRoot() = deviceAutomation.selfCheckRoot()

    fun trustPlugin(plugin: InstalledPlugin) = extensions.trustPlugin(plugin)

    /** 把整体设置（仅变更字段）写盘——供“默认助手”编辑全局。 */
    fun applyGlobal(after: AppSettings) {
        val before = _state.value
        viewModelScope.launch {
            if (after.model != before.model) store.setModel(after.model)
            if (after.temperature != before.temperature) store.setTemperature(after.temperature)
            if (after.streamEnabled != before.streamEnabled) store.setStreamEnabled(after.streamEnabled)
            if (after.maxToolRounds != before.maxToolRounds) store.setMaxToolRounds(after.maxToolRounds)
            if (after.thinkingLevel != before.thinkingLevel) store.setThinkingLevel(after.thinkingLevel)
            if (after.systemPrompt != before.systemPrompt) store.setSystemPrompt(after.systemPrompt)
            if (after.enabledTools != before.enabledTools) {
                // 差集原子增删，不整体覆盖：并发下另一处（MCP 刷新/插件启用）新增的工具不会被写丢
                val (added, removed) = toolSetDelta(before.enabledTools, after.enabledTools)
                if (added.isNotEmpty()) store.addEnabledTools(added)
                if (removed.isNotEmpty()) store.removeEnabledTools(removed)
            }
        }
    }

    fun setActivePersona(id: Long) {
        viewModelScope.launch {
            store.setActivePersonaId(id)
            val persona = if (id >= 0) locator.personaRepository.get(id) else null
            persona?.workspaceUri?.let { uri -> locator.workspaceProvider.activate(uri) }
        }
    }

    /** 把选中的图片复制为助手头像并保存路径。 */
    fun saveAvatar(uri: android.net.Uri, persona: PersonaEntity) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val path = withContext(Dispatchers.IO) {
                val dir = java.io.File(app.filesDir, "avatars").apply { mkdirs() }
                val file = java.io.File(dir, "${java.util.UUID.randomUUID()}.png")
                runCatching {
                    val input = app.contentResolver.openInputStream(uri) ?: return@runCatching null
                    input.use { source ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(8192)
                            var total = 0L
                            while (true) {
                                val n = source.read(buf)
                                if (n <= 0) break
                                total += n
                                if (total > 10L * 1024L * 1024L) error("头像文件超过 10 MB 上限")
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    file.absolutePath
                }.onFailure { err ->
                    runCatching { file.delete() }
                    if (err is kotlinx.coroutines.CancellationException) throw err
                }.getOrNull()
            }
            if (path != null) {
                val latest = locator.personaRepository.get(persona.id)
                if (latest == null) {
                    withContext(Dispatchers.IO) { runCatching { java.io.File(path).delete() } }
                    return@launch
                }
                val oldPath = latest.avatarPath
                locator.personaRepository.update(latest.copy(avatarPath = path))
                if (!oldPath.isNullOrBlank() && oldPath != path) {
                    withContext(Dispatchers.IO) { runCatching { java.io.File(oldPath).delete() } }
                }
            }
        }
    }

    /** 当前注册的工具（供设置页展示与开关）。 */
    val tools: List<ToolInfo> get() = locator.toolRegistry.metadata()

    /**
     * 可选网页读取器（内置 + 已安装且已信任的插件）。
     * 每次读取都现取：插件安装/卸载/信任状态变化后设置页立即反映，不缓存。
     */
    val readUrlAdapters: List<WebAdapterOption>
        get() = locator.availableReadUrlAdapters()

    fun setSubAgentEnabled(enabled: Boolean) {
        // 不再读 _state 里的旧集合：整体写回会在并发拨开关时丢更新
        update { store.setToolEnabled("spawn_agent", enabled) }
    }

    fun setSttModel(model: String) {
        viewModelScope.launch { store.setSttModel(model) }
    }

    fun setVoiceSttEngine(engine: SttEngine) {
        viewModelScope.launch { store.setVoiceSttEngine(engine) }
    }

    fun setAmoled(enabled: Boolean) {
        viewModelScope.launch { store.setAmoled(enabled) }
    }

    fun setSmoothStream(enabled: Boolean) {
        viewModelScope.launch { store.setSmoothStream(enabled) }
    }

    fun setShowModelName(value: Boolean) {
        viewModelScope.launch { store.setShowModelName(value) }
    }

    fun setShowTimestamp(value: Boolean) {
        viewModelScope.launch { store.setShowTimestamp(value) }
    }

    fun setShowMessageMeta(value: Boolean) {
        viewModelScope.launch { store.setShowMessageMeta(value) }
    }

    /** 任务进度条显隐：只影响渲染，不动 planJson。 */
    fun setShowTaskProgress(value: Boolean) {
        viewModelScope.launch { store.setShowTaskProgress(value) }
    }

    fun setShowUserAvatar(value: Boolean) {
        viewModelScope.launch { store.setShowUserAvatar(value) }
    }

    fun setBubbleOpacity(value: Float) {
        viewModelScope.launch { store.setBubbleOpacity(value) }
    }

    fun setChatFontScale(value: Float) {
        viewModelScope.launch { store.setChatFontScale(value) }
    }

    fun setAutoConvertLongTextToDoc(value: Boolean) {
        viewModelScope.launch { store.setAutoConvertLongTextToDoc(value) }
    }

    fun setLongTextToDocThreshold(value: Int) {
        viewModelScope.launch { store.setLongTextToDocThreshold(value) }
    }

    fun refreshLog() = backupLog.refreshLog()

    fun deleteLogEntry(entry: LogEntry) = backupLog.deleteLogEntry(entry)

    fun exportBackup(uri: Uri, passphrase: CharArray? = null) = backupLog.exportBackup(uri, passphrase)

    fun importBackup(uri: Uri, passphraseProvider: (suspend () -> CharArray?)? = null) =
        backupLog.importBackup(uri, passphraseProvider)

    suspend fun probeBackupFormat(uri: Uri): BackupCrypto.Format = backupLog.probeBackupFormat(uri)

    fun deleteFavorite(id: Long) {
        viewModelScope.launch { locator.favoriteRepository.delete(id) }
    }

    fun clearLog() = backupLog.clearLog()

    /** 加载指定范围的统计与第一页记录。 */
    fun loadStats(range: StatsRange) = stats.loadStats(range)

    fun statsPage(index: Int) = stats.statsPage(index)

    fun deleteStat(id: Long) = stats.deleteStat(id)

    /** 删除当前时间范围内的全部调用记录（详见 [TokenStatsController.deleteStatsInRange]）。 */
    fun deleteStatsInRange() = stats.deleteStatsInRange()

    /** 按供应商分组删除（详见 [TokenStatsController.deleteProviderGroup]）。 */
    fun deleteProviderGroup(key: String) = stats.deleteProviderGroup(key)

    /** 按模型分组删除（详见 [TokenStatsController.deleteModelGroup]）。 */
    fun deleteModelGroup(key: String) = stats.deleteModelGroup(key)

    /** 清空全部调用记录，汇总/趋势/分组保留历史累计。 */
    fun clearStats() = stats.clearStats()

    /** 彻底清零调用记录与历史累计存档。 */
    fun clearAllStatsIncludingArchive() = stats.clearAllIncludingArchive()

    /** 导出当前时间范围的调用明细 CSV。 */
    fun exportTokenStatsCsv(): String = stats.exportCsv()

    fun setSubAgentModel(value: String) = update { store.setSubAgentModel(value) }

    fun setSubAgentTools(names: Set<String>) = update { store.setSubAgentTools(names) }

    /** 子代理工具回到「跟随全局」（清空覆盖）。 */
    fun followGlobalSubAgentTools() = update { store.inheritSubAgentTools() }

    fun setSubAgentMaxRounds(value: Int) = update { store.setSubAgentMaxRounds(value) }

    fun setSubAgentConcurrency(value: Int) = update { store.setSubAgentConcurrency(value) }

    /** 团队总 token 软预算（1.21.23）；0 = 不限。 */
    fun setSubAgentTeamBudget(value: Int) = update { store.setSubAgentTeamBudget(value) }

    /** 保存角色模板列表（1.19.0）。 */
    fun setSubAgentRoles(roles: List<com.mobileagent.agent.SubAgentRole>) =
        update { store.setSubAgentRoles(roles) }

    fun setAutoCompress(value: Boolean) = update { store.setAutoCompress(value) }

    /** 上下文窗口（token）：0 = 未指定，压缩阈值回落 40_000 字符；上限钳在 [TokenBudget.MAX_WINDOW_TOKENS]。 */
    fun setContextWindowTokens(value: Int) = update {
        store.setContextWindowTokens(value.coerceIn(TokenBudget.UNSET_WINDOW_TOKENS, TokenBudget.MAX_WINDOW_TOKENS))
    }

    /**
     * 当前模型的「最大输出 tokens」（1.23.36 D）。
     *
     * 写入能力覆盖表（USER 优先级），预算计划与请求预检读同一份解析结果，改完下一轮即生效。
     * `null` = 清除覆盖，回落到 Provider / 内置目录。此前 UI 没有入口，用户只能被动接受
     * high 档 32,768 的输出预留，128K 窗口下白白少掉四分之一的输入额度。
     */
    fun setMaxOutputTokens(value: Int?) = update {
        presetMutationMutex.withLock {
            val current = _state.value
            if (current.model.isBlank()) return@withLock
            store.setModelCapabilityOverrides(
                upsertMaxOutputOverride(
                    current.modelCapabilityOverrides,
                    current.model,
                    value?.coerceIn(TokenBudget.MIN_OUTPUT_TOKENS, TokenBudget.MAX_OUTPUT_TOKENS)
                )
            )
        }
    }

    fun setFallbackModel(value: String) = update { store.setFallbackModel(value) }

    fun setImageModel(value: String) = update { store.setImageModel(value) }
    fun setVideoModel(value: String) = update { store.setVideoModel(value) }

    /**
     * 收藏/取消收藏模型（id 为 `providerId|model`）。
     *
     * 1.23.74：改为 store 内的原子读改写。旧写法读 `_state.value.favoriteModels` 快照再整体
     * 写回，连点两次（或设置页与模型浮层同时点）会拿到同一份旧值，后写覆盖前写 → 丢一次收藏。
     */
    fun toggleFavoriteModel(id: String) = update { store.toggleFavoriteModel(id) }

    fun setShellAllowlist(value: String) = update { store.setShellAllowlist(value) }

    fun setConfirmHighRisk(value: Boolean) = update { store.setConfirmHighRisk(value) }

    fun setLazyPluginSchemas(value: Boolean) = update { store.setLazyPluginSchemas(value) }

    fun setMountSdcard(value: Boolean) = update { store.setMountSdcard(value) }

    fun setInputPricePerM(value: Double) {
        // 同步刷新统计页镜像：单字段原子更新，避免连调 setOutputPricePerM 时读到旧 _state 覆盖前写
        stats.mirrorInputPrice(value)
        update { store.setInputPricePerM(value) }
    }

    fun setOutputPricePerM(value: Double) {
        stats.mirrorOutputPrice(value)
        update { store.setOutputPricePerM(value) }
    }

    fun setPricesPerM(input: Double, output: Double) {
        stats.mirrorPrices(input, output)
        update {
            store.setInputPricePerM(input)
            store.setOutputPricePerM(output)
        }
    }

    fun setToolEnabled(name: String, enabled: Boolean) {
        // 原子单开关：旧写法读 _state.enabledTools 再整体写回，快速连拨两个开关会后写覆盖前写
        update { store.setToolEnabled(name, enabled) }
    }

    /**
     * 设置首选网页读取器（空串 = 自动）。
     *
     * 只有设置页调用它：`preferred_read_url_adapter` 是敏感键，`settings` 工具已不可写。
     * 写入后 `WebToolSource.cacheKey()` 含该值，工具注册表下一轮即重建，无需重启。
     */
    fun setPreferredReadUrlAdapter(adapterId: String) =
        update { store.setPreferredReadUrlAdapter(adapterId.trim()) }

    fun setProviderId(value: String) = providerConfig.setProviderId(value)

    fun selectProvider(id: String, onComplete: (Result<Unit>) -> Unit = {}) = providerConfig.selectProvider(id, onComplete)

    fun selectProviderAndModel(id: String, model: String) = providerConfig.selectProviderAndModel(id, model)

    fun createProvider(
        templateId: String,
        name: String,
        apiKey: String,
        baseUrl: String,
        apiPath: String,
        onComplete: (Result<Unit>) -> Unit = {}
    ) = providerConfig.createProvider(templateId, name, apiKey, baseUrl, apiPath, onComplete)

    fun deleteProvider(id: String) = providerConfig.deleteProvider(id)



    fun testConnection(apiKey: String, baseUrl: String, apiPath: String, model: String) =
        providerConfig.testConnection(apiKey, baseUrl, apiPath, model)

    fun testConnection(providerId: String, apiKey: String, baseUrl: String, apiPath: String, model: String) =
        providerConfig.testConnection(providerId, apiKey, baseUrl, apiPath, model)

    fun fetchModels() = providerConfig.fetchModels()

    fun fetchModels(providerId: String) = providerConfig.fetchModels(providerId)



    override fun onCleared() {
        deviceAutomation.unregisterShizukuListener()
        super.onCleared()
    }

    private fun update(block: suspend () -> Unit) {
        launchGuarded(block)
    }

    /**
     * 写设置的统一入口：写入失败（Keystore 不可用导致 `encryptOrThrow` 拒绝明文保存、DataStore 写盘失败等）
     * 时记日志并弹出可见提示，而不是让未捕获的协程异常杀掉进程。取消异常必须原样抛出。
     * 注意：这里只负责「失败可见、不崩」，并不放宽 fail-closed——失败时什么都没有被写进去。
     */
    private fun launchGuarded(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.error("SettingsViewModel", "保存设置失败", error)
                android.widget.Toast.makeText(
                    getApplication<Application>(),
                    str(R.string.settings_save_failed, error.message ?: error::class.simpleName),
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) = update { store.setThemeMode(mode) }
    fun setThemePalette(palette: ThemePalette) = update { store.setThemePalette(palette) }
    fun setCustomThemePalette(palette: ThemeCustomPalette) = update { store.setCustomThemePalette(palette) }
    fun setDynamicColor(enabled: Boolean) = update { store.setDynamicColor(enabled) }
    fun setVerbosity(level: Verbosity) = update { store.setVerbosity(level) }
    fun setPerfMode(mode: PerfMode) = update { store.setPerfMode(mode) }
    fun setQuickPrompts(prompts: List<QuickPrompt>) = update { store.setQuickPrompts(prompts) }
}
