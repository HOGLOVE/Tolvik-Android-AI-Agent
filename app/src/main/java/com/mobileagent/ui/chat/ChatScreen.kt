package com.mobileagent.ui.chat

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import com.mobileagent.ui.panels.AppBottomSheet
import com.mobileagent.ui.panels.AppDialogHeader
import com.mobileagent.ui.panels.AppDialogPrimaryButton
import com.mobileagent.ui.panels.AppDialogSecondaryButton
import com.mobileagent.ui.panels.AppDialogTone
import com.mobileagent.ui.panels.AppPermissionDialog

import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.MutableIntState
import androidx.core.content.ContextCompat
import com.mobileagent.R
import com.mobileagent.agent.SubAgentState
import com.mobileagent.agent.ToolDecision
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.SttEngine
import com.mobileagent.model.ToolTransportPreference
import com.mobileagent.net.decodeWireToolCalls
import com.mobileagent.ui.chat.components.AssistantRound
import com.mobileagent.ui.chat.components.AssistantRunBubble
import com.mobileagent.ui.chat.components.Composer
import com.mobileagent.ui.chat.components.ComposerActions
import com.mobileagent.ui.chat.components.EmptyHint
import com.mobileagent.ui.chat.components.ErrorBanner
import com.mobileagent.ui.chat.components.MessageBubble
import com.mobileagent.ui.chat.components.RunningIndicator
import com.mobileagent.ui.chat.components.ScrollToBottomButton
import com.mobileagent.ui.chat.components.SessionSidebarContent
import com.mobileagent.ui.chat.components.SubAgentLiveCard
import com.mobileagent.ui.chat.components.TeamLiveCard
import com.mobileagent.ui.panels.PromptPickerSheet
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.model.ThemeSettings
import com.mobileagent.voice.SpeechInput
import com.mobileagent.voice.VoiceRecorder
import com.mobileagent.voice.appendVoiceText
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import com.mobileagent.ui.common.ResponsiveContentFrame
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import com.mobileagent.ui.common.fadingTopEdge
import com.mobileagent.ui.common.ResponsiveLayout
import com.mobileagent.ui.theme.LocalSmoothStream

/**
 * 对话主页的所有动作回调收拢到单一不可变对象，避免 50+ 参数平铺在 `ChatScreen` 签名上，
 * 同时配合 Compose `@Immutable` 与调用侧 `remember` 避免流式输出期间每帧重建回调对象。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ChatUiState,
    theme: ThemeSettings,
    hasEarlier: Boolean,
    totalMessages: Int,
    scrollToMessageId: Long?,
    /** 会话级图像模型候选（P2②；与模型选择浮层同源，不额外取数）。 */
    imageModelOptions: List<com.mobileagent.model.ModelOption> = emptyList(),
    actions: ChatActions
) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    // 仅作为一次性事件信号；会话切换时重置，避免旧会话的触摸事件影响新会话。
    val outsideComposerInteraction = remember(state.sessionId) { mutableIntStateOf(0) }
    val windowWidthDp = LocalConfiguration.current.screenWidthDp
    val drawerWidth = ResponsiveLayout.drawerWidthDp(windowWidthDp).dp
    val isExpandedWindow = ResponsiveLayout.isExpandedWindow(windowWidthDp)
    LaunchedEffect(isExpandedWindow) {
        // 窗口在抽屉打开时扩展，切回常驻侧栏后不保留一个隐藏的模态打开状态。
        if (isExpandedWindow && drawerState.isOpen) drawerState.close()
    }
    // 「＋」→ 提示词：面板显隐（UX Batch 2.3）
    var showPromptPicker by remember { mutableStateOf(false) }
    var showTopBarMenu by remember { mutableStateOf(false) }
    val assistantName = state.personas
        .firstOrNull { it.id == state.settings.activePersonaId }
        ?.name
        ?: stringResource(R.string.assistant_picker_default)
    val internalWorkspaceName = stringResource(R.string.workspace_picker_internal)
    val activeWorkspaceName = state.lockedWorkspaceName ?: when {
        state.settings.activeWorkspaceUri.isNotBlank() -> state.settings.workspaces
            .firstOrNull { it.uri == state.settings.activeWorkspaceUri }
            ?.name
            ?: internalWorkspaceName
        state.settings.activeLocalWorkspaceId.isNotBlank() -> state.settings.localWorkspaces
            .firstOrNull { it.id == state.settings.activeLocalWorkspaceId }
            ?.name
            ?: internalWorkspaceName
        else -> internalWorkspaceName
    }

    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris -> if (uris.isNotEmpty()) actions.onAttach(uris) }
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) actions.onAttach(uris) }

    val context = LocalContext.current
    val speechInput = remember { SpeechInput(context) }
    val recorder = remember { VoiceRecorder(context) }
    DisposableEffect(Unit) {
        onDispose {
            speechInput.destroy()
            recorder.release()
        }
    }
    val latestInput by rememberUpdatedState(state.input)
    // 系统识别的结果回调同样异步：用实时会话 id 判断结果归属，避免切会话后写进别的输入框。
    val latestSessionId by rememberUpdatedState(state.sessionId)
    // 用 lifecycle 版：退到后台后不再收集语音状态（后台重组纯属浪费，
    // 且语音识别本身在后台已被系统暂停，收集到的都是陈旧值）
    val listening by speechInput.listening.collectAsStateWithLifecycle()
    val speechPartial by speechInput.partial.collectAsStateWithLifecycle()
    val speechError by speechInput.error.collectAsStateWithLifecycle()
    // 不能用 rememberSaveable：VoiceRecorder 是 remember 的，Activity 因深色模式/语言/字号变化重建
    // 或进程被回收后，录音器已被释放，而「录音中」若被存下来恢复，界面会卡在录音态（1.23.14）。
    var recording by remember { mutableStateOf(false) }
    // 录音起始时刻（elapsedRealtime）：用于区分「刚触发长按即松手」的瞬时录音与真实录音失败。
    var recordingStartedAt by remember { mutableLongStateOf(0L) }
    var recordingOriginSessionId by remember { mutableStateOf<Long?>(null) }
    // 主按钮长按语音的「仍按住」标记：松手或退后台即复位，不用 saveable（重建后手指必然已抬起）。
    var voicePressHeld by remember { mutableStateOf(false) }
    // 本次权限请求来自长按主按钮（true）还是「＋」面板点击（false）；授权回调据此决定是否自动开始。
    // 必须跨配置重建保留：旋转后若丢成 false 会把长按请求当成点击入口，授权后无人按住也自动开录。
    var voicePermissionFromPress by rememberSaveable { mutableStateOf(false) }
    var voiceError by rememberSaveable { mutableStateOf<String?>(null) }
    var recordPermission by rememberSaveable {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val sttEngine = state.settings.voiceSttEngine
    var editingMessageId by rememberSaveable { mutableStateOf<Long?>(null) }
    val editingMessage = remember(editingMessageId, state.messages) {
        editingMessageId?.let { id -> state.messages.firstOrNull { it.id == id } }
    }
    val voiceRecordFailed = stringResource(R.string.chat_voice_record_failed)
    val voicePermissionNeeded = stringResource(R.string.chat_voice_permission_needed)
    val voiceStoppedInBackground = stringResource(R.string.chat_voice_stopped_background)
    val voiceResultDiscarded = stringResource(R.string.chat_voice_result_discarded)

    // 切换语音引擎后，上一引擎留下的错误文案不再适用。
    LaunchedEffect(sttEngine) { voiceError = null }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        recordPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    // 退到后台就取消录音（1.23.14）：MediaRecorder 不会随 Activity 进后台自动停，麦克风会一直被占着；
    // Android 11+ 后台里采到的也只是静音，转写出来是空的。丢弃而不是转写，避免后台里把一段空录音上传。
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        voicePressHeld = false
        if (recording) {
            recording = false
            recordingStartedAt = 0L
            recordingOriginSessionId = null
            recorder.stop()?.let { runCatching { it.delete() } }
            voiceError = voiceStoppedInBackground
        }
    }

    fun startVoice() {
        voiceError = null
        // 清掉上一次系统识别的残留错误：换引擎或重新开始后它不再是当前状态。
        speechInput.clearError()
        when (sttEngine) {
            SttEngine.SYSTEM -> {
                val originSessionId = latestSessionId
                speechInput.start { text ->
                    // 系统识别是异步回调：等待结果期间切走会话时丢弃，不能写进新会话输入框。
                    if (shouldApplyVoiceResult(originSessionId, latestSessionId)) {
                        actions.onInputChange(appendVoiceText(latestInput, text))
                    } else {
                        voiceError = voiceResultDiscarded
                    }
                }
            }

            SttEngine.MODEL -> {
                val failure = recorder.start()
                if (failure == null) {
                    recording = true
                    recordingStartedAt = SystemClock.elapsedRealtime()
                    recordingOriginSessionId = latestSessionId
                } else {
                    voiceError = failure
                }
            }
        }
    }

    fun stopVoice() {
        when (sttEngine) {
            SttEngine.SYSTEM -> speechInput.stop()

            SttEngine.MODEL -> {
                recording = false
                val startedAt = recordingStartedAt
                val originSid = recordingOriginSessionId
                recordingStartedAt = 0L
                recordingOriginSessionId = null
                val file = recorder.stop()
                if (file != null) {
                    actions.onTranscribeVoice(file, originSid)
                } else if (SystemClock.elapsedRealtime() - startedAt >= MIN_VOICE_RECORD_MS) {
                    // 极短录音（长按刚触发就松手）没有可用音频帧，属于「几乎没说话」，不弹失败提示。
                    voiceError = voiceRecordFailed
                }
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        recordPermission = granted
        val fromPress = voicePermissionFromPress
        voicePermissionFromPress = false
        if (granted) {
            // 长按入口：只有手指仍按住才开录（系统权限弹窗通常会打断手势，此时需再次长按）。
            if (!fromPress || voicePressHeld) startVoice()
        } else {
            voicePressHeld = false
            voiceError = voicePermissionNeeded
        }
    }

    val voiceActive = if (sttEngine == SttEngine.SYSTEM) listening else recording
    val voiceHint = when {
        voiceActive && sttEngine == SttEngine.SYSTEM ->
            if (speechPartial.isBlank()) {
                stringResource(
                    if (voicePressHeld) R.string.chat_voice_listening_hold else R.string.chat_voice_listening
                )
            } else {
                speechPartial
            }

        voiceActive -> stringResource(
            if (voicePressHeld) R.string.chat_voice_recording_hold else R.string.chat_voice_recording
        )
        state.voiceBusy -> stringResource(R.string.chat_voice_transcribing)
        voiceError != null -> voiceError
        // 系统识别的错误只在系统引擎下展示：切到模型转写后不能继续显示上一引擎的旧报错。
        sttEngine == SttEngine.SYSTEM && speechError != null -> speechError
        else -> null
    }
    // 只有错误态才用 error 色：聆听/录音/转写是正常进行中提示。
    val voiceHintIsError = !voiceActive && !state.voiceBusy &&
        (voiceError != null || (sttEngine == SttEngine.SYSTEM && speechError != null))
    val toggleVoice: () -> Unit = {
        // 读实时状态而非组合期快照：松手/点击可能紧贴状态切换的同一帧。
        val activeNow = if (sttEngine == SttEngine.SYSTEM) listening else recording
        when {
            activeNow -> stopVoice()
            state.voiceBusy -> Unit
            recordPermission -> startVoice()
            else -> {
                voicePermissionFromPress = false
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    // 空闲且输入为空时的主按钮（麦克风）：长按开始、松开结束。转写结果只写入输入框，不自动发送。
    val startVoiceByPress: () -> Unit = {
        val activeNow = if (sttEngine == SttEngine.SYSTEM) listening else recording
        if (!activeNow && !state.voiceBusy) {
            voicePressHeld = true
            if (recordPermission) {
                startVoice()
            } else {
                voicePermissionFromPress = true
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    val stopVoiceByPress: () -> Unit = {
        voicePressHeld = false
        // 不能用组合期的 voiceActive 快照判断：长按刚触发的同帧松手时快照还没变成 true，会漏掉 stop，
        // 结果松手后系统仍在聆听。这里直接按引擎调用幂等的停止入口。
        when (sttEngine) {
            SttEngine.SYSTEM -> speechInput.stop()
            SttEngine.MODEL -> if (recording) stopVoice()
        }
    }

    val composerCanAutoCollapse = state.input.isBlank() &&
        state.pendingAttachments.isEmpty() && state.quoted == null &&
        ChatQueue.visible(state.queuedMessages, state.sessionId).isEmpty() &&
        !voiceActive && !state.voiceBusy && voiceHint == null
    val outsideComposerGestureObserver = Modifier.observeOutsideComposerInteractions(
        enabled = composerCanAutoCollapse,
        interactionSignal = outsideComposerInteraction
    )

    LaunchedEffect(state.sidebarOpen) {
        if (state.sidebarOpen) {
            drawerState.open()
            actions.onToggleSidebar()
        }
    }

    // 工具返回不参与显示；一次提问产生的连续助手消息合并成一个气泡（MessageGrouping）
    val displayItems = remember(state.messages) { MessageGrouping.group(state.messages) }
    val toolMessages = remember(state.messages) { indexToolMessages(state.messages) }
    val toolCallsByMessage = remember(state.toolCalls) { state.toolCalls.groupBy { it.messageId } }
    // 子代理卡片按会话归属过滤：run 列表是全进程一份的，多会话并行时不过滤就会把
    // 会话 B 正在跑的子代理画进会话 A 的聊天流。归属未知（sessionId=null，旧数据/测试直构）
    // 仍照旧显示，避免老卡片凭空消失；当前会话还没确定时也不过滤。
    val currentSessionId = state.sessionId
    val subAgentRuns = remember(state.subAgentRuns, currentSessionId) {
        if (currentSessionId == null) {
            state.subAgentRuns
        } else {
            state.subAgentRuns.filter { it.sessionId == null || it.sessionId == currentSessionId }
        }
    }
    // 列表末项的锚点 id（组内首条消息 id）：追加新消息时它会变，用于区分「前置插入」与「末尾追加」
    val lastItemId = displayItems.lastOrNull()?.anchorId

    // 上一次列表的规模/末条，用于区分「往前插旧消息」与「末尾追加新消息」
    var prevList by remember { mutableStateOf<PrevList?>(null) }
    // 「加载更早」点击时的滚动锚点（首可见项下标 + 偏移）
    var prependAnchor by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var highlightedId by remember { mutableStateOf<Long?>(null) }
    // 选择复制模式：全局只允许一条消息（或一个合并组，取 anchorId）处于选择模式。
    // 退出通道：系统返回键、点击非消息区域、复制完成后自动退出（不再有底部「完成」条）。
    var selectedMessageId by remember { mutableStateOf<Long?>(null) }
    val exitSelection: () -> Unit = remember { { selectedMessageId = null } }
    BackHandler(enabled = selectedMessageId != null) { selectedMessageId = null }

    // 用户主动上滑离开底部后为真：此后新增显示项（AI 还在跑、工具消息陆续进来）不再自动滚底，
    // 否则会把用户从正在看的历史处无情甩到底部。发送新消息 / 点「回到底部」会解除。
    var userPinned by rememberSaveable { mutableStateOf(false) }
    // 程序自己滚动时为真：用于把自动滚底和「用户离开底部」区分开，
    // 否则 animateScrollToItem 会把自己判成「用户上滑」而自我钉住。
    var programmaticScroll by remember { mutableStateOf(false) }
    // 贴底松紧阈值：取 LazyColumn contentPadding 的底部值（Spacing.lg）按 density 换算成 px。
    // 不再写死像素——高密度屏上同一个 px 值对应的 dp 感受完全不同，会让贴底判定失真；
    // 且贴底判定必须与列表实际的底部内边距一致，否则「刚好停在底边」会被误判。
    val bottomSlackPx = with(LocalDensity.current) { Spacing.lg.roundToPx() }
    // 列表里「加载更早」按钮占掉 index 0，displayItems 实际从 1 开始。
    // 之前直接用 displayItems.lastIndex 定位末尾，长会话（hasEarlier=true）下整体少 1 格，
    // 表现为滚不到最后一条。末项下标 = displayItems 末下标 + 头部按钮偏移。
    fun lastDisplayItemIndex(): Int = displayItems.lastIndex + if (hasEarlier) 1 else 0

    // 贴底判定统一走这个助手：把 layoutInfo 折算成「末条可见项距视口底边多少像素」。
    // 流式期间最后一条气泡持续变高，只有像素距离能区分「真在底部」和「最后一屏内上拖」。
    //
    // 取的是「最后一条**消息**项」而不是最后一条可见项：AI 执行期间列表尾部挂着
    // RunningIndicator（无 key、固定小高度），它恒为末条可见项 → 像素距离恒 ≈0 →
    // 守卫在 AI 执行期间恒真（2026-10-19 定位，见 HANDOVER §6.11 根因 C）。
    // 这些尾部项现在都有 key（见 LazyColumn 里的 item(key = …)），按 key 前缀跳过。
    fun distanceFromBottom(): Int {
        val info = listState.layoutInfo
        val visible = info.visibleItemsInfo
        val idx = ChatAutoScroll.lastMessageIndex(visible.map { it.key })
        // 没有可见项 = 空列表，按「贴底」处理（距离 0，恒落在 0..slack 内）
        if (idx < 0) return 0
        val last = visible[idx]
        return ChatAutoScroll.distanceFromBottomPx(
            lastVisibleOffset = last.offset,
            lastVisibleSize = last.size,
            viewportEndOffset = info.viewportEndOffset
        )
    }

    // 「列表最后一项」的下标（含尾部非消息项）：守卫用它判断末条消息是否真的到了末尾。
    // LazyColumn 的总项数 = 加载更早(0/1) + displayItems + subAgentRuns + RunningIndicator(0/1)。
    // 「现在在干什么」全局只留一处：正在跑的那一轮已落成中间轮 = 它所在的执行块内有
    // 「正在执行：xxx」副行，尾部的 RunningIndicator 就退场；只有块还不存在时
    // （首轮中间消息未落库 / 最终回答正在流式输出）才由它兜底。
    val showRunningIndicator = RunFold.showRunningIndicator(
        assistantRunning = state.running,
        lastAssistantIsIntermediate = MessageGrouping
            .activeTrailingAssistant(state.messages)
            ?.let { MessageGrouping.isIntermediate(it) }
    )

    // 尾部非消息项只有「归属未知的兜底卡片」与 running-indicator（1.21.45 起
    // 有归属的子代理卡片搬进气泡，不再是列表项，这里必须同步减掉，
    // 否则末项下标永远大于实际末项 → isAtListEnd 恒 false → 「回到底部」按钮不消失）。
    val orphanCards = remember(subAgentRuns) { subAgentRuns.orphanCards() }
    val orphanCardCount = orphanCards.size

    fun lastListItemIndex(): Int =
        displayItems.lastIndex + (if (hasEarlier) 1 else 0) + orphanCardCount +
            (if (showRunningIndicator) 1 else 0)

    // 「末条消息项是否已抵达列表末尾」：末条**可见**项的下标（跳过尾部非消息项）>= 末项下标。
    fun isAtListEnd(): Boolean {
        val visible = listState.layoutInfo.visibleItemsInfo
        return ChatAutoScroll.isAtListEnd(
            lastVisibleIndex = visible.lastOrNull()?.index ?: -1,
            lastItemIndex = lastListItemIndex()
        )
    }

    // 程序滚动：等这次滚动**真正结束**再放行。
    // 旧写法 try { scrollToItem } finally { flag = false } 的问题是 scrollToItem 的 measure
    // 发生在后续帧，finally 在协程恢复时就把标志清了 → 这次滚动被 snapshotFlow 当成
    // 「用户离开底部」，userPinned 被置真，此后每个 token 都不再跟随（HANDOVER §6.11 根因 A）。
    suspend fun scrollToBottomSuspending() {
        val target = lastDisplayItemIndex()
        if (target < 0) return
        programmaticScroll = true
        try {
            listState.scrollToItem(target)
            while (listState.isScrollInProgress) withFrameNanos { }
        } finally {
            programmaticScroll = false
        }
    }

    // 切换会话时清掉上一个会话的钉住、滚动锚点与编辑弹窗状态（新会话默认回到底）
    LaunchedEffect(state.sessionId) {
        if (state.sessionId != null) userPinned = false
        selectedMessageId = null
        prevList = null
        prependAnchor = null
        editingMessageId = null
    }

    // 用户拖动离开底部 → 钉住；自己滑回底部 → 解除。程序滚动期间不判定（见 programmaticScroll）
    // 判定看「最后一个可见项」而非首项：长列表里用户在最后一屏内拖动时首项不变，
    // 用首项会把「正在拖离底部」误判成贴底，自动滚底就会和手势对抗（2026-10-18 报障）。
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            val visible = info.visibleItemsInfo
            val idx = ChatAutoScroll.lastMessageIndex(visible.map { it.key })
            // 像素距离：以末条**消息**项为准（跳过 RunningIndicator 等尾部常驻项）
            if (idx < 0) null else {
                val last = visible[idx]
                (last.offset + last.size) to info.viewportEndOffset
            }
        }
            .distinctUntilChanged()
            .collect { pair ->
                val (lastEnd, viewportEnd) = pair ?: return@collect
                if (!programmaticScroll && listState.isScrollInProgress) {
                    userPinned = ChatAutoScroll.pinnedAfterUserScroll(
                        distanceFromBottomPx = viewportEnd - lastEnd,
                        programmaticScroll = false,
                        bottomSlackPx = bottomSlackPx
                    )
                }
            }
    }

    LaunchedEffect(displayItems.size, lastItemId, scrollToMessageId) {
        val lastId = lastItemId
        val size = displayItems.size
        val previous = prevList
        prevList = PrevList(lastId, size, hasEarlier)

        if (size == 0) return@LaunchedEffect
        // 搜索跳转等场景由下面的 effect 负责定位，这里不要抢着滚到底
        if (scrollToMessageId != null) return@LaunchedEffect

        val anchor = prependAnchor
        if (anchor != null) {
            prependAnchor = null
            // 前置插入旧消息：把原来的首可见项重新拉回原处（顶部的「加载更早」行出现/消失也要算进去）
            val added = size - (previous?.size ?: size)
            val headerDelta = (if (hasEarlier) 1 else 0) - (if (previous?.hasEarlier == true) 1 else 0)
            programmaticScroll = true
            try {
                listState.scrollToItem((anchor.first + added + headerDelta).coerceAtLeast(0), anchor.second)
                while (listState.isScrollInProgress) withFrameNanos { }
            } finally {
                programmaticScroll = false
            }
            return@LaunchedEffect
        }

        // 没有锚点却发生了前置插入（窗口被其他入口撑大）：保持原位、不要被甩到底部
        if (previous != null &&
            MessageWindow.isPrepend(previous.lastId, previous.size, lastId, size)
        ) {
            return@LaunchedEffect
        }

        // 用户钉住了阅读位置、或此刻已经不在底部（正在翻看/拖动中）：都不抢着滚底。
        // 贴底与否以这一瞬间的实际像素距离为准，userPinned 更新滞后于手势。
        // 另加「末条消息已抵达列表末尾」这条必要条件：只按像素距离会把「程序滚动刚把末条
        // 气泡顶到视口顶部」误判成贴底，下一个 token 又滚一次，用户被反复顶回去
        // （HANDOVER §6.11 根因 A/B）。
        if (!ChatAutoScroll.shouldFollowNewItems(userPinned, prepend = false) ||
            !ChatAutoScroll.isAtBottom(distanceFromBottom(), bottomSlackPx) ||
            !isAtListEnd()
        ) return@LaunchedEffect

        scrollToBottomSuspending()
    }

    LaunchedEffect(scrollToMessageId, displayItems.size) {
        val target = scrollToMessageId ?: return@LaunchedEffect
        // 定位到目标消息所在的显示项（工具消息不参与分组，匹配不上时直接清掉，与合并前一致）
        val index = displayItems.indexOfFirst { it.containsId(target) }
        if (index < 0) {
            // 目标是不参与渲染的消息：无需定位，直接清掉，避免一直压着自动滚底
            if (state.messages.any { it.id == target }) actions.onScrolledToMessage()
            return@LaunchedEffect
        }
        programmaticScroll = true
        try {
            listState.scrollToItem(index + if (hasEarlier) 1 else 0)
            while (listState.isScrollInProgress) withFrameNanos { }
        } finally {
            programmaticScroll = false
        }
        highlightedId = target
        actions.onScrolledToMessage()
    }

    LaunchedEffect(highlightedId) {
        if (highlightedId != null) {
            delay(HIGHLIGHT_MS)
            highlightedId = null
        }
    }

    // 流式输出时显示项条数不变、内容增长，若未钉住阅读位置则继续跟随。
    // 贴底判定同样取触发瞬间的实际像素距离：流式期间条目数不变，用户在一屏内拖动
    // 不会更新 userPinned，只看它就会每个 token 把列表拽回底部、和手势打架
    // （2026-10-18 真机复测：索引判定无效，必须用像素）。
    // 平滑输出：文字在两次数据到达之间也在逐步长高，原来只按数据长度触发的跟随接不住它。
    // 显现每走一步，PacedText 给这个计数 +1；这里订阅它，沿用与上面完全相同的贴底判定继续跟随。
    // 开关关闭时计数恒为 0，这个 effect 什么都不做。
    val smoothStream = LocalSmoothStream.current
    val streamTick = remember { mutableIntStateOf(0) }
    if (smoothStream) {
        LaunchedEffect(displayItems.size, lastItemId, hasEarlier, showRunningIndicator, orphanCardCount) {
            snapshotFlow { streamTick.intValue }
                .drop(1)
                .collectLatest {
                    if (displayItems.isNotEmpty() &&
                        !userPinned &&
                        ChatAutoScroll.isAtBottom(distanceFromBottom(), bottomSlackPx) &&
                        isAtListEnd()
                    ) {
                        scrollToBottomSuspending()
                    }
                }
        }
    }

    val lastContentLength = displayItems.lastOrNull()?.lastContentLength ?: 0
    LaunchedEffect(lastContentLength) {
        if (displayItems.isNotEmpty() &&
            !userPinned &&
            ChatAutoScroll.isAtBottom(distanceFromBottom(), bottomSlackPx) &&
            isAtListEnd()
        ) {
            scrollToBottomSuspending()
        }
    }

    val sessionSidebar: @Composable (Boolean) -> Unit = { showCloseButton ->
        SessionSidebarContent(
            sessions = state.sessions,
            currentId = state.sessionId,
            interruptedSessionIds = state.interruptedSessionIds,
            onSelect = {
                actions.onSelectSession(it)
                scope.launch { drawerState.close() }
            },
            onDelete = actions.onDeleteSession,
            onContinueWithContext = {
                scope.launch { drawerState.close() }
                actions.onContinueWithContext(it)
            },
            onNewSession = {
                actions.onNewSession()
                scope.launch { drawerState.close() }
            },
            onClose = { scope.launch { drawerState.close() } },
            assistantName = assistantName,
            onOpenAssistant = {
                scope.launch { drawerState.close() }
                actions.onOpenAssistant()
            },
            onOpenFavorites = {
                scope.launch { drawerState.close() }
                actions.onOpenFavorites()
            },
            onOpenTokenStats = {
                scope.launch { drawerState.close() }
                actions.onOpenTokenStats()
            },
            onCompareBranch = {
                scope.launch { drawerState.close() }
                actions.onCompareBranch(it)
            },
            onRegenerateTitle = { id, overwrite -> actions.onRegenerateTitle(id, overwrite) },
            onOpenSettings = {
                scope.launch { drawerState.close() }
                actions.onOpenSettings()
            },
            showCloseButton = showCloseButton
        )
    }

    // 同一份聊天 Scaffold 同时服务紧凑窗口的模态抽屉和展开窗口的常驻侧栏，
    // 避免为大屏复制一套消息列表/Composer 生命周期。
    val chatScaffoldContent: @Composable () -> Unit = {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                val session = state.sessions.firstOrNull { it.id == state.sessionId }
                ChatTopBar(
                    sessionTitle = session?.title,
                    assistantName = assistantName,
                    activeWorkspaceName = activeWorkspaceName,
                    isExpandedWindow = isExpandedWindow,
                    showTopBarMenu = showTopBarMenu,
                    onShowTopBarMenuChange = { showTopBarMenu = it },
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    actions = actions,
                    modifier = outsideComposerGestureObserver
                )
            },
            bottomBar = {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .widthIn(max = ResponsiveLayout.COMPOSER_MAX_WIDTH_DP.dp)
                            .fillMaxWidth()
                    ) {
                        val latestToggleVoice = androidx.compose.runtime.rememberUpdatedState(toggleVoice)
                        val latestStartVoiceByPress = androidx.compose.runtime.rememberUpdatedState(startVoiceByPress)
                        val latestStopVoiceByPress = androidx.compose.runtime.rememberUpdatedState(stopVoiceByPress)
                        val composerActions = remember(actions, imagePicker, filePicker) {
                            ComposerActions(
                                onInputChange = actions.onInputChange,
                                onSend = {
                                    // 发新消息必须解除钉住，否则用户看不到自己刚问的那句的回复
                                    userPinned = false
                                    actions.onSend()
                                },
                                onStop = actions.onStop,
                                onOpenModelPicker = actions.onOpenModelPicker,
                                onToggleSearch = actions.onToggleSearch,
                                onToolTransportPreferenceChange = actions.onToolTransportPreferenceChange,
                                onOpenThinkingPicker = actions.onOpenThinkingPicker,
                                onPickImages = {
                                    imagePicker.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    )
                                },
                                onPickFiles = { filePicker.launch(arrayOf("*/*")) },
                                onRemoveAttachment = actions.onRemoveAttachment,
                                onToggleVoice = { latestToggleVoice.value() },
                                onVoicePressStart = { latestStartVoiceByPress.value() },
                                onVoicePressEnd = { latestStopVoiceByPress.value() },
                                onClearQuote = actions.onClearQuote,
                                onOpenPromptLibrary = { showPromptPicker = true },
                                onQuoteLastReply = actions.onQuoteLastReply,
                                onRemoveQueued = actions.onRemoveQueued,
                                onClearQueue = actions.onClearQueue,
                                onPerfModeChange = actions.onPerfModeChange,
                                onSetImageModel = actions.onSetImageModel,
                                onClearImageModelOverride = actions.onClearImageModelOverride,
                                onSetVideoModel = actions.onSetVideoModel,
                                onClearVideoModelOverride = actions.onClearVideoModelOverride
                            )
                        }
                        Composer(
                            input = state.input,
                            running = state.running,
                            enabled = state.sessionId != null,
                            state = state,
                            actions = composerActions,
                            voiceActive = voiceActive,
                            voiceBusy = state.voiceBusy,
                            voiceHint = voiceHint,
                            voiceHintIsError = voiceHintIsError,
                            perfMode = state.effectiveSettings.perfMode,
                            imageModelOptions = imageModelOptions,
                            outsideInteractionSignal = outsideComposerInteraction.intValue
                        )
                    }
                }
            }
        ) { padding ->
            ResponsiveContentFrame(
                modifier = Modifier.fillMaxSize().padding(padding).then(outsideComposerGestureObserver),
                maxWidth = ResponsiveLayout.CHAT_CONTENT_MAX_WIDTH_DP.dp
            ) {
                if (displayItems.isEmpty()) {
                    EmptyHint(
                        configured = state.settings.isConfigured,
                        onSuggestionSelected = actions.onInputChange,
                        onOpenSettings = actions.onOpenSettings
                    )
                } else {
                    ChatMessageList(
                        state = state,
                        theme = theme,
                        displayItems = displayItems,
                        toolCallsByMessage = toolCallsByMessage,
                        toolMessages = toolMessages,
                        subAgentRuns = subAgentRuns,
                        orphanCards = orphanCards,
                        listState = listState,
                        smoothStream = smoothStream,
                        streamTick = streamTick,
                        hasEarlier = hasEarlier,
                        totalMessages = totalMessages,
                        showRunningIndicator = showRunningIndicator,
                        highlightedId = highlightedId,
                        selectedMessageId = selectedMessageId,
                        bottomSlackPx = bottomSlackPx,
                        onSelectMessageChange = { selectedMessageId = it },
                        onExitSelection = exitSelection,
                        onEditMessageRequest = { editingMessageId = it },
                        onRecordPrependAnchor = { prependAnchor = it },
                        actions = actions
                    )
                }

                val hasMessagesToScroll = displayItems.isNotEmpty()
                val showScrollToBottom by remember(hasMessagesToScroll) {
                    derivedStateOf {
                        ChatAutoScroll.shouldShowScrollToBottom(
                            hasMessages = hasMessagesToScroll,
                            distanceFromBottomPx = distanceFromBottom(),
                            bottomSlackPx = bottomSlackPx
                        )
                    }
                }

                AnimatedVisibility(
                    visible = showScrollToBottom,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(Spacing.lg),
                    enter = fadeIn() + scaleIn(),
                    exit = fadeOut() + scaleOut()
                ) {
                    ScrollToBottomButton(
                        onClick = {
                            // 用户主动要求回底：解除钉住，并让后续新增内容继续跟随
                            userPinned = false
                            scope.launch {
                                scrollToBottomSuspending()
                            }
                        }
                    )
                }

                state.error?.let { error ->
                    // 「降档重试」只在输入预算超限、且当前档位还能再降一档时出现：
                    // 其它错误（401/429 等）给这个按钮没有意义，最低档再降也释放不了预算。
                    val canLowerThinking = isInputBudgetExceededError(error) &&
                        lowerThinkingLevel(state.effectiveSettings.thinkingLevel) != null &&
                        !state.running
                    ErrorBanner(
                        message = error,
                        onDismiss = actions.onDismissError,
                        actionLabel = if (canLowerThinking) {
                            stringResource(R.string.chat_retry_lower_thinking)
                        } else {
                            null
                        },
                        onAction = if (canLowerThinking) actions.onRetryLowerThinking else null,
                        modifier = Modifier.align(Alignment.TopCenter).padding(Spacing.sm)
                    )
                }
            }
        }
    }

    if (isExpandedWindow) {
        Row(modifier = Modifier.fillMaxSize()) {
            Surface(
                modifier = Modifier
                    .width(ResponsiveLayout.PERMANENT_SIDEBAR_WIDTH_DP.dp)
                    .fillMaxHeight()
                    .navigationBarsPadding(),
                color = MaterialTheme.colorScheme.surface
            ) {
                sessionSidebar(false)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                chatScaffoldContent()
            }
        }
    } else {
        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = drawerState.isOpen,
            drawerContent = {
                ModalDrawerSheet(modifier = Modifier.width(drawerWidth)) {
                    sessionSidebar(true)
                }
            }
        ) {
            chatScaffoldContent()
        }
    }

    editingMessage?.let { target ->
        EditMessageDialog(
            original = target,
            onConfirm = { text ->
                actions.onEditMessage(target, text)
                editingMessageId = null
            },
            onDismiss = { editingMessageId = null }
        )
    }

    if (showPromptPicker) {
        PromptPickerSheet(
            prompts = state.settings.quickPrompts,
            onDismiss = { showPromptPicker = false },
            onPick = { prompt ->
                showPromptPicker = false
                actions.onInsertPrompt(prompt.body)
            },
            onManage = actions.onManagePrompts
        )
    }

    state.pendingConfirmation?.let { pending ->
        ChatToolConfirmDialog(
            pending = pending,
            onResolveConfirmation = actions.onResolveConfirmation
        )
    }
}

@Composable
private fun EditMessageDialog(
    original: MessageEntity,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by rememberSaveable(original.id) { mutableStateOf(original.content) }
    val isUser = original.role == ROLE_USER

    AppBottomSheet(
        onDismiss = onDismiss,
        maxHeightFraction = 0.72f
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            AppDialogHeader(
                title = stringResource(if (isUser) R.string.chat_edit_title_resend else R.string.chat_edit_title_reply),
                subtitle = if (isUser) stringResource(R.string.chat_edit_resend_warning) else null,
                icon = Icons.Filled.Edit,
                tone = AppDialogTone.ACCENT
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                shape = RoundedCornerShape(Radius.md),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 132.dp, max = 260.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AppDialogSecondaryButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f)
                )
                AppDialogPrimaryButton(
                    text = stringResource(R.string.chat_confirm),
                    onClick = { onConfirm(text) },
                    enabled = text.isNotBlank(),
                    tone = AppDialogTone.ACCENT,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

/** 上一轮列表快照：末条 id、条数、当时是否有「加载更早」行。 */
private data class PrevList(val lastId: Long?, val size: Int, val hasEarlier: Boolean)

/** 跳转定位后的高亮保持时长。 */
private const val HIGHLIGHT_MS = 2000L

/** 模型转写模式下低于该时长的录音视为「长按刚触发即松手」，丢弃且不提示录音失败。 */
private const val MIN_VOICE_RECORD_MS = 300L
