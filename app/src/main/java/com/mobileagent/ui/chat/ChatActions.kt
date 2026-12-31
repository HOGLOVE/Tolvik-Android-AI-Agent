package com.mobileagent.ui.chat

import android.net.Uri
import androidx.compose.runtime.Immutable
import com.mobileagent.agent.ToolDecision
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.PerfMode
import com.mobileagent.model.ToolTransportPreference
import java.io.File

/**
 * 聊天界面交互回调集合（从 [ChatScreen] 抽出）。
 */
@Immutable
data class ChatActions(
    // 输入、发送与语音
    val onInputChange: (String) -> Unit,
    val onSend: () -> Unit,
    val onStop: () -> Unit,
    val onAttach: (List<Uri>) -> Unit,
    val onRemoveAttachment: (Int) -> Unit,
    val onTranscribeVoice: (File, Long?) -> Unit,
    val onClearQuote: () -> Unit,
    val onQuoteLastReply: () -> Unit = {},
    /** 取消一条「待发送」（点待发送条上的 ×）。 */
    val onRemoveQueued: (Int) -> Unit = {},
    /** 清空「待发送」队列。 */
    val onClearQueue: () -> Unit = {},
    /** 从快捷提示词面板里选了一条：把正文插入输入框光标处（不发送）。 */
    val onInsertPrompt: (String) -> Unit = {},
    /** 「＋」→ 提示词：面板里点「管理」时跳设置。 */
    val onManagePrompts: () -> Unit = {},
    // 会话与导航
    val onNewSession: () -> Unit,
    val onSelectSession: (Long) -> Unit,
    val onDeleteSession: (Long) -> Unit,
    val onContinueWithContext: (Long) -> Unit,
    val onResumeInterrupted: (Long) -> Unit = onContinueWithContext,
    val onToggleSidebar: () -> Unit,
    val onDismissError: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenAssistant: () -> Unit,
    val onOpenTerminal: () -> Unit,
    val onOpenTokenStats: () -> Unit,
    val onOpenFavorites: () -> Unit,
    val onOpenSearch: () -> Unit,
    val onCompareBranch: (Long) -> Unit,
    /** 抽屉长按菜单「重新生成标题」：overwriteUserTitle 为 true 时允许覆盖人工标题。 */
    val onRegenerateTitle: (Long, Boolean) -> Unit,
    val onLoadEarlier: () -> Unit,
    val onScrolledToMessage: () -> Unit,
    // 消息操作
    val onCopyMessage: (MessageEntity) -> Unit,
    val onDeleteMessage: (MessageEntity) -> Unit,
    val onRegenerate: (MessageEntity) -> Unit,
    val onResolveConfirmation: (ToolDecision) -> Unit,
    val onSpeakMessage: (MessageEntity) -> Unit,
    val onEditMessage: (MessageEntity, String) -> Unit,
    val onShareMessage: (MessageEntity) -> Unit,
    val onBranchMessage: (MessageEntity) -> Unit,
    val onFavoriteMessage: (MessageEntity) -> Unit,
    val onWebViewMessage: (MessageEntity) -> Unit,
    val onQuoteMessage: (MessageEntity) -> Unit,
    // 选择器、模式与会话级覆盖
    val onOpenWorkspacePicker: () -> Unit,
    val onOpenModelPicker: () -> Unit,
    val onToggleSearch: () -> Unit,
    val onToolTransportPreferenceChange: (ToolTransportPreference) -> Unit,
    val onOpenThinkingPicker: () -> Unit,
    /** 切换执行节奏档位（输入栏慢速开关的 Popup 里选）。 */
    val onPerfModeChange: (PerfMode) -> Unit = {},
    /** 选择会话级图像模型（存储串：`providerId@model` 或纯模型名）。 */
    val onSetImageModel: (String) -> Unit = {},
    /** 清除会话级图像模型覆盖 → 继承全局。 */
    val onClearImageModelOverride: () -> Unit = {},
    /** 选择会话级视频模型（存储串：`providerId@model` 或纯模型名）。 */
    val onSetVideoModel: (String) -> Unit = {},
    /** 清除会话级视频模型覆盖 → 继承全局。 */
    val onClearVideoModelOverride: () -> Unit = {},
    /** 终止单个子代理（1.19.3）：只砍这一个，主对话继续。 */
    val onKillSubAgent: (Long) -> Unit = {},
    /** 输入预算超限错误横幅上的「降档重试」：把会话思考档位降一档后重发上一条提问。 */
    val onRetryLowerThinking: () -> Unit = {}
)
