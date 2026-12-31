package com.mobileagent.ui.chat

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.mobileagent.R
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.util.mergePromptIntoInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 聊天消息交互动作协作者（从 [ChatViewModel] 抽出）。
 *
 * 集中承载：复制、组级删除、引用消息与快捷提示插入。
 */
internal class ChatMessageActionsDelegate(
    private val app: Application,
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ChatUiState>,
    private val repository: ChatRepository,
    private val str: (Int, Array<out Any>) -> String,
    private val cancelSessionRunAndJoin: suspend (Long) -> Unit
) {
    fun copyMessage(message: MessageEntity) {
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        runCatching {
            clipboard?.setPrimaryClip(ClipData.newPlainText("message", message.content))
        }
    }

    /**
     * 组级删除的起点：一次提问产生的助手消息已合并成一个气泡，删最终回答时
     * 必须从组内首条开始删，否则中间轮会变成没有回答的孤儿气泡。
     */
    private fun deleteAnchorId(message: MessageEntity): Long {
        if (message.role != ROLE_ASSISTANT) return message.id
        val anchor = MessageGrouping.group(state.value.messages)
            .filterIsInstance<AssistantRun>()
            .firstOrNull { it.containsId(message.id) }
            ?.anchorId
        return anchor ?: message.id
    }

    fun deleteMessage(message: MessageEntity) {
        val sessionId = message.sessionId
        scope.launch {
            // 工具调用记录引用助手消息；先中断并等待整轮会话结束，避免执行中的工具继续写已删除消息。
            cancelSessionRunAndJoin(sessionId)
            // 删除该消息及其之后的全部消息（避免留下断链的工具调用记录）
            repository.deleteMessagesFrom(sessionId, deleteAnchorId(message))
            repository.touchSession(sessionId)
        }
    }

    fun quoteMessage(message: MessageEntity) {
        state.update {
            it.copy(
                quoted = QuotedMessage(
                    id = message.id,
                    role = message.role,
                    summary = normalizeQuotedSummary(message.content)
                )
            )
        }
    }

    fun clearQuote() {
        state.update { it.copy(quoted = null) }
    }

    fun quoteLastReply() {
        val lastAssistant = state.value.messages.lastOrNull { it.role == ROLE_ASSISTANT }
        if (lastAssistant == null) {
            state.update { it.copy(error = str(R.string.chat_quote_no_reply, emptyArray())) }
            return
        }
        quoteMessage(lastAssistant)
    }

    fun insertPrompt(body: String) {
        if (body.isBlank()) return
        state.update { it.copy(input = mergePromptIntoInput(it.input, body)) }
    }
}
