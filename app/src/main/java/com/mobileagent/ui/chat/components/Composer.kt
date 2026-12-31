package com.mobileagent.ui.chat.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withTimeoutOrNull

import com.mobileagent.R
import com.mobileagent.model.ModelOption
import com.mobileagent.model.PerfMode
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.ToolTransportPreference
import com.mobileagent.model.displayModelRef
import com.mobileagent.model.formatModelRef
import com.mobileagent.ui.chat.ChatQueue
import com.mobileagent.ui.chat.ChatUiState
import com.mobileagent.ui.chat.QueuedMessage
import com.mobileagent.ui.chat.QuotedMessage
import com.mobileagent.ui.common.PendingAttachmentThumb
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * Tolvik composer: an uncluttered writing area with icon-only controls.
 * Visible labels are intentionally kept out of the composer; actions still expose
 * localized semantics for TalkBack and open their existing pickers/sheets.
 */
private data class ComposerRuntimeInputs(
    val hasPersistentContent: Boolean,
    val imeVisible: Boolean,
    val inputFocused: Boolean,
    val auxiliaryPanelOpen: Boolean,
    val running: Boolean,
    val collapseRequested: Boolean
)

/**
 * 输入栏交互回调集合，收拢 24 个动作参数为单一 `@Immutable` 对象。
 */
@Immutable
internal data class ComposerActions(
    val onInputChange: (String) -> Unit,
    val onSend: () -> Unit,
    val onStop: () -> Unit,
    val onOpenModelPicker: () -> Unit,
    val onToggleSearch: () -> Unit,
    val onToolTransportPreferenceChange: (ToolTransportPreference) -> Unit,
    val onOpenThinkingPicker: () -> Unit,
    val onPickImages: () -> Unit,
    val onPickFiles: () -> Unit,
    val onRemoveAttachment: (Int) -> Unit,
    val onToggleVoice: () -> Unit = {},
    /** 长按主按钮（空闲无内容时的麦克风）开始语音输入。 */
    val onVoicePressStart: () -> Unit = {},
    /** 松开主按钮结束语音输入；转写结果由上层写入输入框，不自动发送。 */
    val onVoicePressEnd: () -> Unit = {},
    val onClearQuote: () -> Unit = {},
    val onOpenPromptLibrary: () -> Unit = {},
    val onQuoteLastReply: () -> Unit = {},
    val onRemoveQueued: (Int) -> Unit = {},
    val onClearQueue: () -> Unit = {},
    /** 切换执行节奏档位（Popup 里选）。 */
    val onPerfModeChange: (PerfMode) -> Unit = {},
    /** 选择会话级图像模型（存储串：`providerId@model`，也接受纯模型名）。 */
    val onSetImageModel: (String) -> Unit = {},
    /** 清除会话级图像模型覆盖 → 继承全局（imageModel = null）。 */
    val onClearImageModelOverride: () -> Unit = {},
    /** 选择会话级视频模型（存储串：`providerId@model`，也接受纯模型名）。 */
    val onSetVideoModel: (String) -> Unit = {},
    /** 清除会话级视频模型覆盖 → 继承全局（videoModel = null）。 */
    val onClearVideoModelOverride: () -> Unit = {}
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Composer(
    input: String,
    running: Boolean,
    enabled: Boolean,
    state: ChatUiState,
    actions: ComposerActions,
    voiceActive: Boolean = false,
    voiceBusy: Boolean = false,
    voiceHint: String? = null,
    /** voiceHint 是否为错误提示（决定用 error 色还是次级文字色）。 */
    voiceHintIsError: Boolean = false,
    /** 当前执行节奏档位。 */
    perfMode: PerfMode = PerfMode.FAST,
    /** 会话级图像模型候选（与模型选择浮层同源；本组件不自行查询，也不发网络请求）。 */
    imageModelOptions: List<ModelOption> = emptyList(),
    /** 聊天区域发生外部触摸/滑动时递增；空输入栏据此自动收起。 */
    outsideInteractionSignal: Int = 0
) {
    var plusPanel by remember { mutableStateOf(false) }
    var showComposerOptions by remember { mutableStateOf(false) }
    var inputFocused by remember { mutableStateOf(false) }
    // 设置菜单一级「图像模型」的展示值：覆盖为 null 显示「继承全局」，
    // 否则把 `providerId@model` 渲染成「供应商 · 模型」（displayModelRef，纯模型名原样返回）。
    val imageModelOverride = state.sessionOverride.imageModel
    val imageModelMenuValue = imageModelOverride
        ?.let { displayModelRef(it, state.settings) }
        ?: stringResource(R.string.image_model_follow_global)
    val videoModelOverride = state.sessionOverride.videoModel
    val videoModelMenuValue = videoModelOverride
        ?.let { displayModelRef(it, state.settings) }
        ?: stringResource(R.string.video_model_follow_global)
    var collapseRequested by rememberSaveable(state.sessionId) { mutableStateOf(false) }
    var expansionState by rememberSaveable(state.sessionId) {
        mutableStateOf(
            if (input.isNotBlank() || state.pendingAttachments.isNotEmpty() || state.quoted != null) {
                ComposerExpansionState.EXPANDED
            } else if (running) {
                ComposerExpansionState.RUNNING_COMPACT
            } else ComposerExpansionState.COLLAPSED
        )
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    // IME 可见状态用于状态机；Insets 的逐帧变化只在 snapshotFlow 中观察，不参与组合计算。
    val imeVisible = WindowInsets.isImeVisible
    // WindowInsets.ime 是 @Composable 取值，必须在组合阶段取出实例，
    // 之后在 snapshotFlow 里只读它的 getBottom(density)，避免 lambda 内出现 @Composable 调用。
    val imeInsets = WindowInsets.ime
    // IME 状态监听独立于 Composer 内容状态，避免输入/菜单/运行状态变化重启 Insets 观察器。
    val visibleQueued = ChatQueue.visible(state.queuedMessages, state.sessionId)
    val hasAuxiliaryContent = state.pendingAttachments.isNotEmpty() || state.quoted != null ||
        visibleQueued.isNotEmpty() || voiceActive || voiceBusy || voiceHint != null
    val hasPersistentContent = input.isNotBlank() || hasAuxiliaryContent
    // COLLAPSING 只表示 IME 正在退场；视觉布局必须立即切回紧凑态，
    // 不能等键盘完全收完才折叠，否则用户会感觉按钮按下后仍迟滞。
    // Composer 保持紧凑操作布局；输入文本可在输入框内部自动换行增高，
    // 不恢复整块操作区的展开模式。展开状态机仅继续服务 IME 与辅助面板逻辑。
    val expanded = false

    // 将 IME、焦点、内容和面板状态放进同一个快照观察器，避免多个 LaunchedEffect
    // 因焦点/IME 状态连续变化而互相重启、写回布局状态。
    val latestRuntimeInputs = rememberUpdatedState(
        ComposerRuntimeInputs(
            hasPersistentContent = hasPersistentContent,
            imeVisible = imeVisible,
            inputFocused = inputFocused,
            auxiliaryPanelOpen = plusPanel || showComposerOptions,
            running = running,
            collapseRequested = collapseRequested
        )
    )

    LaunchedEffect(state.sessionId, density) {
        var previousImeBottom = 0
        var imeWasVisible = false
        var collapsedForCurrentDismiss = false
        var focusClearedForCurrentDismiss = false

        snapshotFlow {
            imeInsets.getBottom(density) to latestRuntimeInputs.value
        }.distinctUntilChanged().collect { (currentImeBottom, inputs) ->
            val previous = previousImeBottom
            if (currentImeBottom > previous) {
                imeWasVisible = true
                collapsedForCurrentDismiss = false
                focusClearedForCurrentDismiss = false
            }

            val imeStartedHiding = imeWasVisible && previous > 0 && currentImeBottom < previous
            var effectiveCollapseRequested = inputs.collapseRequested
            if (inputs.hasPersistentContent && effectiveCollapseRequested) {
                effectiveCollapseRequested = false
                collapseRequested = false
            }

            if (imeStartedHiding && !collapsedForCurrentDismiss &&
                shouldCollapseComposerOnImeAnimation(
                    previousImeBottom = previous,
                    currentImeBottom = currentImeBottom,
                    hasPersistentContent = inputs.hasPersistentContent,
                    auxiliaryPanelOpen = inputs.auxiliaryPanelOpen
                )
            ) {
                collapsedForCurrentDismiss = true
                effectiveCollapseRequested = true
                collapseRequested = true
                plusPanel = false
                showComposerOptions = false
                // 只切换一次紧凑布局；不在每一帧 Insets 更新里改写 Composer 状态。
                expansionState = if (inputs.running) {
                    ComposerExpansionState.RUNNING_COMPACT
                } else {
                    ComposerExpansionState.COLLAPSED
                }
            } else {
                expansionState = resolveComposerExpansionState(
                    hasPersistentContent = inputs.hasPersistentContent,
                    collapseRequested = effectiveCollapseRequested,
                    imeVisible = currentImeBottom > 0 || inputs.imeVisible,
                    inputFocused = inputs.inputFocused,
                    plusPanelOpen = plusPanel,
                    optionsOpen = showComposerOptions,
                    running = inputs.running
                )
            }

            // 不在键盘动画第一帧同步清焦点，避免 Focus/IME 再触发一轮布局；
            // 等 Insets 归零后再释放焦点，防止收起态残留光标。
            val imeFinishedHiding = imeWasVisible && currentImeBottom == 0 && !inputs.imeVisible
            if (imeFinishedHiding) {
                if (effectiveCollapseRequested && !focusClearedForCurrentDismiss) {
                    focusManager.clearFocus(force = true)
                    focusClearedForCurrentDismiss = true
                }
                imeWasVisible = false
            }
            previousImeBottom = currentImeBottom
        }
    }

    // 点击或滑动聊天区即可收起空输入栏，不再要求用户寻找单独的关闭按钮。
    // 保留草稿、附件、引用、待发送队列和语音反馈时，不响应外部收起。
    LaunchedEffect(outsideInteractionSignal) {
        if (outsideInteractionSignal > 0 &&
            shouldAutoCollapseComposerOnOutsideInteraction(
                hasPersistentContent = hasPersistentContent,
                isExpanded = expanded
            )
        ) {
            collapseRequested = true
            expansionState = ComposerExpansionState.COLLAPSING
            plusPanel = false
            showComposerOptions = false
            if (!imeVisible) focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    // 不动画整个 Composer；避免容器高度动画与系统 IME Insets 动画叠加。

    val activeOptionLabels = listOfNotNull(
        // 会话级覆盖的可见标记：没有它，用户分不清「这个模型是本会话选的」还是「全局改过了」。
        if (!state.sessionOverride.isEmpty) stringResource(R.string.composer_session_override) else null,
        if (state.settings.searchEnabled) stringResource(R.string.composer_status_search) else null,
        if (state.effectiveSettings.thinkingLevel != ThinkingLevel.AUTO || state.sessionOverride.thinkingLevel != null) {
            stringResource(
                R.string.composer_status_thinking,
                stringResource(state.effectiveSettings.thinkingLevel.labelRes)
            )
        } else null,
        if (perfMode != PerfMode.FAST) {
            stringResource(
                R.string.composer_status_perf,
                stringResource(
                    when (perfMode) {
                        PerfMode.FAST -> R.string.perfmode_fast
                        PerfMode.GENTLE -> R.string.perfmode_gentle
                        PerfMode.SLOW -> R.string.perfmode_slow
                    }
                )
            )
        } else null
    )
    val optionsDescription = if (activeOptionLabels.isEmpty()) {
        stringResource(R.string.composer_cd_options)
    } else {
        stringResource(
            R.string.composer_cd_options_active,
            activeOptionLabels.joinToString(separator = "，")
        )
    }
    val modelName = state.effectiveSettings.model.ifBlank { stringResource(R.string.model_picker_title) }
    val modelDescription = stringResource(R.string.composer_cd_model, modelName)
    val inputDescription = stringResource(R.string.composer_cd_input)
    val textMeasurer = rememberTextMeasurer()
    val inputTextStyle = MaterialTheme.typography.bodyLarge
    val primaryAction = resolveComposerPrimaryAction(
        running = running,
        hasSendableContent = input.isNotBlank() || state.pendingAttachments.isNotEmpty(),
        enabled = enabled
    )
    val plusDescription = when {
        voiceActive -> stringResource(R.string.composer_cd_plus_voice_active)
        voiceBusy -> stringResource(R.string.composer_cd_plus_voice_busy)
        else -> stringResource(R.string.composer_cd_attach)
    }

    Surface(
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            // 1.21.63：队列/引用/附件/语音提示条带在紧凑态常显，不再受展开状态门控。
            run {
                if (visibleQueued.isNotEmpty()) {
                    QueuedStrip(
                        items = visibleQueued,
                        onRemove = actions.onRemoveQueued,
                        onClearAll = actions.onClearQueue
                    )
                }
                state.quoted?.let { quote ->
                    QuoteStrip(quote = quote, onClear = actions.onClearQuote)
                }
                if (state.pendingAttachments.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        state.pendingAttachments.forEachIndexed { index, attachment ->
                            key(attachment.path.ifEmpty { "$index:${attachment.name}" }) {
                                PendingAttachmentThumb(
                                    attachment = attachment,
                                    onRemove = { actions.onRemoveAttachment(index) }
                                )
                            }
                        }
                    }
                }
                // 语音提示条常显：聆听/录音/转写/错误都靠它反馈；错误用 error 色，其余用次级文字色。
                if (voiceHint != null) {
                    Text(
                        text = voiceHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (voiceHintIsError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = Spacing.sm),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(Radius.xl),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f)
                ),
                tonalElevation = 0.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                // 窄屏单行时沿用紧凑横排；一旦文本在这个窄编辑区需要换行，
                // 输入区切换为上方全宽、操作区固定在下方的 ChatGPT 式布局。
                // 行数按紧凑态可用宽度测量，而不是按切换后的全宽测量，避免两种布局来回抖动。
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.xs, vertical = Spacing.xs),
                ) {
                    val compactTextWidthPx = with(density) {
                        (maxWidth - 224.dp).coerceAtLeast(64.dp).roundToPx()
                    }
                    val compactLineCount = remember(
                        input,
                        compactTextWidthPx,
                        inputTextStyle,
                        textMeasurer
                    ) {
                        when {
                            input.isBlank() -> 1
                            input.indexOf('\n') >= 0 -> 2
                            else -> textMeasurer.measure(
                                text = AnnotatedString(input.take(200)),
                                style = inputTextStyle,
                                maxLines = 2,
                                constraints = Constraints(maxWidth = compactTextWidthPx)
                            ).lineCount
                        }
                    }
                    val multilineLayout = compactLineCount > 1
                    var settingsPage by remember { mutableStateOf(ComposerSettingsPage.Root) }
                    var settingsVisualGenExpanded by remember { mutableStateOf(false) }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(
                            if (multilineLayout) Spacing.xs else 0.dp
                        )
                    ) {
                        // 始终是同一个 TextField 调用点：切换到多行布局时只移动操作区，
                        // 不销毁/重建编辑器，避免光标、选区或 IME 焦点丢失。
                        TextField(
                            value = input,
                            onValueChange = { value ->
                                collapseRequested = false
                                expansionState = ComposerExpansionState.EXPANDED
                                actions.onInputChange(value)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp, max = 184.dp)
                                .semantics { contentDescription = inputDescription }
                                .onFocusChanged {
                                    inputFocused = it.isFocused
                                    if (it.isFocused) {
                                        collapseRequested = false
                                        expansionState = ComposerExpansionState.EXPANDED
                                    }
                                },
                            minLines = 1,
                            maxLines = 5,
                            singleLine = false,
                            shape = RoundedCornerShape(Radius.lg),
                            textStyle = inputTextStyle,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                                disabledIndicatorColor = Color.Transparent,
                                cursorColor = MaterialTheme.colorScheme.primary
                            ),
                            leadingIcon = if (multilineLayout) null else {
                                {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        CircleAction(
                                            icon = Icons.Default.Memory,
                                            contentDescription = modelDescription,
                                            onClick = actions.onOpenModelPicker,
                                            compact = true
                                        )
                                        ComposerSettingsAction(
                                            contentDescription = optionsDescription,
                                            expanded = showComposerOptions,
                                            onExpandedChange = { showComposerOptions = it },
                                            page = settingsPage,
                                            onPageChange = { settingsPage = it },
                                            visualGenExpanded = settingsVisualGenExpanded,
                                            onVisualGenExpandedChange = { settingsVisualGenExpanded = it },
                                            searchEnabled = state.settings.searchEnabled,
                                            toolTransportPreference = state.settings.toolTransportPreference,
                                            thinkingLevel = state.effectiveSettings.thinkingLevel,
                                            onToggleSearch = actions.onToggleSearch,
                                            onToolTransportPreferenceChange = actions.onToolTransportPreferenceChange,
                                            onOpenThinkingPicker = actions.onOpenThinkingPicker,
                                            perfMode = perfMode,
                                            onPerfModeChange = actions.onPerfModeChange,
                                            imageModelOverride = imageModelOverride,
                                            imageModelLabel = imageModelMenuValue,
                                            imageModelOptions = imageModelOptions,
                                            onSetImageModel = actions.onSetImageModel,
                                            onClearImageModelOverride = actions.onClearImageModelOverride,
                                            videoModelOverride = videoModelOverride,
                                            videoModelLabel = videoModelMenuValue,
                                            onSetVideoModel = actions.onSetVideoModel,
                                            onClearVideoModelOverride = actions.onClearVideoModelOverride,
                                            compact = true
                                        )
                                    }
                                }
                            },
                            trailingIcon = if (multilineLayout) null else {
                                {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        // 加号紧邻发送/停止按钮左侧。
                                        PlusButton(
                                            enabled = !running,
                                            active = voiceActive || voiceBusy,
                                            contentDescription = plusDescription,
                                            onClick = {
                                                collapseRequested = false
                                                expansionState = ComposerExpansionState.EXPANDING
                                                plusPanel = true
                                            },
                                            compact = true
                                        )
                                        PrimaryComposerAction(
                                            action = primaryAction,
                                            onPause = actions.onStop,
                                            onSend = actions.onSend,
                                            voiceActive = voiceActive,
                                            voiceBusy = voiceBusy,
                                            onVoicePressStart = actions.onVoicePressStart,
                                            onVoicePressEnd = actions.onVoicePressEnd,
                                            compact = true
                                        )
                                    }
                                }
                            },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { actions.onSend() }),
                            enabled = enabled
                        )

                        if (multilineLayout) {
                            // 多行时文字独占上方全宽区域；操作区固定在输入框底边。
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircleAction(
                                        icon = Icons.Default.Memory,
                                        contentDescription = modelDescription,
                                        onClick = actions.onOpenModelPicker,
                                        compact = true
                                    )
                                    ComposerSettingsAction(
                                        contentDescription = optionsDescription,
                                        expanded = showComposerOptions,
                                        onExpandedChange = { showComposerOptions = it },
                                        page = settingsPage,
                                        onPageChange = { settingsPage = it },
                                        visualGenExpanded = settingsVisualGenExpanded,
                                        onVisualGenExpandedChange = { settingsVisualGenExpanded = it },
                                        searchEnabled = state.settings.searchEnabled,
                                        toolTransportPreference = state.settings.toolTransportPreference,
                                        thinkingLevel = state.effectiveSettings.thinkingLevel,
                                        onToggleSearch = actions.onToggleSearch,
                                        onToolTransportPreferenceChange = actions.onToolTransportPreferenceChange,
                                        onOpenThinkingPicker = actions.onOpenThinkingPicker,
                                        perfMode = perfMode,
                                        onPerfModeChange = actions.onPerfModeChange,
                                        imageModelOverride = imageModelOverride,
                                        imageModelLabel = imageModelMenuValue,
                                        imageModelOptions = imageModelOptions,
                                        onSetImageModel = actions.onSetImageModel,
                                        onClearImageModelOverride = actions.onClearImageModelOverride,
                                        videoModelOverride = videoModelOverride,
                                        videoModelLabel = videoModelMenuValue,
                                        onSetVideoModel = actions.onSetVideoModel,
                                        onClearVideoModelOverride = actions.onClearVideoModelOverride,
                                        compact = true
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    PlusButton(
                                        enabled = !running,
                                        active = voiceActive || voiceBusy,
                                        contentDescription = plusDescription,
                                        onClick = {
                                            collapseRequested = false
                                            expansionState = ComposerExpansionState.EXPANDING
                                            plusPanel = true
                                        },
                                        compact = true
                                    )
                                    PrimaryComposerAction(
                                        action = primaryAction,
                                        onPause = actions.onStop,
                                        onSend = actions.onSend,
                                        voiceActive = voiceActive,
                                        voiceBusy = voiceBusy,
                                        onVoicePressStart = actions.onVoicePressStart,
                                        onVoicePressEnd = actions.onVoicePressEnd,
                                        compact = true
                                    )
                                }
                            }
                        }
                    }
                }
            }

        }
    }

    if (plusPanel) {
        PlusPanel(
            onDismiss = { plusPanel = false },
            onPickImages = actions.onPickImages,
            onPickFiles = actions.onPickFiles,
            onOpenPromptLibrary = actions.onOpenPromptLibrary,
            onQuoteLastReply = actions.onQuoteLastReply,
            onToggleVoice = actions.onToggleVoice
        )
    }
}
