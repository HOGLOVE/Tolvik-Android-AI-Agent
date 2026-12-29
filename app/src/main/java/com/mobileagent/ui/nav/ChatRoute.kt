package com.mobileagent.ui.nav

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.mobileagent.MainActivity
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.model.availableModels
import com.mobileagent.share.SharePayload
import com.mobileagent.ui.chat.ChatActions
import com.mobileagent.ui.chat.ChatScreen
import com.mobileagent.ui.chat.ChatViewModel
import com.mobileagent.ui.panels.AssistantPickerSheet
import com.mobileagent.ui.panels.ModelPickerSheet
import com.mobileagent.ui.panels.ThinkingPickerSheet
import com.mobileagent.ui.panels.WorkspacePickerSheet
import com.mobileagent.model.ThemeSettings
import com.mobileagent.ui.workspace.WorkspaceViewModel
import kotlinx.coroutines.flow.StateFlow

/**
 * 对话首页路由。
 *
 * 原先整块写在 `AppRoot` 的 `NavHost` 里（约 200 行），与另外 28 个路由挤在同一个
 * 887 行的 Composable 中。抽出来只为拆文件，行为与顺序完全不变。
 *
 * [sharedVmOwner] 必须由调用方在 `NavHost` **之外**解析（宿主 Activity）：
 * navigation-compose 2.8.5 在组合之后的副作用里才 setGraph，首帧
 * `getBackStackEntry(graph.id)` 必抛 IllegalArgumentException（crash.txt 实证）。
 */
@Composable
internal fun ChatRoute(
    navController: NavHostController,
    theme: ThemeSettings,
    sharedVmOwner: ViewModelStoreOwner,
    share: SharePayload?,
    command: String?,
    onConsumeShare: () -> Unit,
    onConsumeCommand: () -> Unit,
    /** 运行中通知带来的待打开会话 id（1.21.8 / O3）。 */
    pendingOpenSession: StateFlow<Long?>,
    onConsumeOpenSession: () -> Unit
) {
    // ChatViewModel 用宿主 Activity 作 owner（见上方注释）：
    // ① 不能用 navController.getBackStackEntry(graph.id)——navigation 2.8.5 在组合
    //    之后的副作用里才 setGraph，首帧 backQueue 为空，必抛 IllegalArgumentException
    //    （crash.txt 实证：No destination with ID 0 … current destination is null）；
    // ② 也不能用路由自己的 NavBackStackEntry（默认 viewModel()），否则 search 路由
    //    会拿到另一个实例，openSessionAt 切不了会话、也定位不了高亮。
    // sharedVmOwner 在 AppRoot 顶层解析（宿主 Activity，Context 兜底），恒非空。
    val context = LocalContext.current
    // 分享/收藏文案在 Composable 作用域取值：lambda 里不能调 stringResource
    val shareChooserTitle = stringResource(R.string.nav_share_chooser)
    val scope = rememberCoroutineScope()
    val vm: ChatViewModel = viewModel(viewModelStoreOwner = sharedVmOwner)
    val workspaceVm: WorkspaceViewModel = viewModel()
    val workspaceFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri -> uri?.let { workspaceVm.pickWorkspace(it) } }
    val state by vm.state.collectAsStateWithLifecycle()
    val hasEarlier by vm.hasEarlier.collectAsStateWithLifecycle()
    val totalMessages by vm.totalMessages.collectAsStateWithLifecycle()
    val scrollToMessageId by vm.scrollToMessageId.collectAsStateWithLifecycle()

    var showThinkingPicker by remember { mutableStateOf(false) }
    var showWorkspacePicker by remember { mutableStateOf(false) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showAssistantPicker by remember { mutableStateOf(false) }
    // 图像模型候选与会话/全局模型选择浮层同源（availableModels），不新增取数。
    // 流式输出时 state 每帧都变，用 settings 作记忆键，避免每个 token 重算一遍候选表。
    val imageModelOptions = remember(state.settings) { availableModels(state.settings) }
    /** 待确认落点的分享内容（当前会话已有历史时弹出二选一）。 */
    var shareChoice by remember { mutableStateOf<SharePayload?>(null) }

    val chatActions = remember(vm, navController, context, shareChooserTitle, scope) {
        ChatActions(
            onInputChange = vm::onInputChange,
            onSend = vm::send,
            onStop = vm::stop,
            onAttach = vm::addAttachments,
            onRemoveAttachment = vm::removePendingAttachment,
            onTranscribeVoice = vm::transcribeVoice,
            onClearQuote = vm::clearQuote,
            onQuoteLastReply = { vm.quoteLastReply() },
            onRemoveQueued = vm::removeQueued,
            onClearQueue = vm::clearQueue,
            onInsertPrompt = { body -> vm.insertPrompt(body) },
            onManagePrompts = { navController.navigate("quickprompts") },
            onNewSession = vm::newSession,
            onSelectSession = vm::selectSession,
            onDeleteSession = vm::deleteSession,
            onContinueWithContext = vm::continueFromInterrupted,
            onResumeInterrupted = vm::resumeInterrupted,
            onToggleSidebar = vm::toggleSidebar,
            onDismissError = vm::dismissError,
            onOpenSettings = { navController.navigate("settings") },
            onOpenAssistant = { showAssistantPicker = true },
            onOpenTerminal = { navController.navigate("terminal") },
            onOpenTokenStats = { navController.navigate("token_stats") },
            onOpenFavorites = { navController.navigate("favorites") },
            onOpenSearch = { navController.navigate("search") },
            onCompareBranch = { id -> navController.navigate("branch_diff/$id") },
            onRegenerateTitle = { id, overwrite -> vm.regenerateSessionTitle(id, overwrite) },
            onLoadEarlier = vm::loadEarlier,
            onScrolledToMessage = vm::onScrolledToMessage,
            onCopyMessage = vm::copyMessage,
            onDeleteMessage = vm::deleteMessage,
            onRegenerate = vm::regenerate,
            onResolveConfirmation = vm::resolveConfirmation,
            onSpeakMessage = { vm.speak(it.content) },
            onEditMessage = vm::editMessage,
            onShareMessage = { message ->
                shareTextOrFileAsync(
                    scope = scope,
                    context = context,
                    mimeType = "text/plain",
                    fileName = "tolvik-message.txt",
                    subject = "",
                    chooserTitle = shareChooserTitle,
                    content = message.content
                )
            },
            onBranchMessage = vm::branchFrom,
            onFavoriteMessage = { message ->
                vm.addFavorite(message)
                Toast.makeText(context, context.getString(R.string.mp_badge_favorite), Toast.LENGTH_SHORT).show()
            },
            onWebViewMessage = { message ->
                ServiceLocator.from(context).pendingMessageHtml = message.content
                navController.navigate("message_web")
            },
            onQuoteMessage = { message -> vm.quoteMessage(message) },
            onOpenWorkspacePicker = { showWorkspacePicker = true },
            onOpenModelPicker = { showModelPicker = true },
            onToggleSearch = vm::toggleSearchMode,
            onToolTransportPreferenceChange = vm::setToolTransportPreference,
            onOpenThinkingPicker = { showThinkingPicker = true },
            onPerfModeChange = vm::setPerfMode,
            onSetImageModel = vm::setImageModel,
            onClearImageModelOverride = vm::clearImageModelOverride,
            onSetVideoModel = vm::setVideoModel,
            onClearVideoModelOverride = vm::clearVideoModelOverride,
            onKillSubAgent = vm::killSubAgent,
            onRetryLowerThinking = vm::retryLowerThinking
        )
    }

    ChatScreen(
        state = state,
        theme = theme,
        hasEarlier = hasEarlier,
        totalMessages = totalMessages,
        scrollToMessageId = scrollToMessageId,
        imageModelOptions = imageModelOptions,
        actions = chatActions
    )

    LaunchedEffect(share, state.sessionId) {
        val payload = share ?: return@LaunchedEffect
        // 等当前会话首帧初始化完成再判断是否有历史，避免冷启动短暂空列表误绕过确认框。
        if (state.sessionId == null) return@LaunchedEffect
        if (state.messages.isEmpty()) {
            // 当前会话还是空的：统一走 consumeShare 保证先建会话再填输入与附件，避免异步抢跑。
            vm.consumeShare(payload, intoCurrent = false)
            onConsumeShare()
        } else {
            // 当前会话已有历史：让用户选，别静默把分享内容塞进无关的会话里
            shareChoice = payload
        }
    }

    LaunchedEffect(command) {
        if (command == MainActivity.ACTION_NEW_CHAT) {
            vm.newSession()
            onConsumeCommand()
        }
    }

    // 运行中通知点进来（1.21.8 / O3）：切到通知所属会话，再消费掉 id。
    // 与上方 command 分开两个 effect：一个是「新建会话」，一个是「打开指定会话」，
    // 合在一起时两个值同时非空会互相打断（newSession 后又被切回去）。
    val openSessionId by pendingOpenSession.collectAsStateWithLifecycle()
    LaunchedEffect(openSessionId) {
        val id = openSessionId ?: return@LaunchedEffect
        vm.selectUserSessionIfExists(id)
        onConsumeOpenSession()
    }

    // 分享内容落点二选一：当前会话已有历史时才弹
    shareChoice?.let { payload ->
        AppAlertDialog(
            onDismissRequest = { shareChoice = null; onConsumeShare() },
            title = { Text(stringResource(R.string.taskctx_share_title)) },
            text = {
                Text(
                    stringResource(R.string.taskctx_share_current_desc) + "\n\n" +
                        stringResource(R.string.taskctx_share_new_desc)
                )
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        shareChoice = null
                        vm.consumeShare(payload, intoCurrent = true)
                        onConsumeShare()
                    }
                ) { Text(stringResource(R.string.taskctx_share_current)) }
            },
            dismissButton = {
                AppDialogDismissButton(
                    onClick = {
                        shareChoice = null
                        vm.consumeShare(payload, intoCurrent = false)
                        onConsumeShare()
                    }
                ) { Text(stringResource(R.string.taskctx_share_new)) }
            }
        )
    }

    if (showWorkspacePicker) {
        WorkspacePickerSheet(
            localWorkspaces = state.settings.localWorkspaces,
            workspaces = state.settings.workspaces,
            activeUri = state.settings.activeWorkspaceUri,
            activeLocalId = state.settings.activeLocalWorkspaceId,
            onSelect = {
                vm.activateWorkspace(it)
                showWorkspacePicker = false
            },
            onAddLocal = { name -> workspaceVm.addLocalWorkspace(name) },
            onAddExternal = {
                showWorkspacePicker = false
                workspaceFolderLauncher.launch(null)
            },
            onBrowse = {
                showWorkspacePicker = false
                navController.navigate("workspace")
            },
            onManage = {
                showWorkspacePicker = false
                navController.navigate("workspace_list")
            },
            onDismiss = { showWorkspacePicker = false }
        )
    }

    if (showAssistantPicker) {
        AssistantPickerSheet(
            personas = state.personas,
            activeId = state.settings.activePersonaId,
            onSelect = {
                vm.setActivePersona(it)
                showAssistantPicker = false
            },
            onManage = {
                showAssistantPicker = false
                navController.navigate("ai_assistant")
            },
            onDismiss = { showAssistantPicker = false }
        )
    }

    if (showModelPicker) {
        ModelPickerSheet(
            currentModel = state.effectiveSettings.model,
            options = imageModelOptions,
            favoriteModels = state.settings.favoriteModels,
            onToggleFavorite = vm::toggleFavoriteModel,
            currentProviderId = state.effectiveSettings.providerId,
            // 只有本会话确实覆盖过模型时才显示「跟随全局」；否则它是一行永远选不中的噪音。
            allowDefault = state.sessionOverride.model != null,
            defaultLabel = stringResource(
                R.string.composer_follow_global,
                state.settings.model.ifBlank { stringResource(R.string.model_picker_title) }
            ),
            onSelect = { option ->
                if (option.model.isBlank()) {
                    vm.clearModelOverride()
                } else {
                    vm.chooseModel(option.providerId, option.model)
                }
                showModelPicker = false
            },
            onManage = {
                showModelPicker = false
                navController.navigate("provider_list")
            },
            onDismiss = { showModelPicker = false }
        )
    }

    if (showThinkingPicker) {
        ThinkingPickerSheet(
            current = state.effectiveSettings.thinkingLevel,
            overrideActive = state.sessionOverride.thinkingLevel != null,
            globalLabel = stringResource(
                R.string.composer_follow_global,
                stringResource(state.settings.thinkingLevel.labelRes)
            ),
            onUseGlobal = vm::clearThinkingOverride,
            onSelect = {
                vm.setThinkingLevel(it)
                showThinkingPicker = false
            },
            onDismiss = { showThinkingPicker = false }
        )
    }
}
