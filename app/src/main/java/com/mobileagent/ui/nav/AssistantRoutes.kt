package com.mobileagent.ui.nav

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.mobileagent.R
import com.mobileagent.agent.DistributedRoles
import com.mobileagent.agent.decodeSubAgentRoles
import com.mobileagent.model.availableModels
import com.mobileagent.ui.settings.SettingsViewModel
import com.mobileagent.ui.settings.screens.AiAssistantScreen
import com.mobileagent.ui.settings.screens.DeviceAutomationScreen
import com.mobileagent.ui.settings.screens.ExtensionsScreen
import com.mobileagent.ui.settings.screens.LinuxScreen
import com.mobileagent.ui.settings.screens.MemoryScreen
import com.mobileagent.ui.settings.screens.PluginDetailScreen
import com.mobileagent.ui.settings.screens.PluginUiView
import com.mobileagent.ui.settings.screens.ScheduledTasksScreen
import com.mobileagent.ui.settings.screens.ChatParamPresetScreen
import com.mobileagent.ui.settings.screens.SubAgentScreen
import com.mobileagent.ui.settings.screens.VoiceScreen
import kotlinx.coroutines.launch
import androidx.navigation.NavBackStackEntry

/**
 * 助手、扩展与设备类路由（9 条）。
 *
 * 从 `AppRoutes.kt` 的单一 628 行 `appRoutes` 按域拆出，路由路径、参数、
 * ViewModel owner 与副作用顺序均未改动。
 */
internal fun NavGraphBuilder.assistantRoutes(
    navController: NavHostController
) {
    composable("ai_assistant") {
        AiAssistantRoute(
            navController = navController,
        )
    }

    composable("memory") {
        MemoryRoute(
            navController = navController,
        )
    }

    composable("voice") {
        VoiceRoute(
            navController = navController,
        )
    }

    composable("sub_agent") {
        SubAgentRoute(
            navController = navController,
        )
    }

    composable("device_automation") {
        DeviceAutomationRoute(
            navController = navController,
        )
    }

    composable("linux") {
        LinuxRoute(
            navController = navController,
        )
    }

    composable("extensions") {
        ExtensionsRoute(
            navController = navController,
        )
    }

    composable("plugin_detail/{pluginId}") { entry ->
        PluginDetailRoute(
            navController = navController,
            entry = entry,
        )
    }

    composable("plugin_ui/{pluginId}") { entry ->
        PluginUiRoute(
            navController = navController,
            entry = entry,
        )
    }

    composable("scheduled_tasks") {
        ScheduledTasksRoute(
            navController = navController,
        )
    }

    composable("param_presets") {
        ParamPresetsRoute(
            navController = navController,
        )
    }
}

@Composable
private fun ParamPresetsRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val presets by vm.chatParamPresets.collectAsStateWithLifecycle()
    val bindings by vm.chatParamBindings.collectAsStateWithLifecycle()
    val personas by vm.personas.collectAsStateWithLifecycle()
    ChatParamPresetScreen(
        presets = presets,
        bindings = bindings,
        personas = personas,
        newId = vm::nextChatParamPresetId,
        onSave = vm::saveChatParamPreset,
        onDelete = vm::deleteChatParamPreset,
        onBind = vm::bindChatParamPreset,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun AiAssistantRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val personas by vm.personas.collectAsStateWithLifecycle()
    val memories by vm.memories.collectAsStateWithLifecycle()
    AiAssistantScreen(
        personas = personas,
        activeId = state.activePersonaId,
        globalSettings = state,
        tools = vm.tools,
        modelOptions = availableModels(state),
        workspaces = state.workspaces,
        localWorkspaces = state.localWorkspaces,
        onSetActive = vm::setActivePersona,
        onAdd = vm::addPersona,
        onUpdate = vm::updatePersona,
        onDelete = vm::deletePersona,
        onPickAvatar = { persona, uri -> vm.saveAvatar(uri, persona) },
        onApplyGlobal = vm::applyGlobal,
        onToggleTool = vm::setToolEnabled,
        memories = memories,
        onAddMemory = { personaId, content ->
            vm.addMemory(content, com.mobileagent.model.MEMORY_OTHER, personaId)
        },
        onDeleteMemory = vm::deleteMemory,
        onOpenParamPresets = { navController.navigate("param_presets") },
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun MemoryRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val memories by vm.memories.collectAsStateWithLifecycle()
    val recall by vm.recallConfig.collectAsStateWithLifecycle()
    val recallPresets by vm.recallPresets.collectAsStateWithLifecycle()
    val activePresetId by vm.activeRecallPresetId.collectAsStateWithLifecycle()
    val personas by vm.personas.collectAsStateWithLifecycle()
    val embeddingProbe by vm.embeddingProbe.collectAsStateWithLifecycle()
    MemoryScreen(
        memories = memories,
        personaNames = personas.associate { it.id to it.name },
        autoMemory = state.autoMemory,
        onSetAutoMemory = vm::setAutoMemory,
        onAdd = vm::addMemory,
        onUpdate = vm::updateMemory,
        onDelete = vm::deleteMemory,
        onBack = { navController.popBackStackOrChat() },
        activePersonaId = state.activePersonaId.takeIf { it >= 0 },
        onPromoteGlobal = vm::promoteMemoriesToGlobal,
        recallConfig = recall,
        onSetRecallTopK = vm::setRecallTopK,
        onSetRecallQuota = vm::setRecallQuota,
        onSetRecallBudget = vm::setRecallBudget,
        onSetRecallOrder = vm::setRecallCategoryOrder,
        onSetRecallTriggers = vm::setRecallTriggers,
        recallPresets = recallPresets,
        activeRecallPresetId = activePresetId,
        onSaveRecallPreset = vm::saveRecallPreset,
        onActivateRecallPreset = vm::activateRecallPreset,
        onDeleteRecallPreset = vm::deleteRecallPreset,
        embeddingModel = state.embeddingModel,
        onSetEmbeddingModel = vm::setEmbeddingModel,
        embeddingProbe = embeddingProbe,
        onProbeEmbeddingModel = vm::probeEmbeddingModel,
        onApplyProbedEmbeddingModel = vm::applyProbedEmbeddingModel
    )
}

@Composable
private fun VoiceRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    VoiceScreen(
        engine = state.voiceSttEngine,
        sttModel = state.sttModel,
        modelOptions = availableModels(state),
        currentProviderId = state.providerId,
        onSetEngine = vm::setVoiceSttEngine,
        onSetModel = vm::setSttModel,
        onOpenProviderConfig = { navController.navigate("provider_list") },
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun SubAgentRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val skills by vm.skills.collectAsStateWithLifecycle()
    val effectiveRoles = remember(skills, state.subAgentRoles) {
        DistributedRoles.effective(skills, decodeSubAgentRoles(state.subAgentRoles))
    }
    SubAgentScreen(
        enabled = "spawn_agent" in state.enabledTools,
        model = state.subAgentModel,
        toolsJson = state.subAgentTools,
        tools = vm.tools,
        globalTools = state.enabledTools,
        maxRounds = state.subAgentMaxRounds,
        concurrency = state.subAgentConcurrency,
        modelOptions = availableModels(state),
        currentProviderId = state.providerId,
        onToggleEnabled = vm::setSubAgentEnabled,
        onSetModel = vm::setSubAgentModel,
        onSetTools = vm::setSubAgentTools,
        onFollowGlobal = vm::followGlobalSubAgentTools,
        onSetMaxRounds = vm::setSubAgentMaxRounds,
        onSetConcurrency = vm::setSubAgentConcurrency,
        teamBudget = state.subAgentTeamBudget,
        onSetTeamBudget = vm::setSubAgentTeamBudget,
        roles = effectiveRoles,
        onSaveRoles = vm::setSubAgentRoles,
        onOpenProviderConfig = { navController.navigate("provider_list") },
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun DeviceAutomationRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val connected by vm.deviceConnected.collectAsStateWithLifecycle()
    val channel by vm.deviceChannel.collectAsStateWithLifecycle()
    val capabilities by vm.deviceCapabilities.collectAsStateWithLifecycle()
    val shizukuState by vm.shizukuState.collectAsStateWithLifecycle()
    val settings by vm.state.collectAsStateWithLifecycle()
    val rootDetected by vm.rootDetected.collectAsStateWithLifecycle()
    val rootMessage by vm.rootMessage.collectAsStateWithLifecycle()
    val deviceMessage by vm.deviceMessage.collectAsStateWithLifecycle()
    val scriptMessage by vm.deviceScriptMessage.collectAsStateWithLifecycle()
    val scripts by vm.deviceScripts.collectAsStateWithLifecycle()
    val recording by vm.deviceRecording.collectAsStateWithLifecycle()
    // 从系统无障碍设置或 Shizuku 授权页切回时自动刷新通道与脚本状态
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        vm.refreshDevice()
        vm.refreshShizuku()
        vm.refreshRoot()
        vm.refreshDeviceScripts()
    }
    // 通道连接或录停状态变化时按需同步通道与脚本（首次进入已由 ON_RESUME 刷新，跳过首帧重复触发）
    val initialized = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(connected, shizukuState, recording) {
        if (!initialized.value) {
            initialized.value = true
            return@LaunchedEffect
        }
        vm.refreshDevice()
        vm.refreshDeviceScripts()
    }
    DeviceAutomationScreen(
        connected = connected,
        channelLabel = channel,
        capabilities = capabilities,
        shizukuState = shizukuState,
        deviceToolEnabled = "device" in settings.enabledTools,
        deviceVision = settings.deviceVision,
        rootChannel = settings.rootChannel,
        rootDetected = rootDetected,
        rootMessage = rootMessage,
        deviceMessage = deviceMessage,
        scriptMessage = scriptMessage,
        scripts = scripts,
        recording = recording,
        onToggleDeviceTool = { vm.setToolEnabled("device", it) },
        onStartRecording = vm::startDeviceRecording,
        onSaveRecording = vm::saveDeviceRecording,
        onCancelRecording = vm::cancelDeviceRecording,
        onRunScript = vm::runDeviceScript,
        onRenameScript = vm::renameDeviceScript,
        onDeleteScript = vm::deleteDeviceScript,
        onRequestShizuku = vm::requestShizukuPermission,
        onToggleDeviceVision = vm::setDeviceVision,
        onToggleRoot = vm::setRootChannel,
        onSelfCheckRoot = vm::selfCheckRoot,
        onSelfCheckDevice = vm::selfCheckDevice,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun LinuxRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val ready by vm.linuxReady.collectAsStateWithLifecycle()
    val busy by vm.linuxBusy.collectAsStateWithLifecycle()
    val progress by vm.linuxProgress.collectAsStateWithLifecycle()
    val size by vm.linuxSize.collectAsStateWithLifecycle()
    val storageGranted by vm.storageGranted.collectAsStateWithLifecycle()
    val linuxMessage by vm.linuxMessage.collectAsStateWithLifecycle()
    val compatMode by vm.linuxCompatMode.collectAsStateWithLifecycle()
    val shimReady by vm.linuxShimReady.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refreshLinux() }
    LinuxScreen(
        ready = ready,
        busy = busy,
        progress = progress,
        sizeBytes = size,
        storageGranted = storageGranted,
        message = linuxMessage,
        onInitialize = vm::initLinux,
        onReset = vm::resetLinux,
        onOpenTerminal = { navController.navigate("terminal") },
        onSelfCheck = vm::selfCheckLinux,
        onInstall = vm::installPackages,
        compatMode = compatMode,
        shimReady = shimReady,
        onCompatModeChange = vm::setLinuxCompatMode,
        onDismissMessage = vm::dismissLinuxMessage,
        onStorageChanged = vm::refreshStorage,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun ExtensionsRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val servers by vm.mcpServers.collectAsStateWithLifecycle()
    val skills by vm.skills.collectAsStateWithLifecycle()
    val plugins by vm.plugins.collectAsStateWithLifecycle()
    val busy by vm.mcpBusy.collectAsStateWithLifecycle()
    val message by vm.extensionMessage.collectAsStateWithLifecycle()
    val scheduledTaskSkillCounts = remember(tasks) {
        tasks.asSequence()
            .mapNotNull { it.skillId?.takeIf { id -> id.isNotBlank() } }
            .groupingBy { it }
            .eachCount()
    }
    ExtensionsScreen(
        mcpServers = servers,
        skills = skills,
        plugins = plugins,
        busy = busy,
        message = message,
        scheduledTaskSkillCounts = scheduledTaskSkillCounts,
        activeProviderId = state.providerId,
        preferredReadUrlAdapter = state.preferredReadUrlAdapter,
        onSaveServer = vm::saveMcpServer,
        onDeleteServer = vm::deleteMcpServer,
        onSetServerEnabled = vm::setMcpServerEnabled,
        onRefreshServer = vm::refreshMcpServer,
        onImportSkill = vm::importSkill,
        onSaveSkill = vm::saveSkill,
        onSetSkillEnabled = vm::setSkillEnabled,
        onDuplicateSkill = vm::duplicateSkill,
        onDeleteSkill = vm::deleteSkill,
        onInstallPlugin = vm::installPlugin,
        onInstallBundledPlugin = vm::installBundledPlugin,
        onSetPluginEnabled = vm::setPluginEnabled,
        onTrustPlugin = vm::trustPlugin,
        onDeletePlugin = vm::deletePlugin,
        onOpenPluginDetail = { id -> navController.navigate("plugin_detail/${android.net.Uri.encode(id)}") },
        onOpenPluginUi = { id -> navController.navigate("plugin_ui/${android.net.Uri.encode(id)}") },
        onNotifyNoPluginUi = vm::notifyNoPluginUi,
        onImportExternalPackage = vm::importExternalPlugin,
        onDismissMessage = vm::dismissExtensionMessage,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun PluginDetailRoute(
    navController: NavHostController,
    entry: NavBackStackEntry
) {
    val vm: SettingsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val plugins by vm.plugins.collectAsStateWithLifecycle()
    val message by vm.extensionMessage.collectAsStateWithLifecycle()
    val pluginId = entry.arguments?.getString("pluginId").orEmpty()
    val plugin = plugins.firstOrNull { it.manifest.id == pluginId }
    PluginDetailScreen(
        plugin = plugin,
        activeProviderId = state.providerId,
        preferredReadUrlAdapter = state.preferredReadUrlAdapter,
        message = message,
        onDismissMessage = vm::dismissExtensionMessage,
        onSetEnabled = vm::setPluginEnabled,
        onTrust = vm::trustPlugin,
        onRevokeTrust = vm::revokePluginTrust,
        onUpdateDeclarative = vm::updateDeclarativePlugin,
        onOpenPluginUi = { id -> navController.navigate("plugin_ui/${android.net.Uri.encode(id)}") },
        onOpenProviderDetail = { providerId ->
            navController.navigate("provider_config?providerId=${android.net.Uri.encode(providerId)}")
        },
        onDelete = { id ->
            vm.deletePlugin(id)
            navController.popBackStackOrChat()
        },
        onListFiles = vm::listPluginFiles,
        onReadFile = vm::readPluginTextFile,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun PluginUiRoute(
    navController: NavHostController,
    entry: NavBackStackEntry
) {
    val vm: SettingsViewModel = viewModel()
    val plugins by vm.plugins.collectAsStateWithLifecycle()
    val screen by vm.pluginUi.collectAsStateWithLifecycle()
    val pluginId = entry.arguments?.getString("pluginId").orEmpty()
    LaunchedEffect(pluginId) { vm.openPluginUi(pluginId) }
    androidx.compose.runtime.DisposableEffect(pluginId) {
        onDispose { vm.closePluginUi() }
    }
    val installed = plugins.firstOrNull { it.manifest.id == pluginId }
    PluginUiView(
        pluginName = installed?.manifest?.name ?: stringResource(R.string.ext_tab_plugins),
        screen = screen,
        // 声明式插件没有 dex（dir 为空串），传 null 免得多做一次无谓的文件 IO
        pluginDir = installed?.dir?.takeIf { it.isNotBlank() },
        onAction = { action, values -> vm.runPluginUiAction(pluginId, action, values) },
        onBack = {
            vm.closePluginUi()
            navController.popBackStackOrChat()
        }
    )
}

@Composable
private fun ScheduledTasksRoute(
    navController: NavHostController
) {
    val vm: SettingsViewModel = viewModel()
    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val taskRuns by vm.taskRuns.collectAsStateWithLifecycle()
    val personas by vm.personas.collectAsStateWithLifecycle()
    val skills by vm.skills.collectAsStateWithLifecycle()
    ScheduledTasksScreen(
    tasks = tasks,
    runs = taskRuns,
    personas = personas,
    skills = skills,
    onSave = vm::saveTask,
    onDelete = vm::deleteTask,
    onToggle = vm::setTaskEnabled,
    onRunNow = vm::runTaskNow,
    onClearHistory = vm::clearTaskHistory,
    onBack = { navController.popBackStackOrChat() }
    )
}
