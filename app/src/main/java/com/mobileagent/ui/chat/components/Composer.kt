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

@Composable
private fun PrimaryComposerAction(
    action: ComposerPrimaryAction,
    onPause: () -> Unit,
    onSend: () -> Unit,
    voiceActive: Boolean,
    voiceBusy: Boolean,
    onVoicePressStart: () -> Unit,
    onVoicePressEnd: () -> Unit,
    compact: Boolean
) {
    if (action == ComposerPrimaryAction.VOICE) {
        VoicePressAction(
            active = voiceActive,
            enabled = !voiceBusy,
            onPressStart = onVoicePressStart,
            onPressEnd = onVoicePressEnd,
            compact = compact
        )
        return
    }
    val pauseAction = action == ComposerPrimaryAction.PAUSE
    val icon = if (pauseAction) Icons.Default.Pause else Icons.Default.ArrowUpward
    val description = when (action) {
        ComposerPrimaryAction.PAUSE -> stringResource(R.string.composer_cd_pause_task)
        ComposerPrimaryAction.SEND,
        ComposerPrimaryAction.DISABLED -> stringResource(R.string.composer_cd_send)
        ComposerPrimaryAction.VOICE -> stringResource(R.string.composer_cd_voice)
    }
    CircleAction(
        icon = icon,
        contentDescription = description,
        onClick = if (pauseAction) onPause else onSend,
        enabled = action != ComposerPrimaryAction.DISABLED,
        filled = true,
        compact = compact,
        animateIcon = true
    )
}

/**
 * 空闲且输入为空时的主按钮：麦克风。长按达到系统长按时长开始语音，松手（或手势被取消）立即结束。
 * 转写结果只回填输入框、不自动发送；转写期间（voiceBusy）禁用，避免并发录音/转写。
 * TalkBack 无法「按住不放」，语义 onClick 提供点击开始/再点结束的兜底（与「＋」面板一致）。
 */
@Composable
internal fun VoicePressAction(
    active: Boolean,
    enabled: Boolean,
    onPressStart: () -> Unit,
    onPressEnd: () -> Unit,
    compact: Boolean
) {
    val latestStart by rememberUpdatedState(onPressStart)
    val latestEnd by rememberUpdatedState(onPressEnd)
    val latestActive by rememberUpdatedState(active)
    val latestEnabled by rememberUpdatedState(enabled)
    val description = stringResource(R.string.composer_cd_voice_hold)
    val stopLabel = stringResource(R.string.composer_cd_stop)
    Box(
        modifier = Modifier
            .size(48.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    // 必须先 awaitFirstDown 再判断可用性：若在无指针时直接 return，
                    // awaitEachGesture 会立刻进入下一轮且无挂起点，形成主线程空转。
                    awaitFirstDown(requireUnconsumed = false)
                    if (!latestEnabled) return@awaitEachGesture
                    if (latestActive) {
                        // 语音已由「＋」面板开启：在麦克风上按下再松手即可结束。
                        waitForUpOrCancellation()
                        latestEnd()
                        return@awaitEachGesture
                    }
                    val releasedBeforeHold = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        waitForUpOrCancellation()
                        true
                    }
                    if (releasedBeforeHold == null) {
                        // 达到长按时长仍按住 → 开始语音；松手或手势被取消都结束（finally 保证收尾）。
                        latestStart()
                        try {
                            waitForUpOrCancellation()
                        } finally {
                            latestEnd()
                        }
                    }
                }
            }
            .semantics {
                contentDescription = description
                role = Role.Button
                onClick(label = if (active) stopLabel else description) {
                    if (enabled) {
                        if (active) onPressEnd() else onPressStart()
                    }
                    true
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(if (compact) 40.dp else 44.dp)
                .clip(CircleShape)
                .background(
                    when {
                        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
                        active -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.primary
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Mic,
                contentDescription = null,
                tint = when {
                    !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.48f)
                    active -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onPrimary
                },
                modifier = Modifier.size(if (compact) 19.dp else 22.dp)
            )
        }
    }
}

@Composable
private fun CircleAction(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    enabled: Boolean = true,
    active: Boolean = false,
    indicator: Boolean = false,
    filled: Boolean = false,
    compact: Boolean = false,
    animateIcon: Boolean = false
) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clickable(
                enabled = enabled,
                onClickLabel = contentDescription,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(if (compact) 40.dp else 44.dp)
                .clip(CircleShape)
                .background(
                    when {
                        filled && enabled -> MaterialTheme.colorScheme.primary
                        filled -> MaterialTheme.colorScheme.surfaceContainerHigh
                        active -> MaterialTheme.colorScheme.primaryContainer
                        else -> Color.Transparent
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            val iconTint = when {
                !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.48f)
                filled -> MaterialTheme.colorScheme.onPrimary
                active -> MaterialTheme.colorScheme.onPrimaryContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            if (animateIcon) {
                Crossfade(
                    targetState = icon,
                    animationSpec = tween(durationMillis = 100),
                    label = "composerPrimaryActionIcon"
                ) { currentIcon ->
                    Icon(
                        imageVector = currentIcon,
                        contentDescription = contentDescription,
                        tint = iconTint,
                        modifier = Modifier.size(if (compact) 19.dp else 22.dp)
                    )
                }
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = iconTint,
                    modifier = Modifier.size(if (compact) 19.dp else 22.dp)
                )
            }
            if (indicator && enabled) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 6.dp, end = 6.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
            }
        }
    }
}

/** 设置菜单的二级页；二级页复用同一个 popup，避免两个 Popup 同时请求焦点。 */
private enum class ComposerSettingsPage { Root, Transport, PerfMode, Image, Video }

/** 一级菜单行右侧的尾部图标。 */
private enum class ComposerMenuTrailing { Check, Chevron, ExpandCollapsed, ExpandExpanded }

/** 设置入口在紧凑态和展开态共用，避免紧凑态点击后没有菜单承载节点。 */
@Composable
private fun ComposerSettingsAction(
    contentDescription: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    searchEnabled: Boolean,
    toolTransportPreference: ToolTransportPreference,
    thinkingLevel: ThinkingLevel,
    onToggleSearch: () -> Unit,
    onToolTransportPreferenceChange: (ToolTransportPreference) -> Unit,
    onOpenThinkingPicker: () -> Unit,
    perfMode: PerfMode,
    onPerfModeChange: (PerfMode) -> Unit,
    /** 会话级图像模型覆盖的存储串；null = 继承全局。 */
    imageModelOverride: String? = null,
    /** 一级「图像模型」右侧展示值（调用方已渲染好）。 */
    imageModelLabel: String = "",
    /** 会话级图像模型候选（同一份 availableModels，不额外取数）。 */
    imageModelOptions: List<ModelOption> = emptyList(),
    onSetImageModel: (String) -> Unit = {},
    onClearImageModelOverride: () -> Unit = {},
    videoModelOverride: String? = null,
    videoModelLabel: String = "",
    onSetVideoModel: (String) -> Unit = {},
    onClearVideoModelOverride: () -> Unit = {},
    compact: Boolean = false,
    page: ComposerSettingsPage = ComposerSettingsPage.Root,
    onPageChange: (ComposerSettingsPage) -> Unit = {},
    visualGenExpanded: Boolean = false,
    onVisualGenExpandedChange: (Boolean) -> Unit = {}
) {
    // 一级只留 5 个入口：原先 9 项（其中 6 个双行项）平铺会把菜单撑到约 530dp、占掉大半屏。
    // 通道、节奏与图像模型的细项下沉到同一 popup 内的二级页，用顶部返回行回到一级。
    Box {
        // 设置入口保持中性外观；具体启用状态仅在菜单选项内部显示。
        CircleAction(
            icon = Icons.Default.Tune,
            contentDescription = contentDescription,
            onClick = {
                onPageChange(ComposerSettingsPage.Root)
                onVisualGenExpandedChange(false)
                onExpandedChange(true)
            },
            compact = compact
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) }
        ) {
            when (page) {
                ComposerSettingsPage.Root -> {
                    ComposerMenuEntry(
                        icon = Icons.Default.Public,
                        title = stringResource(R.string.composer_search_option),
                        value = stringResource(
                            if (searchEnabled) R.string.composer_option_on else R.string.composer_option_off
                        ),
                        trailing = if (searchEnabled) ComposerMenuTrailing.Check else null,
                        onClick = {
                            onToggleSearch()
                            onExpandedChange(false)
                        }
                    )
                    // 通道只在联网开启时有意义，与旧版「关闭搜索即隐藏该分组」保持一致。
                    if (searchEnabled) {
                        ComposerMenuEntry(
                            icon = Icons.Default.SwapHoriz,
                            title = stringResource(R.string.composer_search_transport_title),
                            value = stringResource(toolTransportPreference.titleRes),
                            trailing = ComposerMenuTrailing.Chevron,
                            onClick = { onPageChange(ComposerSettingsPage.Transport) }
                        )
                    }
                    ComposerMenuEntry(
                        icon = Icons.Default.Psychology,
                        title = stringResource(R.string.thinking_picker_title),
                        value = stringResource(thinkingLevel.labelRes),
                        onClick = {
                            onExpandedChange(false)
                            onOpenThinkingPicker()
                        }
                    )
                    // 图像模型只有二态：继承全局 / 本会话指定一个（无「禁用」语义）。
                    ComposerMenuEntry(
                        icon = Icons.Default.Image,
                        title = stringResource(R.string.visual_gen_models),
                        value = if (imageModelOverride != null || videoModelOverride != null) {
                            listOfNotNull(
                                imageModelOverride?.let { imageModelLabel },
                                videoModelOverride?.let { videoModelLabel }
                            ).joinToString(" · ")
                        } else {
                            stringResource(R.string.image_model_follow_global)
                        },
                        trailing = if (visualGenExpanded) {
                            ComposerMenuTrailing.ExpandExpanded
                        } else {
                            ComposerMenuTrailing.ExpandCollapsed
                        },
                        onClick = { onVisualGenExpandedChange(!visualGenExpanded) }
                    )
                    if (visualGenExpanded) {
                        ComposerMenuEntry(
                            icon = Icons.Default.Image,
                            title = stringResource(R.string.role_image),
                            value = imageModelLabel.ifBlank {
                                stringResource(R.string.image_model_follow_global)
                            },
                            trailing = ComposerMenuTrailing.Chevron,
                            indented = true,
                            onClick = { onPageChange(ComposerSettingsPage.Image) }
                        )
                        ComposerMenuEntry(
                            icon = Icons.Default.PlayArrow,
                            title = stringResource(R.string.role_video),
                            value = videoModelLabel.ifBlank {
                                stringResource(R.string.video_model_follow_global)
                            },
                            trailing = ComposerMenuTrailing.Chevron,
                            indented = true,
                            onClick = { onPageChange(ComposerSettingsPage.Video) }
                        )
                    }
                    ComposerMenuEntry(
                        icon = Icons.Filled.Speed,
                        title = stringResource(R.string.perfmode_picker_title),
                        value = stringResource(perfMode.titleRes),
                        trailing = ComposerMenuTrailing.Chevron,
                        onClick = { onPageChange(ComposerSettingsPage.PerfMode) }
                    )
                }

                ComposerSettingsPage.Transport -> {
                    ComposerMenuBackRow(
                        title = stringResource(R.string.composer_search_transport_title),
                        onClick = { onPageChange(ComposerSettingsPage.Root) }
                    )
                    ToolTransportPreference.entries.forEach { preference ->
                        ComposerMenuChoiceRow(
                            title = stringResource(preference.titleRes),
                            desc = stringResource(preference.descRes),
                            selected = toolTransportPreference == preference,
                            onClick = {
                                onToolTransportPreferenceChange(preference)
                                onExpandedChange(false)
                            }
                        )
                    }
                }

                ComposerSettingsPage.PerfMode -> {
                    ComposerMenuBackRow(
                        title = stringResource(R.string.perfmode_picker_title),
                        onClick = { onPageChange(ComposerSettingsPage.Root) }
                    )
                    PerfMode.entries.forEach { mode ->
                        ComposerMenuChoiceRow(
                            title = stringResource(mode.titleRes),
                            desc = stringResource(mode.descRes),
                            selected = perfMode == mode,
                            onClick = {
                                onPerfModeChange(mode)
                                onExpandedChange(false)
                            }
                        )
                    }
                }

                ComposerSettingsPage.Image -> {
                    ComposerMenuBackRow(
                        title = stringResource(R.string.role_image),
                        onClick = { onPageChange(ComposerSettingsPage.Root) }
                    )
                    ComposerMenuChoiceRow(
                        title = stringResource(R.string.image_model_follow_global),
                        desc = stringResource(R.string.image_model_follow_global_desc),
                        selected = imageModelOverride == null,
                        onClick = {
                            onClearImageModelOverride()
                            onExpandedChange(false)
                        }
                    )
                    ComposerMenuNoteRow(stringResource(R.string.image_model_picker_hint))
                    if (imageModelOptions.isEmpty()) {
                        ComposerMenuNoteRow(stringResource(R.string.model_picker_empty))
                    }
                    // 旧覆盖可能是纯模型名（无 `provider@` 前缀）：没有任何候选能整串匹配时
                    // 退化成按模型名匹配，避免「明明覆盖着却一行都不打勾」。
                    val qualifiedMatch = imageModelOverride != null &&
                        imageModelOptions.any {
                            formatModelRef(it.providerId, it.model) == imageModelOverride
                        }
                    imageModelOptions.forEach { option ->
                        val stored = formatModelRef(option.providerId, option.model)
                        ComposerMenuChoiceRow(
                            title = option.model,
                            desc = option.providerName,
                            selected = if (qualifiedMatch) {
                                stored == imageModelOverride
                            } else {
                                imageModelOverride != null && option.model == imageModelOverride
                            },
                            onClick = {
                                onSetImageModel(stored)
                                onExpandedChange(false)
                            }
                        )
                    }
                }

                ComposerSettingsPage.Video -> {
                    ComposerMenuBackRow(
                        title = stringResource(R.string.role_video),
                        onClick = { onPageChange(ComposerSettingsPage.Root) }
                    )
                    ComposerMenuChoiceRow(
                        title = stringResource(R.string.video_model_follow_global),
                        desc = stringResource(R.string.video_model_follow_global_desc),
                        selected = videoModelOverride == null,
                        onClick = {
                            onClearVideoModelOverride()
                            onExpandedChange(false)
                        }
                    )
                    ComposerMenuNoteRow(stringResource(R.string.video_model_picker_hint))
                    if (imageModelOptions.isEmpty()) {
                        ComposerMenuNoteRow(stringResource(R.string.model_picker_empty))
                    }
                    val qualifiedMatch = videoModelOverride != null &&
                        imageModelOptions.any {
                            formatModelRef(it.providerId, it.model) == videoModelOverride
                        }
                    imageModelOptions.forEach { option ->
                        val stored = formatModelRef(option.providerId, option.model)
                        ComposerMenuChoiceRow(
                            title = option.model,
                            desc = option.providerName,
                            selected = if (qualifiedMatch) {
                                stored == videoModelOverride
                            } else {
                                videoModelOverride != null && option.model == videoModelOverride
                            },
                            onClick = {
                                onSetVideoModel(stored)
                                onExpandedChange(false)
                            }
                        )
                    }
                }
            }
        }
    }
}

/** 一级菜单行：图标 + 标题 + 右侧当前值，可带勾选或进入二级的箭头。 */
@Composable
private fun ComposerMenuEntry(
    icon: ImageVector,
    title: String,
    value: String,
    trailing: ComposerMenuTrailing? = null,
    indented: Boolean = false,
    onClick: () -> Unit
) {
    DropdownMenuItem(
        modifier = if (indented) Modifier.padding(start = Spacing.lg) else Modifier,
        text = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = value,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        },
        leadingIcon = { Icon(imageVector = icon, contentDescription = null) },
        trailingIcon = when (trailing) {
            ComposerMenuTrailing.Check -> {
                { Icon(Icons.Default.Check, contentDescription = null) }
            }

            ComposerMenuTrailing.Chevron -> {
                { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) }
            }

            ComposerMenuTrailing.ExpandCollapsed -> {
                { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) }
            }

            ComposerMenuTrailing.ExpandExpanded -> {
                {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.rotate(90f)
                    )
                }
            }

            null -> null
        },
        onClick = onClick
    )
}

/** 二级页顶部的返回行，标题就是当前分组名。 */
@Composable
private fun ComposerMenuBackRow(title: String, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text = title, style = MaterialTheme.typography.titleSmall) },
        leadingIcon = {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.common_back)
            )
        },
        onClick = onClick
    )
}

/** 二级页选项：标题 + 说明，选中项打勾。 */
@Composable
private fun ComposerMenuChoiceRow(
    title: String,
    desc: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    DropdownMenuItem(
        text = {
            Column {
                Text(text = title)
                Text(
                    text = desc,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        trailingIcon = if (selected) {
            { Icon(Icons.Default.Check, contentDescription = null) }
        } else null,
        onClick = onClick
    )
}

/** 二级页的说明行：纯文字提示，不承载点击，避免看起来像「禁用项」。 */
@Composable
private fun ComposerMenuNoteRow(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.sm)
    )
}

private val ToolTransportPreference.titleRes: Int
    get() = when (this) {
        ToolTransportPreference.AUTO -> R.string.composer_search_transport_auto
        ToolTransportPreference.LOCAL_FUNCTIONS -> R.string.composer_search_transport_local
        ToolTransportPreference.PROVIDER_NATIVE -> R.string.composer_search_transport_native
    }

private val ToolTransportPreference.descRes: Int
    get() = when (this) {
        ToolTransportPreference.AUTO -> R.string.composer_search_transport_auto_desc
        ToolTransportPreference.LOCAL_FUNCTIONS -> R.string.composer_search_transport_local_desc
        ToolTransportPreference.PROVIDER_NATIVE -> R.string.composer_search_transport_native_desc
    }

private val PerfMode.titleRes: Int
    get() = when (this) {
        PerfMode.FAST -> R.string.perfmode_fast
        PerfMode.GENTLE -> R.string.perfmode_gentle
        PerfMode.SLOW -> R.string.perfmode_slow
    }

private val PerfMode.descRes: Int
    get() = when (this) {
        PerfMode.FAST -> R.string.perfmode_fast_desc
        PerfMode.GENTLE -> R.string.perfmode_gentle_desc
        PerfMode.SLOW -> R.string.perfmode_slow_desc
    }

/** 输入面板中的附件入口；动作名称只通过无障碍语义暴露，不显示文字。 */
@Composable
private fun PlusButton(
    enabled: Boolean,
    active: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    compact: Boolean = false
) {
    CircleAction(
        icon = Icons.Default.Add,
        contentDescription = contentDescription,
        onClick = onClick,
        enabled = enabled,
        active = active,
        indicator = active,
        compact = compact
    )
}

/** 引用内容保留摘要，不再显示“引用你/引用 AI”等装饰性标签。 */
@Composable
private fun QuoteStrip(quote: QuotedMessage, onClear: () -> Unit) {
    val fromMe = quote.role == ROLE_USER
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(Radius.md)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Spacing.sm, top = Spacing.xs, bottom = Spacing.xs, end = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Icon(
                imageVector = Icons.Default.FormatQuote,
                contentDescription = null,
                tint = if (fromMe) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary
            )
            Text(
                text = quote.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onClear, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.chat_quote_remove),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 待发送队列：隐藏冗余标题文字，只保留队列图标、消息摘要与可访问的清空/移除动作。
 * 队列仍只展示当前会话的内存队列，不承诺进程被杀后保留。
 */
@Composable
private fun QueuedStrip(
    items: List<QueuedMessage>,
    onRemove: (Int) -> Unit,
    onClearAll: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(Radius.md)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.sm, top = Spacing.xs, bottom = 0.dp, end = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = stringResource(R.string.chat_queue_title, items.size),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(Spacing.xs))
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = onClearAll, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = stringResource(R.string.chat_queue_clear),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            items.forEachIndexed { index, item ->
                key(item.sessionId, item.text, item.attachments.size, index) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = Spacing.sm, top = 0.dp, bottom = Spacing.xs, end = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .height(18.dp)
                            .clip(RoundedCornerShape(Radius.sm))
                            .background(MaterialTheme.colorScheme.primary)
                    )
                    Spacer(modifier = Modifier.size(Spacing.sm))
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { onRemove(index) }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.chat_queue_remove),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                }
            }
        }
    }
}
