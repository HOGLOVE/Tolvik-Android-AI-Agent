package com.mobileagent.ui.nav

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.runtime.saveable.rememberSaveable
import android.app.Activity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.mobileagent.R
import com.mobileagent.data.stats.StatsRange
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.resolveProviderSlot
import com.mobileagent.model.availableModels
import com.mobileagent.model.parseModelRef
import com.mobileagent.model.knownProviderIds
import com.mobileagent.ui.records.ToolCallDecision
import com.mobileagent.ui.records.ToolCallExportFormat
import com.mobileagent.ui.records.ToolCallRecordsScreen
import com.mobileagent.ui.records.ToolCallRecordsViewModel
import com.mobileagent.ui.records.formatToolCallJson
import com.mobileagent.ui.records.formatToolCallText
import com.mobileagent.ui.records.toolCallDecisionLabelRes
import com.mobileagent.ui.settings.AppearanceScreen
import com.mobileagent.ui.settings.DefaultModelScreen
import com.mobileagent.ui.settings.ProviderListScreen
import com.mobileagent.ui.settings.SettingsActions
import com.mobileagent.ui.settings.SettingsScreen
import com.mobileagent.ui.settings.SettingsViewModel
import com.mobileagent.ui.settings.BudgetSettingsScreen
import com.mobileagent.ui.settings.ToolsScreen
import com.mobileagent.ui.settings.screens.AboutScreen
import com.mobileagent.ui.settings.screens.BackupPassphraseDialog
import com.mobileagent.ui.settings.screens.BackupPassphraseMode
import com.mobileagent.data.backup.BackupCrypto
import com.mobileagent.ui.settings.screens.BackupScreen
import com.mobileagent.ui.settings.screens.BrowserSitesScreen
import com.mobileagent.ui.settings.screens.QuickPromptsScreen
import com.mobileagent.ui.settings.screens.ReplyStyleScreen
import com.mobileagent.ui.settings.screens.FavoritesScreen
import com.mobileagent.ui.settings.screens.GitHubScreen
import com.mobileagent.ui.settings.screens.LogScreen
import com.mobileagent.ui.settings.screens.ProviderDetailScreen
import com.mobileagent.ui.settings.screens.PluginProviderDetailScreen
import com.mobileagent.model.isPluginProviderId
import com.mobileagent.ui.settings.screens.TokenPriceDialog
import com.mobileagent.ui.settings.screens.TokenStatsScreen
import com.mobileagent.ui.workspace.SnapshotHistoryRoute
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 账户与设置类路由（12 条）。
 *
 * 从 `AppRoutes.kt` 的单一 628 行 `appRoutes` 按域拆出，路由路径、参数、
 * ViewModel owner 与副作用顺序均未改动。
 */
internal fun NavGraphBuilder.accountRoutes(
    navController: NavHostController
) {
    composable("settings") {
        SettingsRoute(
            navController = navController,
        )
    }

    composable("github") {
        GithubRoute(
            navController = navController,
        )
    }

    composable("favorites") {
        FavoritesRoute(
            navController = navController,
        )
    }

    composable("logs") {
        LogsRoute(
            navController = navController,
        )
    }

    composable("about") {
        AboutRoute(
            navController = navController,
        )
    }

    composable("token_stats") {
        TokenStatsRoute(
            navController = navController,
        )
    }

    composable("appearance") {
        AppearanceRoute(
            navController = navController,
        )
    }

    composable("default_model") {
        DefaultModelRoute(
            navController = navController,
        )
    }

    composable("provider_list") {
        ProviderListRoute(
            navController = navController,
        )
    }

    // 详情页带 providerId 参数：进入详情只查看/编辑该供应商，不改写当前供应商与当前模型。
    // 无参入口（如新建供应商成功后）回落为当前供应商。
    composable(
        route = "provider_config?providerId={providerId}",
        arguments = listOf(navArgument("providerId") {
            type = NavType.StringType
            nullable = true
            defaultValue = null
        })
    ) { entry ->
        ProviderConfigRoute(
            navController = navController,
            providerId = entry.arguments?.getString("providerId")?.takeIf { it.isNotBlank() },
        )
    }

    composable("tools") {
        ToolsRoute(
            navController = navController,
        )
    }

    composable("tool_call_records") {
        ToolCallRecordsRoute(
            navController = navController,
        )
    }

    composable("snapshot_history") {
        SnapshotHistoryRoute(
            onBack = { navController.popBackStackOrChat() },
        )
    }

    composable("budget_settings") {
        BudgetSettingsRoute(
            navController = navController,
        )
    }

    composable("backup") {
        BackupRoute(
            navController = navController,
        )
    }

    // v2 重构新增：弹层改独立页 + 白名单独立页。
    composable("quickprompts") {
        QuickPromptsRoute(navController = navController)
    }

    composable("replystyle") {
        ReplyStyleRoute(navController = navController)
    }

    composable("sites") {
        BrowserSitesRoute(navController = navController)
    }
}

@Composable
private fun SettingsRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val theme by vm.themeState.collectAsStateWithLifecycle()
    val cacheSize by vm.cacheSize.collectAsStateWithLifecycle()
    val attachBytes by vm.attachBytes.collectAsStateWithLifecycle()
    // 子代理会话条数（1.23.108，批次 B-4）：进设置页时取一次，清完再刷新。
    var subAgentSessions by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val personas by vm.personas.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Snackbar 文案在 Composable 作用域取好：scope.launch 里不能调 stringResource
    val defaultAssistantLabel = stringResource(R.string.assistant_picker_default)
    val noCacheLabel = stringResource(R.string.settings_cache_dialog_none)
    val noAttachLabel = stringResource(R.string.nav_attach_none)

    LaunchedEffect(Unit) { vm.refreshCacheSize() }
    LaunchedEffect(Unit) { subAgentSessions = vm.subAgentSessionCount() }

    val settingsActions = remember(
        vm, navController, scope, snackbarHostState, context, noCacheLabel, noAttachLabel
    ) {
        SettingsActions(
            onOpenGitHub = { navController.navigate("github") },
            onOpenModelConfig = { navController.navigate("provider_list") },
            onOpenDefaultModel = { navController.navigate("default_model") },
            onOpenAppearance = { navController.navigate("appearance") },
            onOpenAiAssistant = { navController.navigate("ai_assistant") },
            onOpenExtensions = { navController.navigate("extensions") },
            onOpenMemory = { navController.navigate("memory") },
            onOpenScheduledTasks = { navController.navigate("scheduled_tasks") },
            onOpenParamPresets = { navController.navigate("param_presets") },
            onOpenLinux = { navController.navigate("linux") },
            onOpenDeviceAutomation = { navController.navigate("device_automation") },
            onOpenVoice = { navController.navigate("voice") },
            onOpenBackup = { navController.navigate("backup") },
            onOpenToolCallRecords = { navController.navigate("tool_call_records") },
            onOpenBudget = { navController.navigate("budget_settings") },
            onOpenSubAgent = { navController.navigate("sub_agent") },
            onOpenSnapshotHistory = { navController.navigate("snapshot_history") },
            onOpenWorkspace = { navController.navigate("workspace_list") },
            onOpenTools = { navController.navigate("tools") },
            onOpenQuickPrompts = { navController.navigate("quickprompts") },
            onOpenBrowserSites = { navController.navigate("sites") },
            onOpenAbout = { navController.navigate("about") },
            onThemeModeChange = vm::setThemeMode,
            onThemePaletteChange = vm::setThemePalette,
            onVerbosityChange = vm::setVerbosity,
            onAutoCompressChange = vm::setAutoCompress,
            onContextWindowChange = vm::setContextWindowTokens,
            onMaxOutputChange = vm::setMaxOutputTokens,
            onToolPermissionChange = vm::setToolPermission,
            onBrowserEvalChange = vm::setBrowserEvalEnabled,
            onClearCache = {
                scope.launch {
                    val freed = vm.clearCache()
                    snackbarHostState.showSnackbar(
                        if (freed > 0) context.getString(R.string.nav_cache_cleared, freed / 1024) else noCacheLabel
                    )
                }
            },
            onReclaimAttachments = {
                scope.launch {
                    val freed = vm.reclaimOrphanAttachments()
                    snackbarHostState.showSnackbar(
                        if (freed > 0) context.getString(R.string.nav_attach_reclaimed, freed / 1024) else noAttachLabel
                    )
                }
            },
            onClearSubAgentSessions = {
                // 清完把条数刷回 0，入口行随之隐藏（只在有会话时才显示）。
                val result = vm.clearSubAgentSessions()
                subAgentSessions = vm.subAgentSessionCount()
                result
            }
        )
    }

    SettingsScreen(
        state = state,
        theme = theme,
        aiAssistantName = personas.firstOrNull { it.id == state.activePersonaId }?.name ?: defaultAssistantLabel,
        githubLogin = state.githubLogin,
        cacheSize = cacheSize,
        attachBytes = attachBytes,
        subAgentSessions = subAgentSessions,
        actions = settingsActions,
        onBack = { navController.popBackStackOrChat() }
    )

    Box(modifier = Modifier.fillMaxSize()) {
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
private fun GithubRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val busy by vm.githubBusy.collectAsStateWithLifecycle()
    val message by vm.githubMessage.collectAsStateWithLifecycle()
    val devicePrompt by vm.githubDeviceCode.collectAsStateWithLifecycle()
    GitHubScreen(
        login = state.githubLogin,
        name = state.githubName,
        savedClientId = state.githubClientId,
        busy = busy,
        message = message,
        devicePrompt = devicePrompt,
        onLoginWithToken = vm::loginWithToken,
        onStartDeviceFlow = vm::startDeviceFlow,
        onCancelDeviceFlow = vm::cancelDeviceFlow,
        onLogout = vm::logoutGithub,
        onSetClientId = vm::setGithubClientId,
        onDismissMessage = vm::dismissGithubMessage,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun FavoritesRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val favorites by vm.favorites.collectAsStateWithLifecycle()
    FavoritesScreen(
        favorites = favorites,
        onDelete = vm::deleteFavorite,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun LogsRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val content by vm.logContent.collectAsStateWithLifecycle()
    val entries by vm.logEntries.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(Unit) { vm.refreshLog() }
    val copyLogText: (String) -> Unit = { text ->
        runCatching {
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager
            clipboard?.setPrimaryClip(
                android.content.ClipData.newPlainText("log", text)
            )
        }
    }
    val logShareScope = androidx.compose.runtime.rememberCoroutineScope()
    LogScreen(
        entries = entries,
        content = content,
        onCopy = { copyLogText(content) },
        onCopyEntry = { entry -> copyLogText(entry.plainText()) },
        onShare = {
            // 日志已由 AppLog 统一脱敏，超长时在 IO 线程写 FileProvider 缓存文件避免主线程卡顿与 Binder 超限
            shareTextOrFileAsync(
                scope = logShareScope,
                context = context,
                mimeType = "text/plain",
                fileName = "tolvik-logs.txt",
                subject = "Tolvik " + context.getString(com.mobileagent.R.string.settings_logs_title),
                chooserTitle = null,
                content = content
            )
        },
        onDeleteEntry = vm::deleteLogEntry,
        onClear = vm::clearLog,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun AboutRoute(
    navController: NavHostController
) {
    AboutScreen(onOpenLogs = { navController.navigate("logs") }, onBack = { navController.popBackStackOrChat() })
}

@Composable
private fun TokenStatsRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val stats by vm.statsUi.collectAsStateWithLifecycle()
    val settings by vm.state.collectAsStateWithLifecycle()
    val statsShareScope = androidx.compose.runtime.rememberCoroutineScope()
    var showPrices by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.loadStats(StatsRange.WEEK) }
    TokenStatsScreen(
        stats = stats,
        onSelectRange = vm::loadStats,
        onPrevPage = { vm.statsPage(stats.pageIndex - 1) },
        onNextPage = { vm.statsPage(stats.pageIndex + 1) },
        onClear = vm::clearStats,
        onDeleteRecord = vm::deleteStat,
        onDeleteRange = vm::deleteStatsInRange,
        onDeleteProviderGroup = vm::deleteProviderGroup,
        onDeleteModelGroup = vm::deleteModelGroup,
        onClearAll = vm::clearAllStatsIncludingArchive,
        onExportCsv = {
            val csv = vm.exportTokenStatsCsv()
            shareTextOrFileAsync(
                scope = statsShareScope,
                context = navController.context,
                mimeType = "text/csv",
                fileName = "tolvik-token-stats.csv",
                subject = "tolvik-token-stats.csv",
                chooserTitle = navController.context.getString(R.string.token_stats_export_csv_chooser),
                content = csv
            )
        },
        onOpenPriceSettings = { showPrices = true },
        onBack = { navController.popBackStackOrChat() }
    )
    if (showPrices) {
        TokenPriceDialog(
            inputPrice = settings.inputPricePerM,
            outputPrice = settings.outputPricePerM,
            onConfirm = { input, output ->
                vm.setPricesPerM(input, output)
                showPrices = false
            },
            onDismiss = { showPrices = false }
        )
    }
}

@Composable
private fun AppearanceRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val theme by vm.themeState.collectAsStateWithLifecycle()
    val language by vm.language.collectAsStateWithLifecycle()
    val activity = LocalContext.current as? Activity
    AppearanceScreen(
        theme = theme,
        language = language,
        onThemeModeChange = vm::setThemeMode,
        onPaletteChange = vm::setThemePalette,
        onCustomPaletteChange = vm::setCustomThemePalette,
        onLanguageChange = { lang ->
            vm.setLanguage(lang)
            activity?.recreate()
        },
        onDynamicColorChange = vm::setDynamicColor,
        onAmoledChange = vm::setAmoled,
        onSmoothStreamChange = vm::setSmoothStream,
        onShowModelNameChange = vm::setShowModelName,
        onShowTimestampChange = vm::setShowTimestamp,
        onShowMessageMetaChange = vm::setShowMessageMeta,
        onShowTaskProgressChange = vm::setShowTaskProgress,
        onShowUserAvatarChange = vm::setShowUserAvatar,
        onBubbleOpacityChange = vm::setBubbleOpacity,
        onChatFontScaleChange = vm::setChatFontScale,
        onAutoConvertLongTextToDocChange = vm::setAutoConvertLongTextToDoc,
        onLongTextToDocThresholdChange = vm::setLongTextToDocThreshold,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun DefaultModelRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    DefaultModelScreen(
        state = state,
        options = availableModels(state),
        onSetRoleModel = { role, model ->
            when (role) {
                "chat" -> {
                    val ref = parseModelRef(model, knownProviderIds(state))
                    if (ref != null) vm.selectProviderAndModel(ref.providerId, ref.model)
                    else vm.setModel(model)
                }
                "quick" -> vm.setQuickModel(model)
                "translate" -> vm.setTranslateModel(model)
                "ocr" -> vm.setOcrModel(model)
                "compress" -> vm.setCompressModel(model)
                "fallback" -> vm.setFallbackModel(model)
                "image" -> vm.setImageModel(model)
                "video" -> vm.setVideoModel(model)
            }
        },
        onOpenProviderConfig = { navController.navigate("provider_list") },
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun ProviderListRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    ProviderListScreen(
        state = state,
        // 列表点击只打开详情页，不切供应商（旧实现调 vm.selectProvider，点开哪家就把
        // 当前模型换成哪家）。切换只发生在详情页的「设为当前供应商」按钮。
        onSelectProvider = { id ->
            navController.navigate("provider_config?providerId=${Uri.encode(id)}")
        },
        onDeleteProvider = vm::deleteProvider,
        onCreateProvider = { templateId, name, apiKey, baseUrl, apiPath ->
            vm.createProvider(templateId, name, apiKey, baseUrl, apiPath) { result ->
                result.onSuccess {
                    if (navController.currentDestination?.route?.startsWith("provider_config") != true) {
                        navController.navigate("provider_config")
                    }
                }.onFailure {
                    Toast.makeText(
                        context,
                        context.getString(R.string.provider_create_failed),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        },
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun ProviderConfigRoute(
    navController: NavHostController,
    providerId: String?
) {
    // 详情页复用 provider_list 条目的 ViewModel，避免导航瞬间创建第二个 SettingsViewModel
    // （重复启动大量观察器/设备检查），也避免新页面先拿到默认 providerId 再等 DataStore 回灌。
    val providerListEntry = remember(navController) {
        runCatching { navController.getBackStackEntry("provider_list") }.getOrNull()
    }
    val vm: SettingsViewModel = if (providerListEntry != null) {
        viewModel(viewModelStoreOwner = providerListEntry)
    } else {
        viewModel()
    }
    val state by vm.state.collectAsStateWithLifecycle()
    val fetching by vm.fetchingModels.collectAsStateWithLifecycle()
    val fetched by vm.fetchedModels.collectAsStateWithLifecycle()
    val fetchError by vm.fetchError.collectAsStateWithLifecycle()
    val testState by vm.testState.collectAsStateWithLifecycle()
    val keyPools by vm.apiKeyPools.collectAsStateWithLifecycle()
    val keyTestResults by vm.apiKeyTestResults.collectAsStateWithLifecycle()
    // 路由没传 id（如新建成功后进入）时回落为当前供应商；否则只读/写路由指定的这一家。
    val targetId = providerId ?: state.providerId
    val targetModel = if (targetId == state.providerId) {
        state.model
    } else {
        resolveProviderSlot(state.providerConfigs, targetId).model
    }
    if (isPluginProviderId(targetId)) {
        PluginProviderDetailScreen(
            state = state,
            providerId = targetId,
            fetchingModels = fetching,
            fetchedModels = fetched,
            fetchError = fetchError,
            testState = testState,
            onOpenPluginUi = { id ->
                vm.openPluginUi(id)
                navController.navigate("plugin_ui/${android.net.Uri.encode(id)}")
            },
            onFetchModels = { vm.fetchModels(targetId) },
            onSaveModels = { models -> vm.saveSelectedProviderModels(targetId, models) },
            onAddModel = { model -> vm.addProviderModel(targetId, model) },
            onRemoveModel = { model -> vm.removeProviderModel(targetId, model) },
            onSelectModel = { model -> vm.setModel(targetId, model) },
            onEnabledChange = { enabled -> vm.setProviderEnabled(targetId, enabled) },
            onTestConnection = {
                vm.testConnection(targetId, "", "", "", targetModel)
            },
            onSetCurrent = { vm.selectProvider(targetId) },
            onDeleteProvider = {
                vm.deleteProvider(targetId)
                navController.popBackStackOrChat()
            },
            onBack = { navController.popBackStackOrChat() }
        )
        return
    }
    ProviderDetailScreen(
        state = state,
        providerId = targetId,
        preset = ProviderPreset.byId(targetId),
        fetchedModels = fetched,
        fetchingModels = fetching,
        fetchError = fetchError,
        testState = testState,
        keyPool = keyPools.firstOrNull { it.providerId == targetId }
            ?: com.mobileagent.model.ProviderKeyPool(providerId = targetId),
        onSaveKeyPool = { pool, onComplete -> vm.saveApiKeyPool(pool, onComplete) },
        onResetKeyHealth = { keyId -> vm.resetApiKeyHealth(targetId, keyId) },
        onTestApiKey = { keyId -> vm.testApiKeyIndividually(targetId, keyId) },
        apiKeyTestResults = keyTestResults
            .filterKeys { it.startsWith("$targetId::") }
            .mapKeys { (key, _) -> key.removePrefix("$targetId::") },
        onCommitDraft = vm::saveProviderDraft,
        onEnabledChange = { enabled -> vm.setProviderEnabled(targetId, enabled) },
        onReplayReasoningChange = { enabled -> vm.setReplayReasoning(targetId, enabled) },
        onFetchModels = { vm.fetchModels(targetId) },
        onTestConnection = { apiKey, baseUrl, apiPath, model ->
            vm.testConnection(targetId, apiKey, baseUrl, apiPath, model)
        },
        onSaveModels = { models -> vm.saveSelectedProviderModels(targetId, models) },
        onAddModel = { model -> vm.addProviderModel(targetId, model) },
        onRemoveModel = { model -> vm.removeProviderModel(targetId, model) },
        onSelectModel = { model -> vm.setModel(targetId, model) },
        onSave = { vm.saveProviderConfig(targetId) },
        onSetCurrent = { vm.selectProvider(targetId) },
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun ToolsRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    ToolsScreen(
        current = state.toolPermission,
        tools = vm.tools,
        enabledTools = state.enabledTools,
        onSelect = vm::setToolPermission,
        onToggleTool = vm::setToolEnabled,
        onShellAllowlistChange = vm::setShellAllowlist,
        shellAllowlist = state.shellAllowlist,
        confirmHighRisk = state.confirmHighRisk,
        onConfirmHighRiskChange = vm::setConfirmHighRisk,
        lazyPluginSchemas = state.lazyPluginSchemas,
        onLazyPluginSchemasChange = vm::setLazyPluginSchemas,
        mountSdcard = state.mountSdcard,
        onMountSdcardChange = vm::setMountSdcard,
        readUrlAdapters = vm.readUrlAdapters,
        preferredReadAdapterId = state.preferredReadUrlAdapter,
        onPreferredReadAdapterChange = vm::setPreferredReadUrlAdapter,
        onBack = { navController.popBackStackOrChat() }
    )
}

/**
 * Token 预算页（1.21.52）。
 *
 * 页面自己读写 SettingsStore（不经 SettingsViewModel）：这两个上限只被 AgentRunner 读，
 * 没必要为了一个新页面去扩 ViewModel 的 state 与构造签名。
 */
@Composable
private fun BudgetSettingsRoute(
    navController: NavHostController
) {
    BudgetSettingsScreen(
        onBack = { navController.popBackStackOrChat() },
        onOpenTokenStats = { navController.navigate("token_stats") }
    )
}

@Composable
private fun BackupRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val scope = rememberCoroutineScope()
    val busy by vm.backupBusy.collectAsStateWithLifecycle()
    val message by vm.backupMessage.collectAsStateWithLifecycle()

    // 选完文件后先存起来，等口令确认了再真正执行（rememberSaveable 防止旋转/后台回收丢失）。
    var pendingExport by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Uri?>(null) }
    var pendingImport by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Uri?>(null) }
    var pendingPlainImport by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Uri?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> uri?.let { pendingExport = it } }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        // 先只读探测格式：明文备份绝不问口令（老用户行为完全不变）。
        scope.launch {
            if (vm.probeBackupFormat(uri) == BackupCrypto.Format.ENCRYPTED) {
                pendingImport = uri
            } else {
                pendingPlainImport = uri
            }
        }
    }

    BackupScreen(
        busy = busy,
        message = message,
        onExport = { exportLauncher.launch("tolvik-backup.json") },
        onImport = { importLauncher.launch(arrayOf("application/json")) },
        onBack = { navController.popBackStackOrChat() }
    )

    // 导出：先问口令（可留空，留空需二次确认才走明文）
    pendingExport?.let { uri ->
        BackupPassphraseDialog(
            mode = BackupPassphraseMode.Export,
            onDismiss = { pendingExport = null },
            onConfirm = { passphrase ->
                pendingExport = null
                vm.exportBackup(uri, passphrase)
            }
        )
    }

    // 导入：只有探测到加密文件才会走到这里
    pendingImport?.let { uri ->
        BackupPassphraseDialog(
            mode = BackupPassphraseMode.Import,
            onDismiss = { pendingImport = null },
            onConfirm = { passphrase ->
                pendingImport = null
                // 口令在点击确认这一刻已确定，直接以挂起回调形式交给 restore，
                // 不让 ViewModel 持有任何 UI 状态。
                vm.importBackup(uri) { passphrase }
            }
        )
    }

    // 导入明文备份：先二次确认覆盖风险与安全提示
    pendingPlainImport?.let { uri ->
        AppAlertDialog(
            onDismissRequest = { pendingPlainImport = null },
            title = { androidx.compose.material3.Text(stringResource(R.string.backup_plain_restore_title)) },
            text = {
                androidx.compose.material3.Text(stringResource(R.string.backup_plain_restore_body))
            },
            confirmButton = {
                AppDialogConfirmButton(onClick = {
                    pendingPlainImport = null
                    vm.importBackup(uri)
                }) { androidx.compose.material3.Text(stringResource(R.string.backup_plain_restore_confirm)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingPlainImport = null }) {
                    androidx.compose.material3.Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

/**
 * 工具调用记录页。
 *
 * 导出走 `Intent.ACTION_SEND`（与日志页同一套做法）：不写文件、不要存储权限，
 * 由用户选微信/邮件/剪贴板等目标。文案在 Composable 作用域取好再传进纯函数，
 * 保证导出内容跟随界面语言。
 */
@Composable
private fun ToolCallRecordsRoute(
    navController: NavHostController
) {
    val vm: ToolCallRecordsViewModel = viewModel()
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val rows by vm.rows.collectAsStateWithLifecycle()
    val totalCount by vm.totalCount.collectAsStateWithLifecycle()
    val sessionFilter by vm.sessionFilter.collectAsStateWithLifecycle()
    val onlyFailed by vm.onlyFailed.collectAsStateWithLifecycle()
    val keyword by vm.keyword.collectAsStateWithLifecycle()
    val exportingSessionId by vm.exportingSessionId.collectAsStateWithLifecycle()
    val exportNotice by vm.exportNotice.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // SAF 创建文件：先记下待导出的会话与格式（rememberSaveable 跨选择器/旋转保留），拿到 Uri 后再交给 VM 分页写入
    var pendingSessionId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Long?>(null) }
    var pendingSessionFormatName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val sessionExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val targetId = pendingSessionId
        val targetFormat = pendingSessionFormatName?.let { name ->
            runCatching { com.mobileagent.data.export.ExportFormat.valueOf(name) }.getOrNull()
        }
        pendingSessionId = null
        pendingSessionFormatName = null
        if (uri != null && targetId != null && targetFormat != null) {
            val zone = ZoneId.systemDefault()
            vm.exportConversationToUri(
                sessionId = targetId,
                uri = uri,
                format = targetFormat,
                formatTime = { EXPORT_TIME_FORMATTER.format(Instant.ofEpochMilli(it).atZone(zone)) },
                onDone = { count -> "done:$count" }
            )
        }
    }
    val exportScope = androidx.compose.runtime.rememberCoroutineScope()
    val subject = stringResource(R.string.records_export_subject)
    val header = stringResource(R.string.records_export_header)
    val okText = stringResource(R.string.records_item_ok)
    val failText = stringResource(R.string.records_item_failed)
    val argsLabel = stringResource(R.string.records_export_args_label)
    val resultLabel = stringResource(R.string.records_export_result_label)

    ToolCallRecordsScreen(
        sessions = sessions,
        rows = rows,
        totalCount = totalCount,
        selectedSessionId = sessionFilter,
        onlyFailed = onlyFailed,
        keyword = keyword,
        onSessionFilterChange = vm::setSessionFilter,
        onOnlyFailedChange = vm::setOnlyFailed,
        onKeywordChange = vm::setKeyword,
        onClear = vm::clearFiltered,
        onExport = { format ->
            val exportRows = vm.exportRows()
            val ext = if (format == ToolCallExportFormat.JSON) "json" else "txt"
            exportScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val zone = ZoneId.systemDefault()
                val exportedAt = EXPORT_TIME_FORMATTER.format(Instant.now().atZone(zone))
                val text = when (format) {
                    ToolCallExportFormat.TEXT -> formatToolCallText(
                        rows = exportRows,
                        header = header + "\n" + exportedAt,
                        formatTime = { EXPORT_TIME_FORMATTER.format(Instant.ofEpochMilli(it).atZone(zone)) },
                        decisionLabel = { decision: ToolCallDecision ->
                            context.getString(toolCallDecisionLabelRes(decision))
                        },
                        okText = okText,
                        failText = failText,
                        argsLabel = argsLabel,
                        resultLabel = resultLabel
                    )
                    ToolCallExportFormat.JSON -> formatToolCallJson(exportRows, exportedAt)
                }
                val preparedIntent = prepareShareTextOrFileIntent(
                    context = context,
                    mimeType = "text/plain",
                    fileName = "tolvik-tool-calls.$ext",
                    subject = subject,
                    content = text
                )
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    runCatching {
                        context.startActivity(android.content.Intent.createChooser(preparedIntent, subject))
                    }
                }
            }
        },
        onExportSession = { sessionId, format ->
            pendingSessionId = sessionId
            pendingSessionFormatName = format.name
            val ext = if (format == com.mobileagent.data.export.ExportFormat.JSON) "json" else "md"
            val title = sessions.firstOrNull { it.id == sessionId }?.title.orEmpty()
            val safe = title.replace(SAFE_EXPORT_TITLE_REGEX, "_").take(40)
            sessionExportLauncher.launch("tolvik-conversation-$sessionId-$safe.$ext")
        },
        exportingSessionId = exportingSessionId,
        exportNotice = exportNotice,
        onClearExportNotice = vm::clearExportNotice,
        onCancelExport = vm::cancelExport,
        onBack = { navController.popBackStackOrChat() }
    )
}

/** 快捷提示词管理页（v2：原底部弹层平移为独立页；数据走同一个 vm.setQuickPrompts）。 */
@Composable
private fun QuickPromptsRoute(navController: NavHostController) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    QuickPromptsScreen(
        prompts = state.quickPrompts,
        onSave = vm::setQuickPrompts,
        onBack = { navController.popBackStackOrChat() }
    )
}

/** 回复风格页（v2：原底部弹层平移为独立页；数据走同一个 vm.setVerbosity）。 */
@Composable
private fun ReplyStyleRoute(navController: NavHostController) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    ReplyStyleScreen(
        current = state.verbosity,
        onSelect = { vm.setVerbosity(it); navController.popBackStackOrChat() },
        onBack = { navController.popBackStackOrChat() }
    )
}

/** 已放行浏览器站点页（v2 新增；数据仍走 BrowserSiteAllowlist，不经 ViewModel）。 */
@Composable
private fun BrowserSitesRoute(navController: NavHostController) {
    BrowserSitesScreen(onBack = { navController.popBackStackOrChat() })
}

/** 导出文本超过 64K 字符（中文/emoji 约 128–256 KB）时改写缓存文件走 FileProvider EXTRA_STREAM，避免 Intent.EXTRA_TEXT 触发 TransactionTooLargeException。 */
internal fun prepareShareTextOrFileIntent(
    context: android.content.Context,
    mimeType: String,
    fileName: String,
    subject: String,
    content: String
): android.content.Intent {
    val useFile = content.length > 64 * 1024
    return if (useFile) {
        val uri = runCatching {
            val dir = java.io.File(context.cacheDir, "shared").apply { mkdirs() }
            val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
            dir.listFiles()?.forEach { old ->
                if (old.isFile && old.lastModified() < cutoff) runCatching { old.delete() }
            }
            val safeName = java.io.File(fileName).name.ifBlank { "tolvik-share.txt" }
            val outFile = java.io.File(dir, safeName)
            outFile.writeText(content, Charsets.UTF_8)
            androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
        }.getOrNull()
        if (uri != null) {
            android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(android.content.Intent.EXTRA_SUBJECT, subject)
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(android.content.Intent.EXTRA_SUBJECT, subject)
                putExtra(android.content.Intent.EXTRA_TEXT, content.take(64 * 1024))
            }
        }
    } else {
        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(android.content.Intent.EXTRA_SUBJECT, subject)
            putExtra(android.content.Intent.EXTRA_TEXT, content)
        }
    }
}

internal fun shareTextOrFileAsync(
    scope: kotlinx.coroutines.CoroutineScope,
    context: android.content.Context,
    mimeType: String,
    fileName: String,
    subject: String,
    chooserTitle: String?,
    content: String
) {
    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
        val intent = prepareShareTextOrFileIntent(context, mimeType, fileName, subject, content)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            runCatching {
                context.startActivity(android.content.Intent.createChooser(intent, chooserTitle))
            }
        }
    }
}

internal fun shareTextOrFile(
    context: android.content.Context,
    mimeType: String,
    fileName: String,
    subject: String,
    chooserTitle: String?,
    content: String
) {
    val intent = prepareShareTextOrFileIntent(context, mimeType, fileName, subject, content)
    runCatching {
        context.startActivity(android.content.Intent.createChooser(intent, chooserTitle))
    }
}

private val EXPORT_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private val SAFE_EXPORT_TITLE_REGEX = Regex("[^\\w\\-一-龥]")
