package com.mobileagent.ui.chat.components

/** Composer 的可见布局状态；运行中空闲时单独使用紧凑态，发送/停止仍然可用。 */
internal enum class ComposerExpansionState {
    COLLAPSED,
    EXPANDING,
    EXPANDED,
    COLLAPSING,
    RUNNING_COMPACT
}

/**
 * 纯状态决策，与 Compose、键盘控制和 ChatViewModel 解耦，便于回归测试。
 * 持久内容（草稿、附件、引用、队列、语音反馈）始终优先于用户收起请求。
 */
internal fun resolveComposerExpansionState(
    hasPersistentContent: Boolean,
    collapseRequested: Boolean,
    imeVisible: Boolean,
    inputFocused: Boolean,
    plusPanelOpen: Boolean,
    optionsOpen: Boolean,
    running: Boolean
): ComposerExpansionState = when {
    hasPersistentContent -> ComposerExpansionState.EXPANDED
    collapseRequested -> {
        if (imeVisible || inputFocused) ComposerExpansionState.COLLAPSING
        else if (running) ComposerExpansionState.RUNNING_COMPACT
        else ComposerExpansionState.COLLAPSED
    }
    imeVisible || inputFocused || plusPanelOpen || optionsOpen -> ComposerExpansionState.EXPANDED
    running -> ComposerExpansionState.RUNNING_COMPACT
    else -> ComposerExpansionState.COLLAPSED
}


/**
 * 系统键盘 Insets 开始向下收缩时，是否立即收起空输入栏。
 * 比等待 isImeVisible=false 更早，能让输入栏高度变化与系统 IME 退场动画同步。
 */
internal fun shouldCollapseComposerOnImeAnimation(
    previousImeBottom: Int,
    currentImeBottom: Int,
    hasPersistentContent: Boolean,
    auxiliaryPanelOpen: Boolean
): Boolean = previousImeBottom > 0 &&
    currentImeBottom < previousImeBottom &&
    !hasPersistentContent &&
    !auxiliaryPanelOpen

/** 仅当输入栏为空且当前处于展开态时，才响应聊天区域的外部触摸并自动收起。 */
internal fun shouldAutoCollapseComposerOnOutsideInteraction(
    hasPersistentContent: Boolean,
    isExpanded: Boolean
): Boolean = !hasPersistentContent && isExpanded

/** COLLAPSING 是键盘退场中的过渡标记，但 Composer 视觉上应立即收起。 */
internal fun isComposerVisuallyExpanded(state: ComposerExpansionState): Boolean =
    state == ComposerExpansionState.EXPANDING || state == ComposerExpansionState.EXPANDED

/**
 * Composer 的唯一主操作：
 * - 执行中且输入为空 → 暂停（优先于一切）；
 * - 有可发送内容（文本或附件）→ 发送；
 * - 空闲且输入为空 → 语音（长按说话、松开结束）；
 * - 仅剩余不可发送场景（如会话尚未就绪）→ 禁用。
 */
internal enum class ComposerPrimaryAction {
    PAUSE,
    SEND,
    DISABLED,
    VOICE
}

internal fun resolveComposerPrimaryAction(
    running: Boolean,
    hasSendableContent: Boolean,
    enabled: Boolean
): ComposerPrimaryAction = when {
    running && !hasSendableContent -> ComposerPrimaryAction.PAUSE
    hasSendableContent && enabled -> ComposerPrimaryAction.SEND
    !running && enabled -> ComposerPrimaryAction.VOICE
    else -> ComposerPrimaryAction.DISABLED
}
