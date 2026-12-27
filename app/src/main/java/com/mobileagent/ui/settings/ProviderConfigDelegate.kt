@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package com.mobileagent.ui.settings

import com.mobileagent.data.prefs.*
import kotlinx.coroutines.flow.update
import android.app.Application
import androidx.lifecycle.viewModelScope
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.util.humanizeError
import com.mobileagent.util.parseHeaders
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.data.repo.EmbeddingModelDiscovery
import com.mobileagent.data.repo.EmbeddingProbe
import com.mobileagent.model.decodeRecallPresets
import com.mobileagent.model.nextRecallPresetId
import com.mobileagent.model.upsertRecallPreset
import com.mobileagent.model.AppSettings
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.parsePluginUi
import com.mobileagent.model.toolSetDelta
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.StoredProviderConfig
import com.mobileagent.model.resolveSyncedPluginDisplayName
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.model.StoredApiKeyHealth
import com.mobileagent.model.decodeChatParamPresets
import com.mobileagent.model.encodeChatParamPresets
import com.mobileagent.model.decodeChatParamBindings
import com.mobileagent.model.encodeChatParamBindings
import com.mobileagent.model.upsertChatParamPreset
import com.mobileagent.model.setPersonaBinding
import com.mobileagent.agent.tools.buildSkillPackageFromBytes
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.isPluginProviderId
import com.mobileagent.model.pluginProviderId
import com.mobileagent.model.mergeProviderConfig
import com.mobileagent.model.ProviderDraft
import com.mobileagent.model.applyProviderDraft
import com.mobileagent.model.sanitizeApiKeyField
import com.mobileagent.model.resolveProviderSlot
import com.mobileagent.model.saveCurrentProviderInto
import com.mobileagent.model.saveProviderModelsInto
import com.mobileagent.model.selectModelInto
import com.mobileagent.model.upsertProviderConfig
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.WireMessage
import com.mobileagent.net.createProviderClient
import com.mobileagent.net.upsertMaxOutputOverride
import com.mobileagent.model.ROLE_USER
import kotlinx.serialization.json.JsonPrimitive
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job


/**
 * 供应商与 Key 池配置委托（第 4 阶段从 [SettingsViewModel] 抽出的 ProviderConfigDelegate）。
 *
 * 职责边界：供应商配置读写与草稿保存、Key 池保存/健康状态同步、连通性测试与模型拉取、
 * Embedding 探测、自建供应商增删与切换。所有业务落库与状态流转逐行搬自 SettingsViewModel。
 */
internal class ProviderConfigDelegate(
    private val locator: ServiceLocator,
    private val scope: CoroutineScope,
    private val app: Application,
    /** 当前设置快照（由 SettingsViewModel._state.value 提供）。 */
    private val currentSettings: () -> AppSettings
) {
    private val store = locator.settingsStore

    private fun str(id: Int, vararg args: Any?): String = app.getString(id, *args)

    private val _apiKeyPools = MutableStateFlow<List<ProviderKeyPool>>(emptyList())
    val apiKeyPools: StateFlow<List<ProviderKeyPool>> = _apiKeyPools.asStateFlow()

    private val _apiKeyTestResults = MutableStateFlow<Map<String, String>>(emptyMap())
    val apiKeyTestResults: StateFlow<Map<String, String>> = _apiKeyTestResults.asStateFlow()
    private val apiKeyTestJobs = mutableMapOf<String, Job>()
    /** 串行化供应商配置列表的读-改-写，避免并发修改互相覆盖。 */
    private val providerConfigMutex = Mutex()

    private val _fetchingModels = MutableStateFlow(false)
    val fetchingModels: StateFlow<Boolean> = _fetchingModels.asStateFlow()

    private val _fetchedModels = MutableStateFlow<List<String>>(emptyList())
    val fetchedModels: StateFlow<List<String>> = _fetchedModels.asStateFlow()

    private val _fetchError = MutableStateFlow<String?>(null)
    val fetchError: StateFlow<String?> = _fetchError.asStateFlow()

    /**
     * Embedding 模型自动探测状态（1.23.108）。
     *
     * 背景：`/models` 协议层没有「是不是 embedding 模型」的字段，供应商也常常不返回向量模型，
     * 所以「自动填」不能靠猜——先按模型名词族挑候选（[com.mobileagent.data.repo.EmbeddingModelDiscovery]），
     * 再对候选逐个发一次真实的 `/embeddings` 请求，**以请求结果为准**判定可用并回填。
     */
    private val _embeddingProbe = MutableStateFlow(EmbeddingProbeState())
    val embeddingProbe: StateFlow<EmbeddingProbeState> = _embeddingProbe.asStateFlow()

    /** 模型连通性测试（1.20.0）：null = 未测过；Testing 中；Ok 带延迟；Failed 带人话错误。 */
    private val _testState = MutableStateFlow<ModelTestResult?>(null)
    val testState: StateFlow<ModelTestResult?> = _testState.asStateFlow()

    /**
     * 启动 Key 池订阅：先加载一次，随后随健康状态版本变化去抖刷新（与原 init 两个 launch 同序）。
     */
    fun start() {
        scope.launch { loadApiKeyPools() }
        scope.launch {
            locator.apiKeyPoolManager.healthVersion.debounce(350).collect { loadApiKeyPools() }
        }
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
        scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.error("SettingsViewModel", "保存设置失败", error)
                android.widget.Toast.makeText(
                    app,
                    str(R.string.settings_save_failed, error.message ?: error::class.simpleName),
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun setBaseUrl(value: String) = update { store.setBaseUrl(stripLineBreaks(value).trim()) }

    fun setApiKey(value: String) = update { store.setApiKey(sanitizeApiKeyField(value)) }

    fun setModel(value: String) = setModel(currentSettings().providerId, value)

    /**
     * 为指定供应商选模型：目标是当前供应商时写全局槽位，否则只写该供应商条目。
     * 两种情况都同步条目里的 model（槽位 + 条目双份存储，只写槽位的话切走再切回
     * 会被条目里的旧模型名盖回）。
     */
    fun setModel(providerId: String, model: String) {
        update {
            providerConfigMutex.withLock {
                val s = store.settings.first()
                if (providerId == s.providerId) store.setModel(model)
                store.setProviderConfigs(selectModelInto(s.providerConfigs, providerId, model))
            }
        }
    }

    fun setQuickModel(value: String) = update { store.setQuickModel(value) }

    fun setTranslateModel(value: String) = update { store.setTranslateModel(value) }

    fun setOcrModel(value: String) = update { store.setOcrModel(value) }

    fun setCompressModel(value: String) = update { store.setCompressModel(value) }

    /** 把拉取并勾选的模型存为当前供应商的可用模型集。 */
    fun saveProviderModels(models: List<String>) = saveProviderModels(currentSettings().providerId, models)

    /** 保存用户勾选的模型清单；当前模型不在清单里时切到第一个，避免发已不存在的模型 ID。 */
    fun saveSelectedProviderModels(models: List<String>) =
        saveSelectedProviderModels(currentSettings().providerId, models)

    /** 同上，但作用于明确指定的供应商 [providerId]（详情页可能不是当前供应商）。 */
    fun saveSelectedProviderModels(providerId: String, models: List<String>) {
        update {
            providerConfigMutex.withLock {
                val current = store.settings.first()
                val activeModel = if (providerId == current.providerId) {
                    current.model
                } else {
                    current.providerConfigs.firstOrNull { it.providerId == providerId }?.model.orEmpty()
                }
                val nextModel = if (models.isNotEmpty() && activeModel !in models) models.first() else null
                val updated = saveProviderModelsInto(
                    current.providerConfigs, providerId, models, nextModel, current
                )
                if (nextModel != null && providerId == current.providerId) {
                    store.setModel(nextModel)
                }
                store.setProviderConfigs(updated)
            }
        }
    }

    /**
     * 将模型清单写回明确指定的供应商，而不是异步回调发生时「当前选中的供应商」。
     * 插件拉取模型可能晚于用户切换供应商返回；使用当前 providerId 会污染另一个供应商的模型列表。
     *
     * 传入 current 让纯函数在 id 匹配时先并全局槽位：详情页里刚编辑还没落库的
     * apiKey/baseUrl/apiPath/extraHeaders 只存在于槽位，不并进来就会「改了又变」。
     */
    private fun saveProviderModels(providerId: String, models: List<String>, modelOverride: String? = null) {
        update {
            providerConfigMutex.withLock {
                val current = store.settings.first()
                val updated = saveProviderModelsInto(
                    current.providerConfigs, providerId, models, modelOverride, current
                )
                store.setProviderConfigs(updated)
            }
        }
    }

    fun setApiPath(value: String) = update { store.setApiPath(value.trim()) }

    fun setExtraHeaders(value: String) = update { store.setExtraHeaders(value) }

    private fun upsertCurrentConfig(transform: (ProviderConfig) -> ProviderConfig) =
        upsertConfig(currentSettings().providerId, transform)

    /**
     * 按明确指定的 [providerId] 改写该供应商条目，不碰其它条目。
     * 只有目标仍是当前供应商时才把全局槽位并进条目并刷新运行时池（保持「详情页编辑即时生效」），
     * 对非当前供应商写入不能动槽位，否则会把当前供应商的配置串改掉。
     */
    private fun upsertConfig(providerId: String, transform: (ProviderConfig) -> ProviderConfig) {
        update {
            providerConfigMutex.withLock {
                val s = store.settings.first()
                val list = upsertProviderConfig(s.providerConfigs, providerId, s, transform)
                store.setProviderConfigs(list)
                if (providerId == s.providerId) reloadProviderPoolIntoRuntime(providerId)
            }
        }
    }

    fun setProviderEnabled(enabled: Boolean) = setProviderEnabled(currentSettings().providerId, enabled)

    fun setProviderEnabled(providerId: String, enabled: Boolean) =
        upsertConfig(providerId) { it.copy(enabled = enabled) }

    /** 是否把思考过程（reasoningContent）回传给接口。条目级开关，不需要点保存。 */
    fun setReplayReasoning(enabled: Boolean) =
        setReplayReasoning(currentSettings().providerId, enabled)

    fun setReplayReasoning(providerId: String, enabled: Boolean) =
        upsertConfig(providerId) { it.copy(replayReasoning = enabled) }

    fun setDisplayName(name: String) = setDisplayName(currentSettings().providerId, name)

    fun setDisplayName(providerId: String, name: String) =
        upsertConfig(providerId) { it.copy(displayName = name) }

    /**
     * 提交详情页草稿：目标是**草稿所属**的供应商 [providerId]，不是提交时刻的当前供应商。
     *
     * 离页 onDispose 提交时用户可能已经切到另一家（甚至切到插件供应商），此时
     * setApiKey/setDisplayName 一类按当前 providerId 定位的 setter 会把本页草稿写串到新那家。
     * 只有目标恰好仍是当前供应商时才同步全局槽位，保持「详情页编辑即时生效」的原语义。
     */
    fun saveProviderDraft(providerId: String, draft: ProviderDraft) {
        update {
            providerConfigMutex.withLock {
                // 在协程内从 DataStore 读取权威快照，避免快速连续保存/离页时用过期 StateFlow 覆盖刚写入的 Key。
                val s = store.settings.first()
                val next = applyProviderDraft(s.providerConfigs, providerId, draft)
                store.setProviderConfigs(next)
                if (providerId == s.providerId) {
                    store.switchProviderSlot(
                        resolveProviderSlot(next, providerId).copy(model = s.model),
                        expectedCurrentProviderId = providerId
                    )
                }
                // 无论是否为当前供应商，都同步刷新运行时 Key 池与 UI 池状态（角色模型/子代理可能直接使用非当前供应商）。
                reloadProviderPoolIntoRuntime(providerId)
                loadApiKeyPools()
            }
        }
    }

    /** 刷新加密保存的多 Key 池；UI 只应显示掩码，不显示 secret 明文。 */
    fun refreshApiKeyPools() {
        scope.launch { loadApiKeyPools() }
    }

    /**
     * 配置/槽位变更后，把该供应商的池同步进运行时 ApiKeyPoolManager。
     * 缺了这一步，新增/切换供应商后运行时 hasConfiguredPool(providerId)==false，
     * 请求会退到 fallback（旧 key 或空 key）而报 401/403——用户在 Key 池手动重加一次
     * 相同 key 才触发 saveApiKeyPool→replacePool 注册，正是这个缺口的表现。
     */
    private suspend fun reloadProviderPoolIntoRuntime(providerId: String) {
        val pool = store.providerKeyPools().firstOrNull { it.providerId == providerId }
        if (pool != null) {
            locator.apiKeyPoolManager.replacePool(pool)
        } else {
            // 无池配置时用空池占位，确保 hasConfiguredPool 语义稳定（fallback 路径由 client 自行判断）。
            locator.apiKeyPoolManager.replacePool(ProviderKeyPool(providerId))
        }
    }

    private suspend fun loadApiKeyPools() {
        val pools = store.providerKeyPools()
        _apiKeyPools.value = pools.map { pool ->
            pool.copy(entries = pool.entries.map { entry ->
                val health = locator.apiKeyPoolManager.health(pool.providerId, entry.id)
                entry.copy(
                    secret = "",
                    hasSecret = entry.hasSecret,
                    health = StoredApiKeyHealth(
                        consecutiveFailures = health.consecutiveFailures,
                        cooldownUntilEpochMs = health.cooldownUntilEpochMs,
                        invalid = health.invalid,
                        totalUses = health.totalUses,
                        lastUsedAtEpochMs = health.lastUsedAtEpochMs,
                        lastErrorCode = health.lastErrorCode
                    )
                )
            })
        }
    }

    /** 保存某供应商 Key 池；在存储与运行时调度器同步完成后回调 UI。 */
    fun saveApiKeyPool(pool: ProviderKeyPool, onComplete: (Result<Unit>) -> Unit = {}) {
        scope.launch {
            val result = try {
                // SettingsStore 在原始密文层合并未修改的 Key，避免 Keystore 解密失败时覆盖旧密文。
                store.setProviderKeyPool(pool)
                store.providerKeyPools().firstOrNull { it.providerId == pool.providerId }
                    ?.let(locator.apiKeyPoolManager::replacePool)
                loadApiKeyPools()
                val prefix = "${pool.providerId}::"
                synchronized(apiKeyTestJobs) {
                    apiKeyTestJobs.entries.removeAll { (k, job) ->
                        if (k.startsWith(prefix)) {
                            job.cancel()
                            true
                        } else {
                            false
                        }
                    }
                }
                _apiKeyTestResults.update { it.filterKeys { key -> !key.startsWith(prefix) } }
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.error("key_pool", "保存 API Key 池失败：${error.message}")
                Result.failure(error)
            }
            onComplete(result)
        }
    }

    /** 对指定供应商的指定 Key 做独立连通性测试；不租用/污染池内健康状态。 */
    fun testApiKeyIndividually(providerId: String, keyId: String) {
        val settings = currentSettings()
        val currentProvider = settings.providerId == providerId
        val config = settings.providerConfigs.firstOrNull { it.providerId == providerId }
        val resultKey = "$providerId::$keyId"
        _apiKeyTestResults.update { it + (resultKey to "testing") }
        var currentJob: Job? = null
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val result = try {
                val entry = store.providerKeyPools().firstOrNull { it.providerId == providerId }
                    ?.entries?.firstOrNull { it.id == keyId && it.enabled }
                    ?: error("该 Key 不存在或已禁用")
                check(entry.secret.isNotBlank()) { "该 Key 尚未配置" }
                val baseUrl = config?.baseUrl?.takeIf { it.isNotBlank() }
                    ?: settings.baseUrl.takeIf { currentProvider }.orEmpty()
                val apiPath = config?.apiPath?.takeIf { it.isNotBlank() }
                    ?: settings.apiPath.takeIf { currentProvider }.orEmpty()
                val extraHeaders = config?.extraHeaders?.takeIf { it.isNotBlank() }
                    ?: settings.extraHeaders.takeIf { currentProvider }.orEmpty()
                val model = config?.model?.takeIf { it.isNotBlank() }
                    ?: settings.model.takeIf { currentProvider }.orEmpty()
                check(baseUrl.isNotBlank()) { "当前供应商未配置 Base URL" }
                check(model.isNotBlank()) { "当前供应商未配置测试模型" }
                withContext(Dispatchers.IO) {
                    createProviderClient(
                        baseUrl, entry.secret, apiPath, parseHeaders(extraHeaders)
                    ).chat(
                        ChatRequest(
                            model = model,
                            messages = listOf(WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive("Reply ok.")), WireMessage(role = ROLE_USER, content = JsonPrimitive("ping"))),
                            temperature = 0.0,
                            maxTokens = 1
                        )
                    )
                }
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            val stillLatest = synchronized(apiKeyTestJobs) {
                val latest = apiKeyTestJobs[resultKey] === currentJob
                if (latest) apiKeyTestJobs.remove(resultKey)
                latest
            }
            if (stillLatest) {
                _apiKeyTestResults.update {
                    it + (resultKey to result.fold({ "success" }, { "failed: ${it.message ?: it::class.simpleName}" }))
                }
            }
        }
        currentJob = job
        synchronized(apiKeyTestJobs) {
            apiKeyTestJobs.put(resultKey, job)?.cancel()
        }
        job.start()
    }

    /** 用户确认 Key 已修正后，清除 401 无效标记与冷却状态。 */
    fun resetApiKeyHealth(providerId: String, keyId: String) {
        locator.apiKeyPoolManager.resetKey(providerId, keyId)
        refreshApiKeyPools()
    }

    /** 空模型名表示关闭向量记忆；启用后新增/更新记忆与召回查询都会走 Embedding Key 池。 */
    fun setEmbeddingModel(value: String) = update { store.setEmbeddingModel(value.trim()) }

    /**
     * 自动探测可用的 Embedding 模型（1.23.108）。
     *
     * 两步，缺一不可：
     * 1. `GET /models` 拿全量模型 id，用 [com.mobileagent.data.repo.EmbeddingModelDiscovery]
     *    按通用词族挑出「像向量模型」的候选（协议层没有能力字段，只能按名字缩小范围）；
     * 2. 对候选逐个真发一次 `POST /embeddings`（input 只有 "ping"），**第一个成功的即为可用**，
     *    记下模型名与向量维度回填。
     *
     * 刻意不做的事：
     * - 不写死任何供应商/插件的模型名——候选完全来自该供应商自己的 `/models` 返回；
     * - 不把「名字像 embedding」当成可用——没有第 2 步的实测就只给候选、不给结论；
     * - 探测失败不改动已保存的设置（[setEmbeddingModel] 只在用户点回填时才调用）。
     *
     * 探测最多试 [EMBEDDING_PROBE_MAX_TRIES] 个候选，避免候选多时打出一串请求。
     */
    private var embeddingProbeJob: kotlinx.coroutines.Job? = null
    private var embeddingProbeSeq = 0L
    private var embeddingProbeProviderId: String? = null

    fun probeEmbeddingModel() {
        val settings = currentSettings()
        if (settings.baseUrl.isBlank() && !isPluginProviderId(settings.providerId)) {
            _embeddingProbe.value = EmbeddingProbeState(message = str(R.string.msg_fetch_no_base_url))
            return
        }
        if (_embeddingProbe.value.probing) return
        embeddingProbeJob?.cancel()
        val seq = ++embeddingProbeSeq
        val targetProviderId = settings.providerId
        embeddingProbeProviderId = targetProviderId
        embeddingProbeJob = scope.launch {
            _embeddingProbe.value = EmbeddingProbeState(probing = true)
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val client = locator.createPooledProviderClientForSettings(settings)
                    // 编排逻辑抽在 EmbeddingProbe 里（纯 JVM 可测）：这里只负责把真实 client 接进去，
                    // 并按 Outcome 决定显示哪条文案。
                    val outcome = EmbeddingProbe.run(
                        maxTries = EMBEDDING_PROBE_MAX_TRIES,
                        listModels = { client.listModels() },
                        embed = { candidate -> client.embed(listOf("ping"), candidate) }
                    )
                    EmbeddingProbeState(
                        probing = false,
                        candidates = outcome.candidates,
                        verifiedModel = outcome.verifiedModel,
                        verifiedDim = outcome.verifiedDim,
                        modelsAvailable = outcome.modelsAvailable,
                        message = when {
                            outcome.verified -> null
                            !outcome.modelsAvailable -> str(R.string.recall_embedding_probe_no_models)
                            outcome.candidates.isEmpty() -> str(R.string.recall_embedding_probe_no_candidate)
                            else -> str(
                                R.string.recall_embedding_probe_failed,
                                outcome.lastError ?: str(R.string.recall_embedding_probe_unknown_error)
                            )
                        }
                    )
                }
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                EmbeddingProbeState(
                    probing = false,
                    message = str(
                        R.string.recall_embedding_probe_failed,
                        error.message ?: error::class.simpleName
                    )
                )
            }
            if (seq == embeddingProbeSeq && currentSettings().providerId == targetProviderId) {
                _embeddingProbe.value = result
            }
        }
    }

    /** 把探测验证通过的模型名写进设置（用户点「用它」时才落库，探测本身不偷偷改设置）。 */
    fun applyProbedEmbeddingModel() {
        if (embeddingProbeProviderId != currentSettings().providerId) return
        val verified = _embeddingProbe.value.verifiedModel?.takeIf { it.isNotBlank() } ?: return
        setEmbeddingModel(verified)
    }

    /** 删除某供应商的 Key 池；旧的单 Key 配置保持不变。 */
    fun deleteApiKeyPool(providerId: String) {
        scope.launch {
            store.removeProviderKeyPool(providerId)
            locator.apiKeyPoolManager.replacePool(ProviderKeyPool(providerId))
            refreshApiKeyPools()
        }
    }

    /** 显式保存当前供应商配置（把 apiKey/baseUrl/模型/显示名落进 providerConfigs）。 */
    fun saveProviderConfig() = saveProviderConfig(currentSettings().providerId)

    fun saveProviderConfig(providerId: String) = upsertConfig(providerId) { it }

    fun addProviderModel(model: String) = addProviderModel(currentSettings().providerId, model)

    fun addProviderModel(providerId: String, model: String) {
        val value = model.trim()
        if (value.isEmpty()) return
        upsertConfig(providerId) { it.copy(models = (it.models + value).distinct()) }
    }

    fun removeProviderModel(model: String) = removeProviderModel(currentSettings().providerId, model)

    fun removeProviderModel(providerId: String, model: String) {
        upsertConfig(providerId) { it.copy(models = it.models.filterNot { m -> m == model }) }
    }

    fun setProviderId(value: String) = update { store.setProviderId(value) }

    /**
     * 选供应商：先存下当前供应商的配置，再切到目标供应商并载入它的配置。
     * [id] 可以是预设 id，也可以是自建供应商的 `custom:…`。
     */
    fun selectProvider(id: String, onComplete: (Result<Unit>) -> Unit = {}) {
        scope.launch {
            // 当前项再次点击只打开详情页，不重写所有供应商配置，也不重复触发 Keystore 加密。
            val result = try {
                providerConfigMutex.withLock {
                    val current = store.settings.first()
                    if (id != current.providerId) {
                        if (isPluginProviderId(id) && current.providerConfigs.firstOrNull { it.providerId == id }?.pluginAvailable != true) {
                            error("插件供应商不可用：$id")
                        }
                        val configs = current.providerConfigs.toMutableList()
                        saveCurrentInto(configs, current)
                        store.setProviderConfigs(configs)
                        switchToProvider(configs, id)
                    }
                }
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.error("SettingsViewModel", "切换供应商失败（target=$id）", error)
                Result.failure(error)
            }
            if (result.isSuccess) {
                _fetchedModels.value = emptyList()
                _fetchError.value = null
            }
            onComplete(result)
        }
    }

    /** 在默认模型页选择主对话模型时，供应商与模型一起切换，避免跨供应商只换模型名。 */
    fun selectProviderAndModel(id: String, model: String) {
        val selectedModel = model.trim()
        if (selectedModel.isBlank()) return
        launchGuarded {
            providerConfigMutex.withLock {
                val current = store.settings.first()
                if (isPluginProviderId(id) && current.providerConfigs.firstOrNull { it.providerId == id }?.pluginAvailable != true) {
                    return@withLock
                }
                val configs = current.providerConfigs.toMutableList()
                saveCurrentInto(configs, current)
                val slot = resolveProviderSlot(configs, id).copy(model = selectedModel)
                val index = configs.indexOfFirst { it.providerId == id }
                if (index >= 0) {
                    configs[index] = configs[index].copy(model = selectedModel)
                } else {
                    configs.add(
                        ProviderConfig(
                            providerId = id,
                            apiKey = slot.apiKey,
                            baseUrl = slot.baseUrl,
                            model = selectedModel,
                            apiPath = slot.apiPath,
                            extraHeaders = slot.extraHeaders
                        )
                    )
                }
                // 先持久化目标供应商的 model，再原子切换活动槽位并同步运行时 Key 池；重启后切回也保留所选模型。
                store.setProviderConfigs(configs)
                store.switchProviderSlot(slot)
                reloadProviderPoolIntoRuntime(id)
                resetProviderTransientJobs()
            }
        }
    }

    /** 用模板新建一个自建供应商，并切换为当前使用；成功/失败通过 [onComplete] 回给界面。 */
    fun createProvider(
        templateId: String,
        name: String,
        apiKey: String,
        baseUrl: String,
        apiPath: String,
        onComplete: (Result<Unit>) -> Unit = {}
    ) {
        scope.launch {
            // 协程内读最新快照：等待期间用户可能又改了别的供应商，不能拿调用瞬间的旧快照整表写回。
            val result = try {
                providerConfigMutex.withLock {
                    val current = store.settings.first()
                    val template = ProviderPreset.byId(templateId)
                    val configs = current.providerConfigs.toMutableList()
                    saveCurrentInto(configs, current)
                    val id = ProviderPreset.CUSTOM_PREFIX + System.currentTimeMillis()
                    configs.add(
                        ProviderConfig(
                            providerId = id,
                            apiKey = sanitizeApiKeyField(apiKey),
                            baseUrl = stripLineBreaks(baseUrl).trim().ifBlank { template.baseUrl },
                            model = template.defaultModel,
                            displayName = stripLineBreaks(name).trim(),
                            enabled = true,
                            apiPath = stripLineBreaks(apiPath).trim(),
                            videoResultPath = template.videoResultPath
                        )
                    )
                    store.setProviderConfigs(configs)
                    // switchToProvider 内部会把新供应商的池注册进运行时，否则首条请求走 fallback 拿错 key。
                    switchToProvider(configs, id)
                }
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.error("SettingsViewModel", "新建供应商失败（template=$templateId）", error)
                Result.failure(error)
            }
            if (result.isSuccess) {
                _fetchedModels.value = emptyList()
                _fetchError.value = null
            }
            onComplete(result)
        }
    }

    /** 删除自建供应商；删的是当前则切回 OpenAI。 */
    fun deleteProvider(id: String) {
        launchGuarded {
            providerConfigMutex.withLock {
                val current = store.settings.first()
                val remaining = current.providerConfigs.filterNot { it.providerId == id }
                if (current.providerId == id) {
                    store.setProviderConfigs(remaining)
                    switchToProvider(remaining, "openai")
                } else {
                    val configs = remaining.toMutableList()
                    saveCurrentInto(configs, current)
                    store.setProviderConfigs(configs)
                }
                store.removeProviderKeyPool(id)
                locator.apiKeyPoolManager.replacePool(ProviderKeyPool(id))
            }
            refreshApiKeyPools()
        }
    }

    /** 把当前供应商的工作副本写回配置列表。 */
    private fun saveCurrentInto(configs: MutableList<ProviderConfig>, current: AppSettings) {
        val merged = saveCurrentProviderInto(configs, current)
        configs.clear()
        configs.addAll(merged)
    }

    /** 切到某个供应商：把它的配置整份镜像为全局值；无历史配置时用预设默认值。 */
    private suspend fun switchToProvider(configs: List<ProviderConfig>, id: String) {
        // 整份原子写入：逐键写会让界面读到「providerId 已换、baseUrl 还是上一个供应商」的中间态
        store.switchProviderSlot(resolveProviderSlot(configs, id))
        // 切换供应商后同步运行时池，保证新供应商的 key 从第一条请求起就可用。
        reloadProviderPoolIntoRuntime(id)
        // 测试结果、模型拉取与向量探测结果属于上一个供应商，换页必须取消在途任务并递增代次
        resetProviderTransientJobs()
    }

    private fun resetProviderTransientJobs() {
        testConnectionJob?.cancel()
        testConnectionJob = null
        testConnectionSeq++
        _testState.value = null
        fetchModelsJob?.cancel()
        fetchModelsJob = null
        fetchModelsSeq++
        _fetchingModels.value = false
        _fetchedModels.value = emptyList()
        _fetchError.value = null
        embeddingProbeJob?.cancel()
        embeddingProbeJob = null
        embeddingProbeSeq++
        embeddingProbeProviderId = null
        _embeddingProbe.value = EmbeddingProbeState()
    }

    /**
     * 模型连通性测试（1.20.0）：发一条 max_tokens=1 的最小对话请求，
     * 验证 Base URL + API Key + API 路径 + 模型名全链路（拉取模型只验得到 /models）。
     * 参数取编辑页的草稿值而非已保存状态：测的就是用户刚填还没保存的内容。
     */
    fun testConnection(apiKey: String, baseUrl: String, apiPath: String, model: String) =
        testConnection(currentSettings().providerId, apiKey, baseUrl, apiPath, model)

    /**
     * 同 [testConnection]，但显式指定目标供应商 [providerId]。
     * 详情页可能正在看非当前供应商，插件分支不能按全局槽位的 providerId 判定。
     */
    private var testConnectionJob: kotlinx.coroutines.Job? = null
    private var testConnectionSeq = 0L

    fun testConnection(providerId: String, apiKey: String, baseUrl: String, apiPath: String, model: String) {
        testConnectionJob?.cancel()
        val seq = ++testConnectionSeq
        if (isPluginProviderId(providerId)) {
            if (model.isBlank()) {
                _testState.value = ModelTestResult.Failed(str(R.string.msg_test_need_config))
                return
            }
            _testState.value = ModelTestResult.Testing
            testConnectionJob = scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    com.mobileagent.util.runCatchingCancellable {
                        locator.pluginProviderRegistry.clientFor(providerId)?.chat(
                            ChatRequest(
                                model = model,
                                messages = listOf(WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive("Reply ok.")), WireMessage(role = ROLE_USER, content = JsonPrimitive("ping"))),
                                temperature = 0.0,
                                maxTokens = 1
                            )
                        ) ?: throw java.io.IOException("插件供应商不可用")
                    }.fold(
                        onSuccess = { ModelTestResult.Ok(android.os.SystemClock.elapsedRealtime() - startedAt) },
                        onFailure = {
                            val e = it as? Exception ?: RuntimeException(it)
                            ModelTestResult.Failed(e.message ?: e::class.simpleName ?: "unknown")
                        }
                    )
                }
                if (seq == testConnectionSeq) _testState.value = outcome
            }
            return
        }
        if (baseUrl.isBlank() || model.isBlank()) {
            _testState.value = ModelTestResult.Failed(str(R.string.msg_test_need_config))
            return
        }
        _testState.value = ModelTestResult.Testing
        testConnectionJob = scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                // elapsedRealtime 而非墙钟：NTP 跳变不会把延迟算错
                val startedAt = android.os.SystemClock.elapsedRealtime()
                com.mobileagent.util.runCatchingCancellable {
                    val cleanKey = sanitizeApiKeyField(apiKey)
                    val cleanBaseUrl = stripLineBreaks(baseUrl).trim()
                    val cleanApiPath = stripLineBreaks(apiPath).trim()
                    val settings = currentSettings()
                    val extraHeaders = settings.providerConfigs
                        .firstOrNull { it.providerId == providerId }
                        ?.extraHeaders?.takeIf { it.isNotBlank() }
                        ?: settings.extraHeaders.takeIf { settings.providerId == providerId }.orEmpty()
                    val headers = parseHeaders(extraHeaders)
                    // 草稿里有明确输入的 API Key 时直接用它测，不走运行时 Key 池（避免被恢复残留的空池或旧池劫持）。
                    val client = if (cleanKey.isNotBlank()) {
                        createProviderClient(cleanBaseUrl, cleanKey, cleanApiPath, headers)
                    } else {
                        locator.createPooledProviderClient(cleanBaseUrl, cleanKey, cleanApiPath, headers)
                    }
                    client.chat(
                        ChatRequest(
                            model = model,
                            messages = listOf(WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive("Reply ok.")), WireMessage(role = ROLE_USER, content = JsonPrimitive("ping"))),
                            temperature = 0.0,
                            maxTokens = 1
                        )
                    )
                }.fold(
                    onSuccess = { ModelTestResult.Ok(android.os.SystemClock.elapsedRealtime() - startedAt) },
                    onFailure = {
                        val e = it as? Exception ?: RuntimeException(it)
                        ModelTestResult.Failed(humanizeError(e))
                    }
                )
            }
            if (seq == testConnectionSeq) _testState.value = outcome
        }
    }

    fun fetchModels() = fetchModels(currentSettings().providerId)

    /**
     * 按指定 [providerId] 拉模型目录：取该供应商自己的地址与 Key（当前供应商则取全局槽位），
     * 不把别的供应商的 baseUrl/apiKey 当成目标。
     */
    private var fetchModelsJob: kotlinx.coroutines.Job? = null
    private var fetchModelsSeq = 0L

    fun fetchModels(providerId: String) {
        fetchModelsJob?.cancel()
        val settings = currentSettings()
        if (isPluginProviderId(providerId)) {
            fetchPluginModels(providerId)
            return
        }
        val seq = ++fetchModelsSeq
        val isCurrent = providerId == settings.providerId
        val slot = resolveProviderSlot(settings.providerConfigs, providerId)
        val baseUrl = if (isCurrent) settings.baseUrl else slot.baseUrl
        val apiKey = if (isCurrent) settings.apiKey else slot.apiKey
        val apiPath = if (isCurrent) settings.apiPath else slot.apiPath
        val extraHeaders = if (isCurrent) settings.extraHeaders else slot.extraHeaders
        if (baseUrl.isBlank()) {
            _fetchingModels.value = false
            _fetchError.value = str(R.string.msg_fetch_no_base_url)
            return
        }

        fetchModelsJob = scope.launch {
            _fetchingModels.value = true
            _fetchError.value = null
            try {
                com.mobileagent.util.runCatchingCancellable {
                    withContext(Dispatchers.IO) {
                        val client = locator.createPooledProviderClient(baseUrl, apiKey, apiPath, parseHeaders(extraHeaders))
                        val info = client.listModelInfo()
                        com.mobileagent.net.ModelCapabilitiesCache.put(
                            baseUrl, info,
                            scope = com.mobileagent.net.ModelCapabilitiesCache.scope(
                                apiPath, apiKey, extraHeaders, providerId
                            )
                        )
                        info.mapNotNull { it.id }.filter { it.isNotBlank() }.distinct().sorted()
                    }
                }.onSuccess { models ->
                    if (seq == fetchModelsSeq) {
                        _fetchedModels.value = models
                        if (models.isEmpty()) _fetchError.value = str(R.string.msg_fetch_empty)
                    }
                }.onFailure { error ->
                    if (seq == fetchModelsSeq) {
                        _fetchedModels.value = emptyList()
                        _fetchError.value = str(R.string.msg_fetch_failed, error.message ?: error::class.simpleName)
                    }
                }
            } finally {
                if (seq == fetchModelsSeq) _fetchingModels.value = false
            }
        }
    }

    private fun fetchPluginModels(providerId: String) {
        val seq = ++fetchModelsSeq
        fetchModelsJob = scope.launch {
            _fetchingModels.value = true
            _fetchError.value = null
            try {
                com.mobileagent.util.runCatchingCancellable {
                    withContext(Dispatchers.IO) {
                        locator.pluginProviderRegistry.listModels(providerId)
                    }
                }.onSuccess { models ->
                    if (seq == fetchModelsSeq) {
                        _fetchedModels.value = models
                        if (models.isEmpty()) _fetchError.value = str(R.string.msg_fetch_empty)
                    }
                }.onFailure { error ->
                    if (seq == fetchModelsSeq) {
                        _fetchedModels.value = emptyList()
                        _fetchError.value = str(R.string.msg_fetch_failed, error.message ?: error::class.simpleName)
                    }
                }
            } finally {
                if (seq == fetchModelsSeq) _fetchingModels.value = false
            }
        }
    }

    /** 插件供应商出现/消失时，同步 provider_configs：不挤掉用户其它配置。 */
    suspend fun syncPluginProviderConfigs(plugins: List<InstalledPlugin>) {
        val usable = plugins.filter { it.isUsableProvider() && it.manifest.provider != null }
        val usableIds = usable.map { pluginProviderId(it.manifest.id) }.toSet()
        var syncError: Exception? = null
        try {
            // 直接在 DataStore edit 事务内合并落库记录，不把 UI 解密后的快照整表写回。
            // 这可同时避开冷启动时序、并发编辑，以及 Keystore 临时不可用造成的密文丢失。
            store.updateStoredProviderConfigs { previous ->
                val configs = previous.toMutableList()
                usable.forEach { plugin ->
                    val pid = pluginProviderId(plugin.manifest.id)
                    val spec = plugin.manifest.provider ?: return@forEach
                    val displayName = spec.displayName.ifBlank { plugin.manifest.name }
                    val invalidModels = spec.invalidModelIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                    val index = configs.indexOfFirst { it.providerId == pid }
                    if (index < 0) {
                        configs.add(
                            StoredProviderConfig(
                                providerId = pid,
                                displayName = displayName,
                                model = spec.defaultModel,
                                enabled = true,
                                pluginAvailable = true
                            )
                        )
                    } else {
                        val existing = configs[index]
                        configs[index] = existing.copy(
                            // 插件供应商名以插件上报为准：旧版本离页草稿串写曾把上一家的
                            // displayName 写进插件条目，若沿用「非空就保留」会让污染值无法自愈。
                            // 通用逻辑，不硬编码任何具体插件名。
                            displayName = resolveSyncedPluginDisplayName(existing.displayName, displayName),
                            model = existing.model.takeUnless { it in invalidModels }
                                .orEmpty().ifBlank { spec.defaultModel },
                            models = existing.models.filterNot { it in invalidModels },
                            pluginAvailable = true
                        )
                    }
                }
                // 暂停/取消信任/卸载只改变运行可用标记；密文、模型清单和用户偏好原样保留。
                configs.indices.forEach { index ->
                    val config = configs[index]
                    if (isPluginProviderId(config.providerId)) {
                        configs[index] = config.copy(pluginAvailable = config.providerId in usableIds)
                    }
                }
                configs
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // 记录错误后仍继续检查当前活动供应商；损坏 JSON 不能阻止把不可用插件切离。
            syncError = error
        }

        val current = store.settings.first()
        // 插件可在升级 manifest 时声明历史错误/占位模型；当前会话模型也一起清理。
        val currentPluginSpec = usable.firstOrNull { pluginProviderId(it.manifest.id) == current.providerId }
            ?.manifest?.provider
        val normalizedInvalidIds = currentPluginSpec?.invalidModelIds
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        if (currentPluginSpec != null && current.model.trim() in normalizedInvalidIds) {
            store.setModel(currentPluginSpec.defaultModel)
        }
        if (isPluginProviderId(current.providerId) && current.providerId !in usableIds) {
            store.switchProviderSlot(
                slot = resolveProviderSlot(current.providerConfigs, "openai"),
                expectedCurrentProviderId = current.providerId
            )
        }
        syncError?.let { throw it }
    }

}

/**
 * Embedding 探测最多实测几个候选（1.23.108）。
 *
 * 候选来自供应商自己的 `/models`，多数供应商命中词族的只有 1~3 个；
 * 设上限是为了避免某个把全站模型都塞进 `/models` 的网关被逐个打请求。
 */
private const val EMBEDDING_PROBE_MAX_TRIES = 5

internal fun stripLineBreaks(value: String): String =
    value.replace("\r", "")
        .replace("\n", "")
        .replace("\t", "")
        .replace("\u200B", "")
        .replace("\u200C", "")
        .replace("\u200D", "")
        .replace("\uFEFF", "")
