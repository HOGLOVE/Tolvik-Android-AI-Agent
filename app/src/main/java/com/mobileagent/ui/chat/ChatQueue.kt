package com.mobileagent.ui.chat

import com.mobileagent.data.workspace.Workspace
import com.mobileagent.model.Attachment
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.SessionOverride
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.runOverride

/**
 * 一条「待发送」的消息快照。
 *
 * 固化 text/attachments/quoted：排队期间用户改动同会话的其它内容不影响队列条目。
 * 队列只在内存里，进程被杀即丢失——这是有意的取舍，不要宣称断电也不丢。
 *
 * 1.23.78 起同时固化 [override] / [personaId]：并发下 `drainQueue` / `drainAny` 会派发
 * **别的会话**的条目，若在派发时刻回读界面状态，就会把当前会话的模型、供应商 Key、
 * 助手人格串到这条消息上（同助手多会话并发串模型）。
 */
data class QueuedMessage(
    val sessionId: Long,
    val text: String,
    val attachments: List<Attachment> = emptyList(),
    val quoted: QuotedMessage? = null,
    /** 入队时刻该会话实际生效的覆盖；空 = 继承全局。 */
    val override: SessionOverride = SessionOverride.NONE,
    /** 入队时刻该会话所属助手；null = 查不到归属（默认助手无实体行时可为 -1）。 */
    val personaId: Long? = null,
    /** 入队时刻冻结的工作区快照；续发时沿用，避免排队期间切全局工作区导致串目录。 */
    val workspace: Workspace? = null,
    /** 入队时刻冻结的工作区显示名（纯内存字符串，避免主线程 SAF 查询）。 */
    val workspaceName: String? = null
)

/**
 * 一次发送所需的全部入参：输入框发送与排队续发共用同一份。
 *
 * [text] 已注入引用前缀，[typedText] 是用户原话。
 *
 * 分工（1.21.36）：[text] 只作为本轮请求体（模型要知道用户在引用哪条），
 * 落库/历史/标题一律用 [typedText] —— `runDispatch()` 把 [typedText] 作为
 * `storedText` 传给 `chatRepository.run(...)`，`AgentRunner` 落库用 storedText、
 * 构造本轮 wire 时仍还原成 [text]，所以引用前缀不会污染历史重发。
 */
data class SendPayload(
    val sessionId: Long,
    val typedText: String,
    val text: String,
    val attachments: List<Attachment>,
    val quoted: QuotedMessage?,
    /** 发送时刻该会话实际生效的覆盖；派发侧只用它，不回读界面。 */
    val override: SessionOverride = SessionOverride.NONE,
    /** 发送时刻该会话所属助手；派发侧只用它，不回读活跃助手。 */
    val personaId: Long? = null,
    /** 发送/入队时刻冻结的工作区快照；null 时由派发侧即时捕获当前工作区。 */
    val workspace: Workspace? = null,
    /** 发送/入队时刻冻结的工作区显示名；null 时由派发侧从 baseSettings 解析。 */
    val workspaceName: String? = null
)

/**
 * 由「原始输入 + 引用快照 + 显式会话」构造发送参数，**不读任何 UI 状态**。
 *
 * 抽成纯函数是为了让「排队条目 → 发送参数」这条路能单测覆盖：
 * 队列续发曾经直接回读输入框，而输入框在入队时就被清空，导致排队消息静默丢失。
 */
fun buildSendPayload(
    sessionId: Long,
    typedText: String,
    attachments: List<Attachment>,
    quoted: QuotedMessage?,
    override: SessionOverride = SessionOverride.NONE,
    personaId: Long? = null,
    workspace: Workspace? = null,
    workspaceName: String? = null
): SendPayload {
    val trimmed = typedText.trim()
    return SendPayload(
        sessionId = sessionId,
        typedText = trimmed,
        text = prependQuotedPrefix(
            trimmed,
            buildQuotedPrefix(quoted?.id, quoted?.role, quoted?.summary)
        ),
        attachments = attachments,
        quoted = quoted,
        override = override,
        personaId = personaId,
        workspace = workspace,
        workspaceName = workspaceName
    )
}

/**
 * 一条消息派发时所依赖的会话侧配置快照。
 *
 * [override] 决定本轮的供应商 / 模型 / 思考档 / 执行节奏，[personaId] 决定提示词与工具归属。
 */
data class DispatchConfig(val override: SessionOverride, val personaId: Long?)

/**
 * 采集某会话的派发配置。**必须在入队 / 发送时刻调用，不能等到真正派发。**
 *
 * 为什么不能延后：并发下 `ChatViewModel.drainQueue` / `drainAny` 会派发别的会话排在
 * 队列里的条目，那时回读 `_state` 拿到的是「当前界面会话」的覆盖与活跃助手，结果就是
 * 会话 A 的排队消息用了会话 B 的模型 / Key / 人格。
 *
 * [currentOverride]（当前界面会话的覆盖）只在该会话查不到行时兜底，用于兼容
 * 「新会话的覆盖尚未回写会话表」的瞬态。
 */
fun resolveDispatchConfig(
    sessionId: Long,
    sessions: List<SessionEntity>,
    knownPersonaIds: Map<Long, Long>,
    currentOverride: SessionOverride
): DispatchConfig {
    val session = sessions.firstOrNull { it.id == sessionId }
    val override = session?.runOverride ?: currentOverride
    val personaId = knownPersonaIds[sessionId] ?: session?.personaId
    return DispatchConfig(override, personaId)
}

/** 无正文且无附件的条目不该发送（也不该占着队首，见 ChatViewModel.dispatchOf）。 */
fun SendPayload.isEmpty(): Boolean = typedText.isEmpty() && attachments.isEmpty()

/**
 * 待发送队列的纯逻辑。
 *
 * 为什么不支持真并发：`ChatViewModel` 全局只有一个 `runJob`，真并发要改 `AgentRunner`
 * 的流式落库与状态机，改动面过大。故队列一律 FIFO 逐条发。
 */
object ChatQueue {

    /**
     * 只显示当前会话的待发送条（口径①）：跨会话排队的条目不在本会话的 Composer 里出现。
     * 队列本身仍是全量 FIFO，续发按队首会话走。
     */
    fun visible(queue: List<QueuedMessage>, sessionId: Long?): List<QueuedMessage> =
        if (sessionId == null) emptyList() else queue.filter { it.sessionId == sessionId }

    /**
     * 队列头部条目；空队列返回 null。
     *
     * 1.21.50 起续发改走 [headFor]：全量队首可能属于别的会话，按它续发会把
     * 会话 B 的排队消息当成会话 A 的任务发出去。这里保留给「展示全局队首」之类
     * 的调用方，续发路径不要再用。
     */
    fun head(queue: List<QueuedMessage>): QueuedMessage? = queue.firstOrNull()

    /**
     * 移除队首（已出队发送）。
     *
     * 1.21.50 起续发改走 [headFor] + [dropItem]，避免跨会话串发；本函数保留给
     * 单会话场景的调用方（如测试与批量清空）。
     */
    fun dropHead(queue: List<QueuedMessage>): List<QueuedMessage> = queue.drop(1)

    /**
     * 按会话取队首：返回队列中第一条 [sessionId] 匹配的条目，没有则返回 null。
     *
     * 队列仍是全量 FIFO（便于统一展示/清理），但续发必须以「当前会话的第一条」
     * 为准——否则会话 A 跑完后会把会话 B 早先排在全局队首的消息发出去。
     */
    fun headFor(queue: List<QueuedMessage>, sessionId: Long): QueuedMessage? =
        queue.firstOrNull { it.sessionId == sessionId }

    /**
     * 按条目移除（续发成功后出队，或用户取消某一条）。
     *
     * 用 `indexOf` 定位（data class 等值比较，只移除命中一条），再用
     * `filterIndexed` 重建列表以保留其余条目的相对顺序；找不到就原样返回，
     * 避免空操作把列表身份改掉导致上游误判「有变化」。
     */
    fun dropItem(queue: List<QueuedMessage>, item: QueuedMessage): List<QueuedMessage> {
        val index = queue.indexOf(item)
        if (index < 0) return queue
        return queue.filterIndexed { i, _ -> i != index }
    }

    /** 移除指定下标的条目（用户点 × 取消单条）。 */
    fun removeAt(queue: List<QueuedMessage>, index: Int): List<QueuedMessage> {
        if (index < 0 || index >= queue.size) return queue
        return queue.filterIndexed { i, _ -> i != index }
    }

    /** 按当前会话可见下标精确移除对应条目（即使连续排队两条完全相同的消息也不会误删前一条）。 */
    fun removeVisibleAt(queue: List<QueuedMessage>, sessionId: Long?, visibleIndex: Int): List<QueuedMessage> {
        if (visibleIndex < 0) return queue
        var seen = 0
        val globalIndex = queue.indexOfFirst { msg ->
            val matches = sessionId == null || msg.sessionId == sessionId
            if (!matches) false else (seen++ == visibleIndex)
        }
        return if (globalIndex < 0) queue else removeAt(queue, globalIndex)
    }

    /** 追加到队尾。 */
    fun append(queue: List<QueuedMessage>, message: QueuedMessage): List<QueuedMessage> = queue + message

    /**
     * 出队后是否必须先切换会话：队首所属会话 ≠ 当前会话时为 true，
     * 这样切页后用户能看见自己那句话得到回复。
     */
    fun needsSessionSwitch(queue: List<QueuedMessage>, currentSessionId: Long?): Boolean {
        val head = head(queue) ?: return false
        return head.sessionId != currentSessionId
    }

    /** 队列非空时应自动续发（任务结束/报错/用户点停止，三条路径都算）。 */
    fun shouldDrain(queue: List<QueuedMessage>): Boolean = queue.isNotEmpty()

    /** 未配置 API Key 时不能发送：此时若出队，消息会白丢。 */
    fun canSend(configured: Boolean): Boolean = configured
}

/**
 * 输入预算超限错误的识别口径（错误横幅「降档重试」按钮的显示判据）。
 *
 * 只认 AgentRunner 抛出的预算文案关键词，不按异常类型判断——错误经 `humanizeError`
 * 后只剩字符串，401/429 之类的可重试错误不该出现「降档重试」。
 */
fun isInputBudgetExceededError(message: String?): Boolean =
    message?.contains("超过模型输入预算") == true

/**
 * 「降档重试」要把会话思考档位调到哪一档：比当前低一档，已是最低档返回 null。
 *
 * 与 AgentRunner 的 wire 降档链保持一致（max→high→medium→low）；OFF 与 low 的输出预留
 * 同档（[com.mobileagent.agent.RequestBudget.outputReserveFor]），再降不释放预算，不降。
 */
fun lowerThinkingLevel(level: ThinkingLevel?): ThinkingLevel? = when (level) {
    ThinkingLevel.MAX -> ThinkingLevel.HIGH
    ThinkingLevel.HIGH -> ThinkingLevel.MEDIUM
    ThinkingLevel.MEDIUM -> ThinkingLevel.LOW
    else -> null
}
