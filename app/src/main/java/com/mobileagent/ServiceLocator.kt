@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package com.mobileagent

import android.content.Context
import com.mobileagent.agent.WebToolMigrationPolicy
import com.mobileagent.data.backup.BackupManager
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.linux.ExecBackend
import com.mobileagent.data.linux.ManageableBackend
import com.mobileagent.data.linux.TerminalSessions
import com.mobileagent.data.prefs.ExtensionStore
import com.mobileagent.data.prefs.SettingsStore
import com.mobileagent.data.prefs.*
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.data.repo.FavoriteRepository
import com.mobileagent.data.repo.MemoryRepository
import com.mobileagent.data.repo.PersonaRepository
import com.mobileagent.data.repo.ScheduledTaskRepository
import com.mobileagent.data.task.TaskSnapshot
import com.mobileagent.data.workspace.SnapshotRecorder
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.data.workspace.WorkspaceSnapshots
import com.mobileagent.data.workspace.directoryOr
import com.mobileagent.device.DeviceControllerProvider
import com.mobileagent.device.DeviceRecorder
import com.mobileagent.model.AppSettings
import com.mobileagent.model.DEFAULT_PERSONA_ID
import com.mobileagent.net.ApiKeyPoolManager
import com.mobileagent.net.OpenAiClient
import com.mobileagent.util.AppLog
import com.mobileagent.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.io.File

/**
 * 组合根门面（第 4 阶段：装配按职责拆入 [NetworkModule] / [DatabaseModule] /
 * [AgentModule] / [DeviceModule]，本类保留全部公共方法/属性签名与装配顺序）。
 *
 * 声明顺序即依赖顺序：各模块内部以 lambda 取依赖，保持原 `by lazy` 的按需初始化语义；
 * 对调用方而言，属性与方法的类型、签名、惰性行为均未改变。
 */
class ServiceLocator(private val context: Context) {
    // ========================================================================
    // 装配分区（1.23.45 加导航，声明顺序即依赖顺序，不要随意重排）
    // ========================================================================
    // ---- 基础设施：设置、工作区 ----

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val settingsStore by lazy { SettingsStore(context) }

    /** 应用自动更新管理器（GitHub Releases + 可选 HTTPS 镜像加速）。 */
    val updateManager by lazy {
        com.mobileagent.data.update.UpdateManager(
            context = context,
            githubTokenProvider = { githubToken() }
        )
    }

    /** 最近一次读到的设置。工具 provider 无法挂起，需要同步读到「优先 Root」这类开关。 */
    @Volatile
    private var cachedSettings: AppSettings = AppSettings()

    /** 已登录的 GitHub token（http_fetch 的 auth=github 与插件桥 host.github 共用）；空串表示未登录。 */
    fun githubToken(): String = cachedSettings.githubToken.trim()

    /** 内置工作区目录，同时作为终端与 run_shell 的固定工作目录。 */
    val workspaceRoot: File by lazy {
        File(context.filesDir, "workspace").apply { mkdirs() }
    }

    val workspaceProvider by lazy {
        WorkspaceProvider(context, settingsStore, workspaceRoot)
    }

    /**
     * 终端 / proot 的 `/workspace` 该挂哪个目录。
     *
     * 跟随当前工作区：内置与本地工作区用各自根目录，SAF 外部目录用反解出的真实路径。
     * 反解不出（云盘 / 第三方选择器）时退回内置目录——此时终端仍可用，
     * 只是 `/workspace` 不等于用户在应用里看到的那个外部目录。
     *
     * 必须走 `current()` 而不是固定的 [workspaceRoot]：`run_shell` 用的是当前工作区，
     * 两处若不一致，同一个 `/workspace` 在终端和工具里指向不同目录。
     */
    fun workspaceDirectoryForTerminal(): File =
        workspaceProvider.current().directoryOr(workspaceRoot)

    /** 工作区写盘快照（1.19.3）：写工具落盘前后各读一次，供「回滚这一步」用。 */
    val workspaceSnapshots: WorkspaceSnapshots by lazy {
        WorkspaceSnapshots(SnapshotRecorder.dirOf(context.filesDir))
    }

    /** 把快照接到写工具上；回滚入口也从这里拿。 */
    val snapshotRecorder: SnapshotRecorder by lazy { SnapshotRecorder(workspaceSnapshots) }

    // ---- 职责模块：依赖均以 lambda 注入，保持惰性初始化与实时快照语义 ----

    private val networkModule: NetworkModule = NetworkModule(
        settings = { cachedSettings },
        pluginRegistry = { agentModule.pluginProviderRegistry }
    )

    private val databaseModule: DatabaseModule = DatabaseModule(
        context = context,
        settingsStore = { settingsStore },
        cachedSettings = { cachedSettings },
        createPooledProviderClient = { baseUrl, apiKey, apiPath, headers ->
            networkModule.createPooledProviderClient(baseUrl, apiKey, apiPath, headers)
        },
        extensionStore = { agentModule.extensionStore },
        startExtensions = { agentModule.extensionRepository.start() },
        reloadKeyPools = {
            apiKeyPoolManager.replaceAllPools(settingsStore.providerKeyPools())
        }
    )

    private val deviceModule: DeviceModule = DeviceModule(
        context = context,
        appScope = appScope,
        cachedSettings = { cachedSettings },
        githubToken = { githubToken() },
        workspaceRoot = { workspaceRoot },
        workspaceDirectoryForTerminal = { workspaceDirectoryForTerminal() }
    )

    private val agentModule: AgentModule = AgentModule(
        context = context,
        database = { databaseModule.database },
        workspaceProvider = { workspaceProvider },
        snapshotRecorder = { snapshotRecorder },
        workspaceSnapshots = { workspaceSnapshots },
        settingsStore = { settingsStore },
        cachedSettings = { cachedSettings },
        githubToken = { githubToken() },
        execBackend = { deviceModule.execBackend },
        deviceRecorder = { deviceModule.deviceRecorder },
        deviceControllerProvider = { deviceModule.deviceControllerProvider },
        memoryRepository = { databaseModule.memoryRepository },
        personaRepository = { databaseModule.personaRepository },
        scheduledTaskRepository = { databaseModule.scheduledTaskRepository },
        chatRepository = { databaseModule.chatRepository },
        createPooledProviderClient = { baseUrl, apiKey, apiPath, headers ->
            networkModule.createPooledProviderClient(baseUrl, apiKey, apiPath, headers)
        },
        createPooledProviderClientForSettings = { settings ->
            networkModule.createPooledProviderClientForSettings(settings)
        },
        runMemoriesOf = { sessionId -> runMemoriesOf(sessionId) }
    )

    // ---- 门面：对外属性/方法签名保持不变 ----

    /** 多 Key 池运行时调度器；由 AgentRunner/SubAgentRunner 的兼容客户端代理按 run 租用 Key。 */
    val apiKeyPoolManager: ApiKeyPoolManager get() = networkModule.apiKeyPoolManager

    /** 命令执行后端。 */
    val execBackend: ExecBackend get() = deviceModule.execBackend

    /** 设置页要管理的能力集（初始化/重置/兼容模式/体积）；当前唯一实现就是 proot。 */
    val manageableBackend: ManageableBackend get() = deviceModule.manageableBackend

    /** 终端会话（多标签常驻 shell，离开页面不销毁）。 */
    val terminalSessions: TerminalSessions get() = deviceModule.terminalSessions

    /** 设备操作录制器（内存态，供 device 工具录制/回放）。 */
    val deviceRecorder: DeviceRecorder get() = deviceModule.deviceRecorder

    /** 设备操作通道（Root/Shizuku/无障碍）。 */
    val deviceControllerProvider: DeviceControllerProvider get() = deviceModule.deviceControllerProvider

    /** 运行时扩展存储。 */
    val extensionStore: ExtensionStore get() = agentModule.extensionStore

    /** 扩展与插件仓库（MCP / Skill / 插件宿主）。 */
    val extensionRepository: com.mobileagent.agent.extension.ExtensionRepository
        get() = agentModule.extensionRepository

    /** 插件供应商运行时：宿主不认识具体产品，只认 provider 声明与 JS 契约。 */
    val pluginProviderRegistry: com.mobileagent.agent.plugin.PluginProviderRegistry
        get() = agentModule.pluginProviderRegistry

    /** 工具注册表。 */
    val toolRegistry: com.mobileagent.agent.ToolRegistry get() = agentModule.toolRegistry

    /**
     * 默认启用的工具：排除高危工具（run_shell / device），需用户显式开启。
     * 联网工具不在此列：它们由联网总开关在执行层门控，开启联网时再原子加入启用集合
     * （T07：旧版本迁移不得无条件把联网工具加入用户开启集合）。
     */
    val defaultEnabledTools: Set<String> get() = agentModule.defaultEnabledTools

    /**
     * 设置页的读取器选项：走 manifest 级枚举，**不加载插件代码**。
     * 插件安装/信任/卸载后下一次进入设置页即刷新。
     */
    fun availableReadUrlAdapters(): List<com.mobileagent.agent.web.WebAdapterOption> =
        agentModule.availableReadUrlAdapters()

    /*
     * 1.21.50（问题 2）：原先这里挂着三个进程级单槽
     * （activeRunSessionId / activeRunSummaryUpToId / activeRunRegoalUsed），
     * run 开始时由 AgentRunner 的 onRunSession 回调写入、由 task / recall_history 工具读取。
     * 单槽语义是「最近一次 run」，两个会话并行时后启动的会覆盖前一个——
     * 工具于是读到别人的会话 id、regoal 限额也串号。
     * 现改为每次 run 建一个 [com.mobileagent.agent.RunScope]，经协程上下文
     * （RunScopeElement）传给工具，ServiceLocator 不再持有任何 run 级可变状态。
     */

    /**
     * 各会话「本次 run 首轮注入的记忆行」（1.21.41，P2-8）。
     *
     * 原先是 `lastRunMemories` 一个进程级单槽：并发两个会话时后写覆盖前写，
     * 第 2 轮重召回的去重基线错位（该滤掉的没滤掉、该补的被误滤）。
     * 改按 sessionId 分槽，最近 [com.mobileagent.agent.RunMemorySlots.MAX_SESSIONS] 个会话。
     * ChatViewModel.runDispatch 写入；memoryRecallProvider 按 Runner 传入的 sessionId 读。
     */
    private val runMemorySlots = com.mobileagent.agent.RunMemorySlots()

    /** 写入某会话的首轮注入记忆行（供该会话第 2+ 轮重召回按会话去重）。 */
    fun rememberRunMemories(sessionId: Long, memories: List<String>) {
        runMemorySlots.put(sessionId, memories)
    }

    /** 读某会话的首轮注入记忆行；无记录返回空表。 */
    fun runMemoriesOf(sessionId: Long): List<String> = runMemorySlots.get(sessionId)

    /**
     * Key 池客户端工厂：按 Base URL 归属到供应商配置，由代理为对话与旁路 API 请求租用 Key。
     * 未配置 Key 池时完全沿用传入的原始单 Key；不修改 AgentRunner/SubAgentRunner 合约。
     */
    fun createPooledProviderClient(
        baseUrl: String,
        apiKey: String,
        apiPath: String,
        headers: Map<String, String>
    ): OpenAiClient = networkModule.createPooledProviderClient(baseUrl, apiKey, apiPath, headers)

    /** 显式使用设置快照中的 providerId；不能只靠 Base URL 推断（多个供应商可能共用网关）。 */
    fun createPooledProviderClientForSettings(settings: AppSettings): OpenAiClient =
        networkModule.createPooledProviderClientForSettings(settings)

    // ---- 数据仓库：DAO 之上的领域读写（实现在 DatabaseModule） ----

    private val database: AgentDatabase get() = databaseModule.database

    internal val transactionRunner: com.mobileagent.data.repo.TransactionRunner by lazy {
        com.mobileagent.data.repo.RoomTransactionRunner(database)
    }

    val personaRepository: PersonaRepository get() = databaseModule.personaRepository

    /** token 统计的记录访问（设置→Token 统计页用）。 */
    val tokenStatDao: com.mobileagent.data.db.TokenStatDao get() = databaseModule.tokenStatDao

    /** 已删除调用记录的历史累计存档（删除记录不清汇总）。 */
    val tokenStatArchiveDao: com.mobileagent.data.db.TokenStatArchiveDao
        get() = databaseModule.tokenStatArchiveDao

    /** 设备脚本（设置→设备自动化页用）。 */
    val deviceScriptDao: com.mobileagent.data.db.DeviceScriptDao get() = databaseModule.deviceScriptDao

    /** 备份与恢复。 */
    val backupManager: BackupManager get() = databaseModule.backupManager

    /** 收藏的消息（跨会话）。 */
    val favoriteRepository: FavoriteRepository get() = databaseModule.favoriteRepository

    /** 待网页视图渲染的消息内容（跨页面传递）。 */
    @Volatile
    var pendingMessageHtml: String? = null

    val memoryRepository: MemoryRepository get() = databaseModule.memoryRepository

    val scheduledTaskRepository: ScheduledTaskRepository get() = databaseModule.scheduledTaskRepository

    /** 子代理运行器；用 lambda 取注册表，避免与 toolRegistry 循环初始化。 */
    val subAgentRunner: com.mobileagent.agent.SubAgentRunner get() = agentModule.subAgentRunner

    /**
     * 当前应注入的「输出语言」指令（见 [com.mobileagent.agent.OutputLanguage]）。
     * 用函数而非缓存值：用户切语言后下一轮就该生效，不必重启。
     */
    fun outputLanguageInstruction(): String = agentModule.outputLanguageInstruction()

    // ---- 会话与仓库：UI 直接消费的读模型 ----

    val chatRepository: ChatRepository get() = databaseModule.chatRepository

    /**
     * 启动一次对话（1.23.45 从 ChatRepository 移出）。
     *
     * ChatRepository 是纯持久化仓库，原先持有一个 AgentRunner 只为转发这一行 `run()`，
     * 却让 data 层反向依赖 agent 层（构造参数类型 + 返回值 Flow<AgentEvent>）。
     * 装配层本来就是唯一同时认识两边的地方，转发放这里最自然。
     */
    fun runAgent(
        sessionId: Long,
        userText: String,
        settings: AppSettings,
        personaPrompt: String?,
        attachments: List<com.mobileagent.model.Attachment> = emptyList(),
        memories: List<String> = emptyList(),
        carryOver: com.mobileagent.data.task.TaskSnapshot? = null,
        outputLanguageInstruction: String? = null,
        storedText: String? = null,
        autoDenyConfirmation: Boolean = false,
        /** 本次 run 的助手 id（P1）：透传给 AgentRunner 进 RunScope，工具按启动时归属写入。 */
        personaId: Long? = null,
        /**
         * run 启动瞬间的全局设置原样（P2②）：透传给 AgentRunner 进
         * [com.mobileagent.agent.RunScope.globalSettingsAtStart]，作为角色工具的供应商槽基准。
         * 必须是调用方冻结的那一份，不得在此回读 `cachedSettings`（那是实时值）。
         */
        globalSettings: AppSettings? = null,
        /**
         * 本轮相关技能的注入文本（1.23.97）：由调用方用
         * [com.mobileagent.agent.SkillCatalog.renderRelevant] 渲染。
         * null/空白 = 不注入（未启用技能或无命中）。
         */
        skillRelevantText: String? = null,
        /**
         * 工具执行期心跳（1.23.115）：透传给 AgentRunner，供上层刷新「这条 run 还活着」
         * 的时间戳（长工具执行期间没有事件，看门狗会误杀）。
         * 默认空实现＝不启用（定时任务、插件桥等非会话入口）。
         */
        onToolHeartbeat: () -> Unit = {},
        /** 本次 run 启动时冻结的工作区快照，透传给 AgentRunner 进 RunScope。 */
        workspace: com.mobileagent.data.workspace.Workspace? = null
    ): kotlinx.coroutines.flow.Flow<com.mobileagent.agent.AgentEvent> =
        // 包一层 flow：pathRulesFromSkills() 要读库（挂起），而本方法本身不是 suspend。
        // 规则在**收集开始时**读一次，与 agentRunner.run 内部「启动时取快照」的口径一致
        // ——跑到一半改技能启用状态不会让本轮规则表中途变化。
        kotlinx.coroutines.flow.flow {
            val rules = pathRulesFromSkills()
            agentModule.agentRunner.run(
                sessionId,
                userText,
                settings,
                personaPrompt,
                attachments,
                memories,
                carryOver = carryOver,
                outputLanguageInstruction = outputLanguageInstruction,
                storedText = storedText ?: userText,
                autoDenyConfirmation = autoDenyConfirmation,
                personaId = personaId,
                globalSettings = globalSettings,
                skillRelevantText = skillRelevantText,
                // 路径触发规则（1.23.107）：把「已启用技能里声明了 paths 的」算成规则表。
                // 放在这里而不是 AgentRunner 内部，是因为 Runner 刻意不依赖技能仓库
                // （保持纯 JVM 可测），与 skillRelevantText 同一模式。
                pathRules = rules,
                onToolHeartbeat = onToolHeartbeat,
                workspace = workspace
            ).collect { emit(it) }
        }

    /**
     * 从已启用技能里收集路径触发规则（1.23.107）。
     *
     * 只取同时满足「已启用」与「声明了 paths」的技能——没声明 paths 的技能不该被
     * 文件触碰意外激活，那会让用户装了个技能却在自己没预期的时刻被注入正文。
     *
     * 技能的 `content` 就是规则正文：技能本身就是「告诉模型该怎么做」，路径触发只是
     * 换了个更确定的触发时机（文件碰了就一定注入，不依赖关键词命中）。
     *
     * 读库失败返回空列表：规则注入是增强能力，读不到技能不该让整轮对话起不来。
     */
    private suspend fun pathRulesFromSkills(): List<com.mobileagent.agent.PathRuleDecorator.PathRule> =
        com.mobileagent.util.runCatchingCancellable {
            agentModule.extensionRepository.enabledSkills()
                .filter { it.paths.isNotEmpty() }
                .map { skill ->
                    com.mobileagent.agent.PathRuleDecorator.PathRule(
                        // 用技能 id 而非名字做规则键：同名技能可能共存（导入不覆盖时），
                        // id 唯一，能保证「每会话只注入一次」的记账不互相顶掉。
                        id = skill.id,
                        title = skill.name,
                        patterns = skill.paths,
                        body = skill.content
                    )
                }
        }.getOrDefault(emptyList())

    /**
     * 启动任务。**必须放在类体最后**：`appScope.launch` 会在 IO 线程立即开跑，
     * 若它排在那些 `by lazy` 属性声明之前，协程可能在 lazy 委托字段初始化前访问而 NPE。
     */
    // ---- 启动：必须留在类体末尾（见注释） ----
    init {
        // 工具集版本升级时重置默认启用集（排除 run_shell），保证新增工具（如 edit_file）可用。
        appScope.launch {
            runCatchingCancellable {
                val installedToolsVersion = settingsStore.toolsVersion.first()
                // 既有版本用既定行为初始化/重置默认工具集；本轮只新增两个低风险只读工具，
                // 通过原子 add 合并，避免因小版本加工具而抹掉用户已有的工具开关偏好。
                if (installedToolsVersion < TOOLS_VERSION) {
                    val toAdd = linkedSetOf<String>()
                    if (installedToolsVersion < 9) {
                        toAdd += setOf("translate_text", "ocr_image")
                        // 1.23.35 整合修复 T07：不得无条件把联网工具加入启用集合。
                        // 只有用户本来就开着联网时才补授权；否则等用户开启联网时由
                        // SettingsStore.setSearchEnabled() 原子加入。
                        toAdd += WebToolMigrationPolicy.toolsToGrant(
                            settingsStore.settings.first().searchEnabled
                        )
                    }
                    if (installedToolsVersion < 10) toAdd += setOf("manage_skill", "plugin")
                    if (installedToolsVersion < 11) toAdd += "mcp_manage"
                    if (installedToolsVersion < 12) toAdd += "browser_sites"

                    if (installedToolsVersion < 7) {
                        settingsStore.setEnabledTools(defaultEnabledTools + toAdd)
                    } else if (toAdd.isNotEmpty()) {
                        settingsStore.addEnabledTools(toAdd)
                    }
                    settingsStore.setToolsVersion(TOOLS_VERSION)
                }
            }
        }
        // 清存量孤儿任务状态（1.23.13 之前删会话不会连带清它）；幂等，没有孤儿时 0 行
        appScope.launch {
            runCatchingCancellable {
                val purged = chatRepository.purgeOrphanTaskStates()
                if (purged > 0) AppLog.info("data", "已清理 $purged 条孤儿任务状态")
            }
            runCatchingCancellable {
                val purgedCalls = chatRepository.purgeOrphanToolCalls()
                if (purgedCalls > 0) AppLog.info("data", "已清理 $purgedCalls 条孤儿工具调用记录")
            }
        }
        // 先完成设置与加密 Key 池首帧加载，再启动依赖它们的定时任务与扩展加载，避免早期读到默认值。
        appScope.launch {
            runCatchingCancellable { cachedSettings = settingsStore.settings.first() }
                .onFailure { AppLog.error("settings", "初始化读取设置失败：${it.message}") }
            runCatchingCancellable { apiKeyPoolManager.replaceAllPools(settingsStore.providerKeyPools()) }
                .onFailure { AppLog.error("api-key-pool", "初始化加载 Key 池失败：${it.message}") }
            appScope.launch { runCatchingCancellable { scheduledTaskRepository.rescheduleAll() } }
            appScope.launch {
                runCatchingCancellable { extensionRepository.start() }
                runCatchingCancellable {
                    extensionRepository.pluginList.collect { plugins ->
                        runCatchingCancellable { pluginProviderRegistry.sync(plugins) }
                    }
                }
            }
            // 把请求期间变化的健康状态合并回现有池 JSON；只保存计数/冷却元数据，不碰密钥密文。
            appScope.launch {
                runCatchingCancellable {
                    apiKeyPoolManager.healthVersion.debounce(350).collect {
                        runCatchingCancellable {
                            settingsStore.persistApiKeyPoolHealth(apiKeyPoolManager.healthSnapshot())
                        }.onFailure { error ->
                            AppLog.error("api-key-pool", "保存 Key 健康状态失败：${error.message}")
                        }
                    }
                }.onFailure { error ->
                    AppLog.error("api-key-pool", "Key 健康状态订阅异常终止：${error.message}")
                }
            }
            runCatchingCancellable {
                settingsStore.settings.collect { cachedSettings = it }
            }.onFailure { error ->
                AppLog.error("settings", "设置缓存订阅异常终止：${error.message}")
            }
        }
        // 20→21 一次性回填：把升级前的存量会话（personaId=-1）归到当时的活跃助手。
        appScope.launch { runCatchingCancellable { backfillSessionPersona() } }
        // 工作区切换后重建常驻 shell：proot 的 -b 绑定只在进程启动时生效，
        // 不重建的话终端 /workspace 会一直指向切换前的目录。
        // drop(1) 跳过 StateFlow 的初始值——启动时没有会话可重建，也不需要提示。
        appScope.launch {
            workspaceProvider.current.drop(1).collect { runCatchingCancellable { terminalSessions.restartAll() } }
        }
    }

    /**
     * 会话绑定助手（1.21.2 / Room 21）的一次性回填。
     *
     * 迁移只加列不填值，升级后既有会话全在 -1（默认助手）桶里。但如果用户升级前正处于
     * 某个助手，他的历史会话显然应该跟着那个助手走，否则一切助手就「会话凭空消失」。
     *
     * 幂等靠 DataStore 标记 [SettingsStore.Keys.PERSONA_BACKFILL_V21]，而不是靠「-1 桶是否为空」：
     * 后者会把用户以后故意建的无助手会话再次吞进活跃助手。
     *
     * 活跃助手为 -1 时也要落标记：无助手状态没有可回填的目标，这次就算做完了，
     * 免得用户以后首次切助手时触发一次「历史会话集体搬家」。
     */
    private suspend fun backfillSessionPersona() {
        if (settingsStore.personaBackfillDone()) return
        runCatchingCancellable {
            val active = settingsStore.settings.first().activePersonaId
            if (active >= 0) {
                val moved = database.sessionDao()
                    .assignPersonaToSessions(DEFAULT_PERSONA_ID, active)
                if (moved > 0) AppLog.info("persona", "回填 $moved 个会话到助手 $active")
            }
            settingsStore.markPersonaBackfillDone()
        }
    }

    companion object {
        /** 工具集版本：升级它可让老用户重置为默认启用集。 */
        private const val TOOLS_VERSION = 12

        @Volatile
        private var instance: ServiceLocator? = null

        fun from(context: Context): ServiceLocator =
            instance ?: synchronized(this) {
                instance ?: ServiceLocator(context.applicationContext).also { instance = it }
            }
    }
}

/**
 * 由请求携带的 baseUrl/apiKey 推断应归属的供应商 id（纯函数，便于单测）。
 * 优先精确命中当前活动槽位；其次在配置里按 URL+Key 精确匹配；再退到单配置/活动槽位。
 * 关键：新增供应商的 key 未注册进池、cachedSettings 慢一拍时，仍尽量用活动槽位 id，
 * 避免把新供应商的请求误判给旧供应商、fallback 用错 key 而报 401/403。
 */
internal fun inferPoolProviderId(
    baseUrl: String, apiKey: String,
    activeProviderId: String, activeBaseUrl: String, activeApiKey: String,
    configs: List<com.mobileagent.model.ProviderConfig>
): String {
    val normalized = baseUrl.trim().trimEnd('/')
    // 1) 当前槽位精确命中：url + key 完全一致时归属活动供应商，最可靠。
    if (normalized == activeBaseUrl.trim().trimEnd('/') && apiKey.isNotBlank() && apiKey == activeApiKey) {
        return activeProviderId
    }
    // 2) 在配置里按 URL + Key 精确匹配，避免同 URL 多供应商误选。
    val sameHost = configs.filter { it.baseUrl.trim().trimEnd('/') == normalized }
    sameHost.firstOrNull { it.apiKey.isNotBlank() && it.apiKey == apiKey }?.let { return it.providerId }
    // 3) 该 URL 只有一个候选配置时用之（key 可能处于密文/草稿形态，无法逐字匹配）。
    sameHost.singleOrNull()?.let { return it.providerId }
    // 4) 兜底：保持活动槽位，不静默选错供应商。
    return activeProviderId
}
