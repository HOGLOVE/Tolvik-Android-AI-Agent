package com.mobileagent

import com.mobileagent.agent.currentForRunSync

import android.content.Context
import com.mobileagent.agent.AgentRunner
import com.mobileagent.agent.AgentTexts
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.BuiltinToolSource
import com.mobileagent.agent.DistributedRoles
import com.mobileagent.agent.OutputLanguage
import com.mobileagent.agent.PersistentChatStore
import com.mobileagent.agent.SubAgentRunner
import com.mobileagent.agent.SubAgentSessionPruner
import com.mobileagent.agent.ToolRegistry
import com.mobileagent.agent.ToolSource
import com.mobileagent.agent.WebToolSource
import com.mobileagent.agent.currentRunGlobalSettings
import com.mobileagent.agent.currentRunPersonaIdOr
import com.mobileagent.agent.currentRunRecallConfigOr
import com.mobileagent.agent.currentRunScope
import com.mobileagent.agent.currentRunSessionId
import com.mobileagent.agent.currentRunSettingsOr
import com.mobileagent.agent.decodeSubAgentRoles
import com.mobileagent.agent.extension.ExtensionRepository
import com.mobileagent.agent.plugin.PluginProviderRegistry
import com.mobileagent.agent.renderAvailableRoles
import com.mobileagent.agent.tools.AndroidPreviewStrings
import com.mobileagent.agent.tools.AssistantTool
import com.mobileagent.agent.tools.BrowserToolAct
import com.mobileagent.agent.tools.BrowserToolRead
import com.mobileagent.agent.tools.CalendarEventsTool
import com.mobileagent.agent.tools.ContactsSearchTool
import com.mobileagent.agent.tools.DeviceLocationTool
import com.mobileagent.agent.tools.DeviceTool
import com.mobileagent.agent.tools.ExtensionFilesTool
import com.mobileagent.agent.tools.GitHubAuthHttpFetchTool
import com.mobileagent.agent.tools.ImageTool
import com.mobileagent.agent.tools.InstallPluginTool
import com.mobileagent.agent.tools.InstallSkillTool
import com.mobileagent.agent.tools.MemoryTool
import com.mobileagent.agent.tools.NotificationsRecentTool
import com.mobileagent.agent.tools.OcrImageTool
import com.mobileagent.agent.tools.ReadAppLogTool
import com.mobileagent.agent.tools.RecallHistoryTool
import com.mobileagent.agent.tools.RecallTaskTool
import com.mobileagent.agent.tools.RunTeamTool
import com.mobileagent.agent.tools.ScheduleTool
import com.mobileagent.agent.tools.SettingsTool
import com.mobileagent.agent.tools.ShellTool
import com.mobileagent.agent.tools.SpawnAgentTool
import com.mobileagent.agent.tools.TaskTool
import com.mobileagent.agent.tools.TranslateTextTool
import com.mobileagent.agent.tools.WorkspaceTool
import com.mobileagent.agent.tools.ZipDirTool
import com.mobileagent.agent.tools.defaultUtilityTools
import com.mobileagent.agent.tools.defaultWorkspaceTools
import com.mobileagent.agent.web.BuiltinReadUrlAdapter
import com.mobileagent.agent.web.DuckDuckGoWebAdapter
import com.mobileagent.agent.web.WebAccessAdapter
import com.mobileagent.agent.web.WebAccessAdapterSource
import com.mobileagent.agent.web.WebAdapterOption
import com.mobileagent.agent.web.readUrlAdapterOptions
import com.mobileagent.agent.web.sortWebAdapterOptions
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.linux.ExecBackend
import com.mobileagent.data.prefs.ExtensionStore
import com.mobileagent.data.prefs.LanguageStore
import com.mobileagent.data.prefs.SettingsStore
import com.mobileagent.data.prefs.memoryRecallConfig
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.data.repo.MemoryRepository
import com.mobileagent.data.repo.PersonaRepository
import com.mobileagent.data.repo.ScheduledTaskRepository
import com.mobileagent.data.workspace.SnapshotRecorder
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.data.workspace.WorkspaceSnapshots
import com.mobileagent.device.DeviceControllerProvider
import com.mobileagent.device.DeviceRecorder
import com.mobileagent.model.AppSettings
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.PERSONA_MEMORY_ALL
import com.mobileagent.model.effectiveSettings
import com.mobileagent.net.ModelCapabilitiesAutoRefresh
import com.mobileagent.net.OpenAiClient
import kotlinx.coroutines.flow.first
import java.util.Locale

/**
 * 代理运行时与扩展/工具装配（第 4 阶段从 [ServiceLocator] 拆出）。
 *
 * 职责边界：内置工具清单、Web 适配器、ToolRegistry、扩展仓库、插件供应商注册表、
 * 主代理 [AgentRunner] 与子代理 [SubAgentRunner]。所有外部依赖都以 lambda 注入，
 * 保留原 `by lazy` 惰性初始化与 `cachedSettings` 实时读取语义。
 */
internal class AgentModule(
    private val context: Context,
    private val database: () -> AgentDatabase,
    private val workspaceProvider: () -> WorkspaceProvider,
    private val snapshotRecorder: () -> SnapshotRecorder,
    private val workspaceSnapshots: (() -> WorkspaceSnapshots)? = null,
    private val settingsStore: () -> SettingsStore,
    /** 最近一次读到的设置（工具 provider 无法挂起，需要同步读到开关）。 */
    private val cachedSettings: () -> AppSettings,
    /** 已登录的 GitHub token；空串表示未登录。 */
    private val githubToken: () -> String,
    private val execBackend: () -> ExecBackend,
    private val deviceRecorder: () -> DeviceRecorder,
    private val deviceControllerProvider: () -> DeviceControllerProvider,
    private val memoryRepository: () -> MemoryRepository,
    private val personaRepository: () -> PersonaRepository,
    private val scheduledTaskRepository: () -> ScheduledTaskRepository,
    private val chatRepository: () -> ChatRepository,
    private val createPooledProviderClient: (String, String, String, Map<String, String>) -> OpenAiClient,
    private val createPooledProviderClientForSettings: (AppSettings) -> OpenAiClient,
    /** 读某会话的首轮注入记忆行；无记录返回空表（供每轮重召回去重）。 */
    private val runMemoriesOf: (Long) -> List<String>
) {
    // ---- 扩展与插件：MCP / Skill / 插件宿主 ----

    val extensionStore by lazy { ExtensionStore(context) }

    /** 运行时扩展来源（MCP / Skill / 插件），由 ExtensionRepository 更新。 */
    @Volatile
    private var extensionSources: List<ToolSource> = emptyList()

    val extensionRepository by lazy {
        ExtensionRepository(
            context, extensionStore, settingsStore(), workspaceProvider(),
            onSourcesChanged = { sources -> extensionSources = sources },
            // 插件 `host.github` 用的 token：与 http_fetch 的 auth=github 同一来源（WP-2.2 注入）。
            githubTokenProvider = { githubToken() }
        )
    }

    /** 插件供应商运行时：宿主不认识具体产品，只认 provider 声明与 JS 契约。 */
    val pluginProviderRegistry by lazy {
        PluginProviderRegistry(
            context = context,
            workspaceProvider = workspaceProvider(),
            pluginsProvider = { extensionRepository.installedPlugins() },
            githubTokenProvider = { githubToken() }
        )
    }

    /**
     * 内置联网适配器（1.23.35 整合修复）：
     * - 安全的 URL 阅读（无需 Key，始终可用，优先级 0 作为兜底）；
     * - DuckDuckGo HTML 搜索（无需 Key，只声明搜索）。
     * 插件/Provider 原生能力通过同一套 WebAccessAdapter 协议接入，宿主核心无专属分支。
     */
    private val builtinWebAdapters: List<WebAccessAdapter> by lazy {
        listOf(BuiltinReadUrlAdapter(), DuckDuckGoWebAdapter())
    }

    /** 当前可用的联网适配器：内置 + 插件声明（后者随扩展源刷新）。 */
    private fun webAdapters(): List<WebAccessAdapter> =
        builtinWebAdapters + extensionSources
            .filterIsInstance<WebAccessAdapterSource>()
            .flatMap { it.webAdapters() }

    /**
     * 设置页的读取器选项：走 manifest 级枚举，**不加载插件代码**。
     * 插件安装/信任/卸载后下一次进入设置页即刷新。
     */
    fun availableReadUrlAdapters(): List<WebAdapterOption> =
        sortWebAdapterOptions(
            readUrlAdapterOptions(builtinWebAdapters) +
                extensionSources
                    .filterIsInstance<WebAccessAdapterSource>()
                    .flatMap { it.webAdapterOptions() }
        )

    // ---- 工具装配：内置工具清单与注册表 ----

    private val builtinTools: List<AgentTool> by lazy {
        val workspace = workspaceProvider()
        val snapshot = snapshotRecorder()
        val db = database()
        val settings = settingsStore()
        // 确认卡预览文案：随系统语言切换（无 Context 的场景由工具自带的默认中文兜底）。
        val previewStrings = AndroidPreviewStrings(context)
        defaultWorkspaceTools(workspace, snapshot, previewStrings) +
            defaultUtilityTools(workspace, db.todoDao()).map { tool ->
                // http_fetch 包装：支持 auth=github（仅 GitHub 官方域名，注入已登录 token）
                if (tool.name == "http_fetch") GitHubAuthHttpFetchTool(tool) { githubToken() } else tool
            } +
            ShellTool(
                workspace,
                { execBackend() },
                { cachedSettings().shellAllowlist }
            ) +
            DeviceTool(
                { deviceControllerProvider().current() },
                deviceRecorder(),
                db.deviceScriptDao()
            ) +
            // 结构化系统工具（1.21.51）：只读，直接走系统 API，减少对无障碍点屏的依赖。
            // 权限一律在执行时现查（工具上下文没有 Activity，不能弹请求），未授予就返回错误文案。
            CalendarEventsTool(context) +
            ContactsSearchTool(context) +
            DeviceLocationTool(context) +
            NotificationsRecentTool(context) +
            com.mobileagent.agent.tools.CalendarCreateTool(context) +
            com.mobileagent.agent.tools.ClipboardTool(context) +
            com.mobileagent.agent.tools.OpenUriTool(context) +
            // 角色模型三工具用「双闭包」（P2②）：模型名取 run 生效设置，供应商槽取 run 启动
            // 时的全局快照。非 run 上下文（插件桥 / 单测直调）两条闭包都回退 cachedSettings，
            // 行为与改动前完全等价——这是本包最重要的一条不变式。
            ImageTool(
                { currentRunScope()?.settings ?: cachedSettings() },
                workspace,
                { appSettings -> createPooledProviderClientForSettings(appSettings) },
                globalSettingsProvider = { currentRunGlobalSettings(cachedSettings()) },
                attachmentsDir = java.io.File(context.filesDir, com.mobileagent.util.AttachmentCleaner.DIR_NAME)
            ) +
            com.mobileagent.agent.tools.VideoTool(
                { currentRunScope()?.settings ?: cachedSettings() },
                workspace,
                { appSettings -> createPooledProviderClientForSettings(appSettings) },
                globalSettingsProvider = { currentRunGlobalSettings(cachedSettings()) },
                attachmentsDir = java.io.File(context.filesDir, com.mobileagent.util.AttachmentCleaner.DIR_NAME)
            ) +
            TranslateTextTool(
                { currentRunScope()?.settings ?: cachedSettings() },
                { appSettings -> createPooledProviderClientForSettings(appSettings) },
                globalSettingsProvider = { currentRunGlobalSettings(cachedSettings()) }
            ) +
            OcrImageTool(
                { currentRunScope()?.settings ?: cachedSettings() },
                workspace,
                { appSettings -> createPooledProviderClientForSettings(appSettings) },
                globalSettingsProvider = { currentRunGlobalSettings(cachedSettings()) }
            ) +
            ZipDirTool(workspace) +
            com.mobileagent.agent.tools.UnzipTool(workspace) +
            com.mobileagent.agent.tools.AttachFileTool(
                workspace,
                attachmentsDir = java.io.File(context.filesDir, com.mobileagent.util.AttachmentCleaner.DIR_NAME)
            ) +
            com.mobileagent.agent.tools.ShareFileTool(workspace, context, previewStrings) +
            com.mobileagent.agent.tools.ReadDocumentTool(workspace) +
            com.mobileagent.agent.tools.AskUserTool() +
            BrowserToolRead(context) +
            BrowserToolAct(context, settingsStore) +
            InstallPluginTool(workspace, extensionRepository, context) +
            InstallSkillTool(workspace, extensionRepository, context) +
            com.mobileagent.agent.tools.ManageSkillTool(
                com.mobileagent.agent.tools.RepositorySkillManagementBackend(extensionRepository),
                previewStrings
            ) +
            com.mobileagent.agent.tools.PluginManageTool(
                com.mobileagent.agent.tools.RepositoryPluginManagementBackend(extensionRepository, pluginProviderRegistry),
                previewStrings
            ) +
            com.mobileagent.agent.tools.McpManageTool(
                com.mobileagent.agent.tools.RepositoryMcpManagementBackend(extensionRepository),
                previewStrings
            ) +
            com.mobileagent.agent.tools.BrowserSitesTool() +
            // 只读：列已安装插件/技能并读其私有目录文件（proot 看不到 filesDir，宿主此前无入口）
            ExtensionFilesTool(
                filesDir = context.filesDir,
                pluginsProvider = { extensionRepository.installedPlugins() },
                skillsProvider = { extensionRepository.allSkills() }
            ) +
            // 助手 id 兜底：run 内由 RunScope.personaId 优先（见 MemoryTool.persona），
            // 此闭包只在非 run 上下文（插件桥 / 单测直调）生效。
            MemoryTool(
                memoryRepository(),
                { cachedSettings().activePersonaId },
                { path, content -> workspace.currentForRunSync().write(path, content) },
                { pid -> pid?.takeIf { it >= 0 }?.let { personaRepository().get(it)?.normalizedMemoryMode() } ?: PERSONA_MEMORY_ALL }
            ) +
            SettingsTool(settings, previewStrings, com.mobileagent.agent.tools.AndroidLocalSettingsBridge(context)) { availableReadUrlAdapters().map { it.id } }
                .attachExtensionHealthProvider {
                    val plugins = extensionRepository.installedPlugins()
                    val untrusted = plugins
                        .filter { it.manifest.kind != com.mobileagent.model.PLUGIN_DECLARATIVE && !it.trusted }
                        .map { it.manifest.id }
                    val emptyMcp = extensionRepository.mcpServers.first()
                        .filter { it.enabled && it.tools.isEmpty() }
                        .map { it.name.ifBlank { it.id } }
                    com.mobileagent.agent.tools.ExtensionHealthSnapshot(
                        untrustedCodePlugins = untrusted,
                        emptyToolEnabledMcpServers = emptyMcp
                    )
                } +
            AssistantTool(personaRepository(), settings, previewStrings) +
            // 同上：run 内以 RunScope.personaId 为准，此处仅非 run 上下文兜底。
            ScheduleTool(scheduledTaskRepository(), { cachedSettings().activePersonaId }, previewStrings) +
            WorkspaceTool(workspace, settings, previewStrings, workspaceSnapshots?.invoke()) +
            RecallTaskTool(
                recent = { limit -> chatRepository().recentInterruptedSessions(limit) },
                tail = { sessionId -> chatRepository().taskTail(sessionId) }
            ) +
            ReadAppLogTool() +
            RecallHistoryTool(
                messageDao = db.messageDao(),
                // 会话 id / 摘要水位都来自当前 run 的作用域（协程上下文），并发会话互不干扰
                sessionIdProvider = { currentRunSessionId() ?: 0L },
                summaryUpToIdProvider = { currentRunScope()?.summaryUpToId }
            ) +
            TaskTool(
                dao = db.taskStateDao(),
                sessionIdProvider = { currentRunSessionId() ?: 0L },
                // regoal 限额挂在 run 作用域里，天然「每 run 一次」，不再需要手动清零
                regoalUsedProvider = { currentRunScope()?.regoalUsedNow ?: false },
                markRegoalUsed = { currentRunScope()?.markRegoalUsed() }
            ) +
            SpawnAgentTool(
                subAgentRunner,
                {
                    // run 内用本轮生效设置（含会话覆盖）；切助手不影响已启动的 run。
                    // 非 run 上下文（插件桥 / 单测直调）才回读实时全局 + 活动助手。
                    currentRunSettingsOr {
                        val base = settingsStore().settings.first()
                        val persona = base.activePersonaId.takeIf { it >= 0 }
                            ?.let { personaRepository().get(it) }
                        effectiveSettings(base, persona)
                    }
                },
                { taskText ->
                    // 子代理与主对话共用同一条检索路径（TopK + 每类配额），
                    // 避免子代理被整段记忆拖偏。成员只读，不写回。
                    // 检索词由 spawn_agent 显式传入本轮 task，不再猜「最近更新会话」。
                    // 人格随 run 走：A 跑到一半切到助手 B，召回仍读 A 的池
                    memoryRepository().select(
                        enabledMemoriesForActiveRun(),
                        taskText,
                        currentRunRecallConfigOr { settingsStore().memoryRecallConfig() }
                    ).map { it.content }
                },
                {
                    DistributedRoles.effective(
                        extensionRepository.enabledSkills(),
                        decodeSubAgentRoles(cachedSettings().subAgentRoles)
                    )
                },
                {
                    renderAvailableRoles(
                        DistributedRoles.effective(
                            extensionRepository.enabledSkills(),
                            decodeSubAgentRoles(cachedSettings().subAgentRoles)
                        )
                    )
                },
                { extensionRepository.enabledSkills().map { it.id } }
            ) +
            RunTeamTool(
                subAgentRunner,
                {
                    // run 内用本轮生效设置（含会话覆盖）；切助手不影响已启动的 run。
                    // 非 run 上下文（插件桥 / 单测直调）才回读实时全局 + 活动助手。
                    currentRunSettingsOr {
                        val base = settingsStore().settings.first()
                        val persona = base.activePersonaId.takeIf { it >= 0 }
                            ?.let { personaRepository().get(it) }
                        effectiveSettings(base, persona)
                    }
                },
                { recallQuery ->
                    // 检索词由 run_team 显式传入（title + shared_context + 各成员 task）。
                    // 人格随 run 走：A 跑到一半切到助手 B，召回仍读 A 的池
                    memoryRepository().select(
                        enabledMemoriesForActiveRun(),
                        recallQuery,
                        currentRunRecallConfigOr { settingsStore().memoryRecallConfig() }
                    ).map { it.content }
                },
                {
                    DistributedRoles.effective(
                        extensionRepository.enabledSkills(),
                        decodeSubAgentRoles(cachedSettings().subAgentRoles)
                    )
                },
                {
                    renderAvailableRoles(
                        DistributedRoles.effective(
                            extensionRepository.enabledSkills(),
                            decodeSubAgentRoles(cachedSettings().subAgentRoles)
                        )
                    )
                },
                { extensionRepository.enabledSkills().map { it.id } }
            )
    }

    val toolRegistry: ToolRegistry by lazy {
        ToolRegistry {
            listOf(
                BuiltinToolSource(builtinTools),
                // 联网工具只在用户开启联网且存在对应适配器时出现；旧供应商/旧插件不受影响。
                WebToolSource(
                    adaptersProvider = ::webAdapters,
                    enabled = { cachedSettings().searchEnabled },
                    // 指纹只看 manifest，避免判等时加载插件代码（delegate 每次都走这里）。
                    fingerprintProvider = {
                        builtinWebAdapters.map { it.id } to
                            extensionSources.filterIsInstance<WebAccessAdapterSource>()
                                .map { it.webAdapterFingerprint() }
                    },
                    preferredReadAdapterId = { cachedSettings().preferredReadUrlAdapter }
                )
            ) + extensionSources
        }
    }

    /**
     * 默认启用的工具：排除高危工具（run_shell / device），需用户显式开启。
     * 联网工具不在此列：它们由联网总开关在执行层门控，开启联网时再原子加入启用集合
     * （T07：旧版本迁移不得无条件把联网工具加入用户开启集合）。
     */
    val defaultEnabledTools: Set<String> by lazy {
        toolRegistry.all().map { it.name }
            .filterNot { it == "run_shell" || it == "device" || it == "browser_act" }
            .toSet()
    }

    // ---- 代理运行时：主循环与子代理（依赖上面全部装配） ----

    val agentRunner: AgentRunner by lazy {
        AgentRunner(
            sessionDao = database().sessionDao(),
            messageDao = database().messageDao(),
            toolCallDao = database().toolCallDao(),
            tokenStatDao = database().tokenStatDao(),
            toolRegistry = toolRegistry,
            // 新会话（历史不超过 1 条）自动带入最近一次被中断的任务
            latestInterruptedTask = { chatRepository().recentInterruptedSnapshot() },
            // 落库的用户可见文案跟随界面语言（AgentRunner 是纯 JVM 类，拿不到 Context）
            texts = agentTexts(),
            // Claude 使用原生 Messages API；其他供应商继续走 OpenAI 兼容客户端。
            clientFactory = { baseUrl, apiKey, apiPath, headers ->
                createPooledProviderClient(baseUrl, apiKey, apiPath, headers)
            },
            settingsClientFactory = { settings -> createPooledProviderClientForSettings(settings) },
            modelCapabilitiesRefresh = { candidates ->
                ModelCapabilitiesAutoRefresh.schedule(candidates) { settings ->
                    createPooledProviderClientForSettings(settings)
                }
            },
            // 该站点已被用户「本会话允许」时，browser_act 不再逐次弹确认（1.21.29）
            browserSiteAllowed = { name ->
                com.mobileagent.browser.BrowserActConfirmPolicy.allowWithoutConfirm(
                    name,
                    com.mobileagent.browser.BrowserEngine.currentHostOrNull()
                )
            },
            // 任务状态层（1.21.34）：主会话启用；子代理仍走无 DAO 的纯内存路径
            taskStateDaoOrNull = database().taskStateDao(),
            // 每轮重召回（1.21.34 P1）：第 2 轮起按最近上下文再检索一次，去重后由 Runner 限量追加。
            // 1.21.41（P2-8）：去重基线按 Runner 传入的 sessionId 取，不再用进程级单槽。
            memoryRecallProvider = { query, runSessionId ->
                val base = runMemoriesOf(runSessionId)
                val extra = memoryRepository().select(
                    enabledMemoriesForActiveRun(),
                    query,
                    currentRunRecallConfigOr { settingsStore().memoryRecallConfig() }
                ).map { it.content }
                extra.filter { cand -> base.none { it == cand } }.take(2)
            },
            // 记忆检索配置（1.23.79）：run 启动时读一次并冻结进 RunScope，
            // 之后 spawn_agent / run_team / 每轮重召回都从 run 快照取，不再各自回读 prefs。
            recallConfigProvider = { settingsStore().memoryRecallConfig() },
            database = database()
        )
    }

    /** 按当前 run 固化的助手记忆策略拉取可用记忆池（all / global_only / off）。 */
    private suspend fun enabledMemoriesForActiveRun(): List<MemoryEntity> {
        val activeId = currentRunPersonaIdOr(settingsStore().settings.first().activePersonaId)
            ?.takeIf { it >= 0 }
        val persona = activeId?.let { personaRepository().get(it) }
        return if (persona != null) {
            memoryRepository().enabledFor(persona)
        } else {
            memoryRepository().enabledFor(activeId)
        }
    }

    /**
     * AgentRunner 落进会话的用户可见文案。
     *
     * 键在 values/strings_agentmsg.xml（含 values-en 副本），followLang 每次现读，
     * 用户切语言后下一轮就生效。
     */
    private fun agentTexts(): AgentTexts = AgentTexts(
        noContent = { suffix ->
            LanguageStore.wrap(context).getString(R.string.agent_msg_no_content, suffix)
        },
        roundLimit = { max ->
            LanguageStore.wrap(context).getString(R.string.agent_msg_round_limit, max)
        },
        plannerPrompt = { goal ->
            LanguageStore.wrap(context).getString(R.string.agent_msg_planner_prompt, goal)
        },
        contextCompressFailed = {
            LanguageStore.wrap(context).getString(R.string.agent_msg_compress_failed)
        }
    )

    /** 子代理运行器；用 lambda 取注册表，避免与 toolRegistry 循环初始化。 */
    val subAgentRunner: SubAgentRunner by lazy {
        SubAgentRunner(
            { toolRegistry },
            database().tokenStatDao(),
            { cachedSettings().subAgentConcurrency },
            budgetProvider = { cachedSettings().subAgentTeamBudget },
            clientFactory = { baseUrl, apiKey, apiPath, headers ->
                createPooledProviderClient(baseUrl, apiKey, apiPath, headers)
            },
            settingsClientFactory = { settings -> createPooledProviderClientForSettings(settings) },
            modelCapabilitiesRefresh = { candidates ->
                ModelCapabilitiesAutoRefresh.schedule(candidates) { settings ->
                    createPooledProviderClientForSettings(settings)
                }
            },
            outputLanguageInstruction = { outputLanguageInstruction() },
            texts = agentTexts(),
            // 1.23.108（批次 B-2）：子代理会话落真实库，不再跑完即丢。
            // 不注入时默认走 InMemoryChatStore（行为与历史一致），所以这一行是
            // 「持久化」这件事唯一的总开关——去掉它，resume 与回看全部失效。
            chatStoreFactory = {
                PersistentChatStore(
                    database().sessionDao(),
                    database().messageDao(),
                    database().toolCallDao()
                )
            },
            // 1.23.108（批次 B-4）：子代理会话落库后必须防膨胀，
            // 否则每次 spawn 都新增一条 sessions 行，长期使用无界增长。
            sessionPruner = SubAgentSessionPruner(
                database().sessionDao(),
                database().messageDao(),
                toolCallDao = database().toolCallDao()
            )
        )
    }

    /**
     * 当前应注入的「输出语言」指令（见 [OutputLanguage]）。
     * 用函数而非缓存值：用户切语言后下一轮就该生效，不必重启。
     */
    fun outputLanguageInstruction(): String =
        OutputLanguage.instruction(LanguageStore.read(context), Locale.getDefault().toLanguageTag())
}
