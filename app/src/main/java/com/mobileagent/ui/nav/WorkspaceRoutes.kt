package com.mobileagent.ui.nav

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.mobileagent.ServiceLocator
import com.mobileagent.model.availableModels
import com.mobileagent.ui.chat.BranchDiffScreen
import com.mobileagent.ui.chat.ChatViewModel
import com.mobileagent.ui.chat.SearchScreen
import com.mobileagent.ui.common.MessageWebScreen
import com.mobileagent.ui.terminal.TerminalScreen
import com.mobileagent.ui.terminal.TerminalViewModel
import com.mobileagent.ui.workspace.SnapshotHistoryScreen
import com.mobileagent.ui.workspace.WorkspaceListScreen
import com.mobileagent.ui.workspace.WorkspaceScreen
import com.mobileagent.ui.workspace.WorkspaceViewModel
import kotlinx.coroutines.launch
import androidx.navigation.NavBackStackEntry

/**
 * 搜索、终端与工作区类路由（6 条）。
 *
 * 从 `AppRoutes.kt` 的单一 628 行 `appRoutes` 按域拆出，路由路径、参数、
 * ViewModel owner 与副作用顺序均未改动。
 */
internal fun NavGraphBuilder.workspaceRoutes(
    navController: NavHostController,
    sharedVmOwner: ViewModelStoreOwner
) {
    composable("search") {
        SearchRoute(
            navController = navController,
            sharedVmOwner = sharedVmOwner,
        )
    }

    composable("branch_diff/{sessionId}") { entry ->
        BranchDiffRoute(
            navController = navController,
            sharedVmOwner = sharedVmOwner,
            entry = entry,
        )
    }

    composable("message_web") {
        MessageWebRoute(
            navController = navController,
        )
    }

    composable("terminal") {
        TerminalRoute(
            navController = navController,
        )
    }

    composable("workspace_list") {
        WorkspaceListRoute(
            navController = navController,
        )
    }

    composable(
        route = "workspace?binding={binding}",
        arguments = listOf(
            androidx.navigation.navArgument("binding") {
                type = androidx.navigation.NavType.StringType
                nullable = true
                defaultValue = null
            }
        )
    ) { backStackEntry ->
        val binding = backStackEntry.arguments?.getString("binding")
        WorkspaceRoute(
            navController = navController,
            initialBinding = binding,
        )
    }

    composable(
        route = "workspace_history?binding={binding}",
        arguments = listOf(
            androidx.navigation.navArgument("binding") {
                type = androidx.navigation.NavType.StringType
                nullable = true
                defaultValue = null
            }
        )
    ) { backStackEntry ->
        val binding = backStackEntry.arguments?.getString("binding")
        WorkspaceHistoryRoute(
            navController = navController,
            initialBinding = binding,
        )
    }
}

@Composable
private fun SearchRoute(
    navController: NavHostController,
    sharedVmOwner: ViewModelStoreOwner
) {
    // 必须复用 chat 那份 ChatViewModel：按 NavBackStackEntry 取会拿到另一个实例，
    // 于是 openSessionAt 只改了搜索页自己那份，聊天页既不会切会话也不会定位/高亮。
    // 也不能写 getBackStackEntry("chat")：chat 不在回退栈时（冷启动 / 深链直达搜索）
    // 会抛 IllegalArgumentException「No destination with route chat is on the … back stack」。
    // 更不能用 getBackStackEntry(graph.id)：首帧 backQueue 为空，照样抛（见 chat 处注释）。
    // 统一用宿主 Activity 作 owner，三个路由取到的是同一份实例。
    val vm: ChatViewModel = viewModel(viewModelStoreOwner = sharedVmOwner)
    val query by vm.searchQuery.collectAsStateWithLifecycle()
    val results by vm.searchResults.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val titles = state.sessions.associate { it.id to it.title }
    SearchScreen(
        query = query,
        results = results,
        sessionTitles = titles,
        onQueryChange = vm::onSearchQueryChange,
        onOpenSession = { message ->
            vm.openSessionAt(message.sessionId, message.id, message.createdAt)
            vm.clearSearch()
            navController.popBackStackOrChat()
        },
        onBack = {
            vm.clearSearch()
            navController.popBackStackOrChat()
        }
    )
}

@Composable
private fun BranchDiffRoute(
    navController: NavHostController,
    sharedVmOwner: ViewModelStoreOwner,
    entry: NavBackStackEntry
) {
    val vm: ChatViewModel = viewModel(viewModelStoreOwner = sharedVmOwner)
    val diff by vm.branchDiff.collectAsStateWithLifecycle()
    val sessionId = entry.arguments?.getString("sessionId")?.toLongOrNull()
    LaunchedEffect(sessionId) { sessionId?.let { vm.loadBranchDiff(it) } }
    BranchDiffScreen(
        state = diff,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun MessageWebRoute(
    navController: NavHostController
) {
    val context = LocalContext.current
    val initial = remember { ServiceLocator.from(context).pendingMessageHtml }
    val contentState = remember { androidx.compose.runtime.mutableStateOf(initial.orEmpty()) }
    LaunchedEffect(initial) {
        val cacheFile = java.io.File(context.cacheDir, "pending_message_web.html")
        if (!initial.isNullOrEmpty()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { cacheFile.writeText(initial) }
            }
        } else {
            val restored = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { if (cacheFile.isFile) cacheFile.readText() else "" }.getOrDefault("")
            }
            if (restored.isNotEmpty()) contentState.value = restored
        }
    }
    MessageWebScreen(
        content = contentState.value,
        onBack = {
            ServiceLocator.from(context).pendingMessageHtml = null
            runCatching { java.io.File(context.cacheDir, "pending_message_web.html").delete() }
            navController.popBackStackOrChat()
        }
    )
}

@Composable
private fun TerminalRoute(
    navController: NavHostController
) {
    val vm: TerminalViewModel = viewModel()
    val sessions by vm.allSessions.collectAsStateWithLifecycle()
    val activeId by vm.activeId.collectAsStateWithLifecycle()
    val active by vm.activeUi.collectAsStateWithLifecycle()
    val input by vm.input.collectAsStateWithLifecycle()
    val fontScale by vm.fontScale.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    var linuxReady by remember { androidx.compose.runtime.mutableStateOf(false) }
    var ptyReady by remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(sessions.size) {
        val (lr, pr) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            vm.linuxReady() to vm.ptyReady()
        }
        linuxReady = lr
        ptyReady = pr
    }
    TerminalScreen(
        sessions = sessions,
        activeId = activeId,
        active = active,
        linuxReady = linuxReady,
        ptyReady = ptyReady,
        input = input,
        fontScale = fontScale,
        message = message,
        onInputChange = vm::onInputChange,
        onSubmit = vm::submit,
        onHistoryStep = vm::historyStep,
        onSelectSession = vm::selectSession,
        onNewSession = vm::newSession,
        onCloseSession = vm::closeSession,
        onInterrupt = vm::interrupt,
        onClear = vm::clear,
        onCopyAll = vm::activeText,
        onCycleFontScale = vm::cycleFontScale,
        onShowMessage = vm::showMessage,
        onDismissMessage = vm::dismissMessage,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun WorkspaceListRoute(
    navController: NavHostController
) {
    val vm: WorkspaceViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    WorkspaceListScreen(
        workspaces = state.workspaces,
        activeUri = state.activeUri,
        activeLocalId = state.activeLocalId,
        message = state.message,
        onOpenLocal = { id ->
            val binding = com.mobileagent.data.workspace.canonicalWorkspaceBinding(
                com.mobileagent.data.workspace.LOCAL_WORKSPACE_BINDING_PREFIX + id
            )
            navController.navigate("workspace?binding=${android.net.Uri.encode(binding)}")
        },
        onOpenExternal = { uri ->
            navController.navigate("workspace?binding=${android.net.Uri.encode(uri)}")
        },
        onActivateLocal = vm::activateLocalWorkspace,
        onActivateExternal = vm::activateWorkspace,
        onAddLocal = vm::addLocalWorkspace,
        onAddExternal = vm::pickWorkspace,
        onRenameLocal = vm::renameLocalWorkspace,
        onDeleteLocal = vm::deleteLocalWorkspace,
        onRemoveExternal = vm::removeWorkspace,
        onDismissMessage = vm::dismissMessage,
        onBack = { navController.popBackStackOrChat() }
    )
}

@Composable
private fun WorkspaceRoute(
    navController: NavHostController,
    initialBinding: String? = null
) {
    val vm: WorkspaceViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(initialBinding) {
        vm.openWorkspace(initialBinding)
    }
    WorkspaceScreen(
        state = state,
        onOpenDir = vm::openDir,
        onOpenFile = vm::openFile,
        onSave = vm::saveFile,
        onNewFile = vm::newFile,
        onDelete = vm::delete,
        onNavigateUp = vm::navigateUp,
        onContentChange = vm::onContentChange,
        onDismissMessage = vm::dismissMessage,
        onBack = { navController.popBackStackOrChat() },
        onPickWorkspace = vm::pickWorkspace,
        onActivateWorkspace = vm::browseExternalWorkspace,
        onActivateLocalWorkspace = vm::browseLocalWorkspace,
        onRemoveWorkspace = vm::removeWorkspace,
        onClosePreview = vm::closePreview,
        onOpenHistory = {
            val currentBinding = com.mobileagent.ui.workspace.activeWorkspaceBinding(
                state.browsingUri,
                state.browsingLocalId
            )
            navController.navigate("workspace_history?binding=${android.net.Uri.encode(currentBinding)}")
        }
    )
}

@Composable
private fun WorkspaceHistoryRoute(
    navController: NavHostController,
    initialBinding: String? = null
) {
    val vm: WorkspaceViewModel = viewModel()
    val entries by vm.snapshots.collectAsStateWithLifecycle()
    val message by vm.snapshotMessage.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    // 进页面时同步正在浏览的工作区并从磁盘刷新快照，避免浏览非激活工作区时无法回滚该工作区快照
    LaunchedEffect(initialBinding) {
        vm.openWorkspace(initialBinding)
        vm.refreshSnapshots()
    }
    SnapshotHistoryScreen(
        entries = entries,
        activeWorkspaceName = state.locationName,
        message = message,
        onRollback = vm::rollbackSnapshot,
        onClear = vm::clearSnapshots,
        onBack = { navController.popBackStackOrChat() }
    )
}
