package com.mobileagent.ui.chat

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.decodeWireToolCalls

/**
 * AgentRunner 在中间轮只发工具调用、没吐正文时落库的占位符
 * （见 AgentRunner 里 `content = outcome.content.ifBlank { RUN_PLACEHOLDER_CONTENT }`）。
 * 这是内部状态，渲染时必须当作「这一步没说话」，不能显示给用户。
 *
 * 常量定义在 `agent` 层（[com.mobileagent.agent.RUN_PLACEHOLDER_CONTENT]），
 * ui 层引用它而不是各写一份字面量——两处字面量靠人工对齐迟早漂移。
 */
const val RUN_PLACEHOLDER_CONTENT: String = com.mobileagent.agent.RUN_PLACEHOLDER_CONTENT

/** 聊天列表的一个显示项。 */
sealed interface ChatItem {
    /** LazyColumn 的稳定 key：用户消息按自身 id，助手一组按组内首条 id。 */
    val key: String

    /** 组内首条消息 id：滚动定位、组级删除都从它开始。 */
    val anchorId: Long

    /** 末条消息的正文长度：流式输出时靠它判断「内容在长」，条数不变也要跟着滚。 */
    val lastContentLength: Int

    /** 该显示项是否包含某条消息（含工具消息）。搜索定位用。 */
    fun containsId(id: Long): Boolean
}

/** 一条用户消息，独占一个气泡。 */
data class UserItem(val message: MessageEntity) : ChatItem {
    override val key: String get() = "u-${message.id}"
    override val anchorId: Long get() = message.id
    override val lastContentLength: Int get() = message.content.length
    override fun containsId(id: Long): Boolean = message.id == id
}

/**
 * 一次提问产生的连续 assistant 消息（若干中间轮 + 最终回答），合并成一个气泡。
 *
 * AgentRunner 每个中间轮都会单独 insert 一条 assistant 消息，逐条渲染时
 * 一次提问会冒出 N 个带头像/模型名/耗时的大气泡。合并后这些消息降级成
 * 气泡内的分段，外壳（头像、模型、时间、聚合 meta）只画一次。
 */
data class AssistantRun(val messages: List<MessageEntity>) : ChatItem {
    override val key: String get() = "a-$anchorId"
    override val anchorId: Long get() = messages.first().id
    override val lastContentLength: Int get() = messages.last().content.length
    override fun containsId(id: Long): Boolean = messages.any { it.id == id }

    /** 最终回答：仅当时间序最后一条助手消息不带工具调用时才算最终回答，不向前倒扫更早的过渡轮。 */
    val finalMessage: MessageEntity?
        get() = messages.lastOrNull()?.takeIf { !MessageGrouping.isIntermediate(it) }

    /** 中间轮（不含最终回答）。 */
    val intermediateRounds: List<MessageEntity>
        get() {
            val finalId = finalMessage?.id ?: return messages
            return messages.filter { it.id != finalId }
        }

    /** 只有一条消息时退化成普通气泡（视觉与合并前完全一致）。 */
    val isSingle: Boolean get() = messages.size == 1

    /** 长按菜单等操作绑定的消息：优先最终回答，异常终止时用最后一条。 */
    val actionTarget: MessageEntity get() = finalMessage ?: messages.last()

    /** 气泡头部显示的模型名：取最后一条非空的（换模型续跑时显示实际用的那个）。 */
    val model: String? get() = messages.lastOrNull { !it.model.isNullOrBlank() }?.model
}

/** 一组助手消息的聚合元信息（token / 耗时求和）。 */
data class RunMeta(
    val promptTokens: Int,
    val completionTokens: Int,
    val durationMs: Long,
    val firstTokenMs: Long,
    val cachedTokens: Int
)

/**
 * 把消息序列整理成聊天列表的显示项（纯逻辑，便于单测）。
 *
 * 规则：
 * - `ROLE_TOOL` 消息不参与显示（工具返回只在气泡内的工具行里展开）。
 * - 用户消息开新项；**连续的 assistant 消息收进同一个 [AssistantRun]**，
 *   由气泡把它们画成一个大气泡内的多个分段。
 * - 单个助手消息 = 单条 [AssistantRun]，显示与逐条气泡一致。
 */
object MessageGrouping {

    /** 按时间正序整理成显示项（顺序不变）。 */
    fun group(messages: List<MessageEntity>): List<ChatItem> {
        val items = mutableListOf<ChatItem>()
        var pending = mutableListOf<MessageEntity>()

        fun flush() {
            if (pending.isNotEmpty()) {
                items += AssistantRun(pending.toList())
                pending = mutableListOf()
            }
        }

        messages.forEach { message ->
            when (message.role) {
                ROLE_TOOL -> Unit
                ROLE_USER -> {
                    flush()
                    items += UserItem(message)
                }

                else -> pending += message
            }
        }
        flush()
        return items
    }

    /**
     * 当前对话末尾真正处于活跃轮次的助手消息：忽略末尾的 `ROLE_TOOL` 回执，
     * 但若最后一条非工具消息是 `ROLE_USER`（新提问刚发出、本轮助手占位尚未落库），
     * 则返回 null，避免把上一轮已完成气泡误判为当前运行中的气泡。
     */
    fun activeTrailingAssistant(messages: List<MessageEntity>): MessageEntity? =
        messages.lastOrNull { it.role != ROLE_TOOL }?.takeIf { it.role == ROLE_ASSISTANT }

    /** 该 assistant 消息是否带工具调用（即中间轮，回答还没结束）。 */
    fun isIntermediate(message: MessageEntity): Boolean =
        message.role == ROLE_ASSISTANT && decodeWireToolCalls(message.toolCallsJson).isNotEmpty()

    /**
     * 该消息要渲染的正文；占位符与空白都算「这一步没说话」，返回 null。
     *
     * 占位符（[RUN_PLACEHOLDER_CONTENT]）是 AgentRunner 在模型只发工具调用时写死的内部状态，
     * 显示出来只会暴露实现细节。前后空白按 trim 后比较，所以 "(调用工具中)\n" 同样不算。
     */
    fun narrationText(content: String): String? {
        val text = content.trim()
        return text.takeIf { it.isNotEmpty() && it != RUN_PLACEHOLDER_CONTENT }
    }

    /**
     * 一组助手消息的 token / 耗时求和。
     *
     * 中间轮是串行执行的，耗时求和≈整组墙上时间；缺字段按 0 计，
     * 与单条消息全空时的显示保持一致（[com.mobileagent.ui.common.messageMetaLine] 自己决定显示什么）。
     */
    fun runMeta(messages: List<MessageEntity>): RunMeta = RunMeta(
        promptTokens = messages.sumOf { it.promptTokens ?: 0 },
        completionTokens = messages.sumOf { it.completionTokens ?: 0 },
        durationMs = messages.sumOf { it.durationMs ?: 0L },
        firstTokenMs = messages.sumOf { it.firstTokenMs ?: 0L },
        cachedTokens = messages.sumOf { it.cachedTokens ?: 0 }
    )
}
