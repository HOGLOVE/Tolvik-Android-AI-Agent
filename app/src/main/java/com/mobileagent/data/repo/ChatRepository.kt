package com.mobileagent.data.repo

import com.mobileagent.data.task.TaskCheckpoint
import com.mobileagent.data.task.TaskSnapshot
import com.mobileagent.data.task.TaskSnapshots
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.data.task.isRecoverableStatus
import com.mobileagent.data.task.renderCheckpointForModel
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.TaskStateDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.data.db.likeContainsPattern
import com.mobileagent.model.DEFAULT_PERSONA_ID
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.SESSION_KIND_USER
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.SessionOverride
import com.mobileagent.model.TASK_INTERRUPTED
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.model.ToolCallEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf

class ChatRepository(
    private val sessionDao: SessionDao,
    private val messageDao: MessageDao,
    private val toolCallDao: ToolCallDao,
    /** 任务状态 DAO（1.21.34）：null = 不启用新恢复路径（单测默认）。 */
    private val taskStateDao: TaskStateDao? = null,
    /** 多步写的事务入口（1.23.13）：默认直通（单测），生产注入 [RoomTransactionRunner]。 */
    private val transactionRunner: TransactionRunner = TransactionRunner.Direct
) {

    /**
     * 抽屉用：只观察某个助手名下的会话。传 -1 即「默认助手」桶（它没有实体行，但合法）。
     * 以前是 observeAll()，那样切助手后抽屉里会混进别个助手的会话。
     */
    fun observeSessions(personaId: Long): Flow<List<SessionEntity>> =
        sessionDao.observeByPersona(personaId)

    fun observeMessages(sessionId: Long, limit: Int = MESSAGE_PAGE): Flow<List<MessageEntity>> =
        messageDao.observeRecent(sessionId, limit)

    suspend fun messageCount(sessionId: Long): Int = messageDao.countBySession(sessionId)

    /** 比某条消息更晚的消息数（用于按目标消息开窗口后定位）。 */
    suspend fun messageCountAfter(sessionId: Long, createdAt: Long, id: Long): Int =
        messageDao.countAfter(sessionId, createdAt, id)

    fun observeToolCalls(messageId: Long): Flow<List<ToolCallEntity>> =
        toolCallDao.observeByMessage(messageId)

    fun observeToolCallsForSession(sessionId: Long): Flow<List<ToolCallEntity>> =
        toolCallDao.observeBySession(sessionId)

    /**
     * 观察当前会话的活跃任务状态（步骤表实时刷新）。
     * taskStateDao 为 null 表示未启用任务状态层（子代理/单测默认），此时给一条恒为 null 的流，
     * 让调用方无需判空——否则 UI 层会多出一个「有没有任务层」的分支。
     */
    fun observeActiveTaskState(sessionId: Long): Flow<TaskStateEntity?> =
        taskStateDao?.observeActiveBySession(sessionId) ?: flowOf(null)

    /**
     * 新建会话并绑定到当时的助手。personaId 取「此刻的活跃助手」——由调用方传入，
     * 仓库不去读 prefs，避免同一 createSession 在不同入口拿到不同时机的值。
     */
    suspend fun createSession(title: String, personaId: Long = DEFAULT_PERSONA_ID): Long {
        val now = System.currentTimeMillis()
        return sessionDao.insert(
            SessionEntity(title = title, createdAt = now, updatedAt = now, personaId = personaId)
        )
    }

    suspend fun getSession(id: Long): SessionEntity? = sessionDao.findById(id)

    /**
     * 写入会话级运行配置覆盖（1.23.42）。
     * 空 [override] 即清除全部覆盖、回到继承全局。
     */
    suspend fun updateRunOverrides(sessionId: Long, override: SessionOverride) {
        sessionDao.updateRunOverrides(
            id = sessionId,
            providerId = override.providerId,
            model = override.model,
            thinking = override.thinkingLevel?.name,
            perf = override.perfMode?.name,
            imageModel = override.imageModel,
            videoModel = override.videoModel
        )
    }

    /** 记忆未提炼区间游标：0 表示这段会话还没提炼过任何消息。 */
    suspend fun memoryCursor(sessionId: Long): Long = sessionDao.findById(sessionId)?.memoryCursorId ?: 0L

    suspend fun setMemoryCursor(sessionId: Long, cursorId: Long) {
        if (cursorId > 0L) sessionDao.updateMemoryCursor(sessionId, cursorId)
    }

    suspend fun deleteSession(id: Long) {
        transactionRunner.run {
            // 1.23.108（批次 B-4，DB v38）：先连带清掉本会话名下的子代理会话。
            //
            // 顺序不能反：子代理会话的 parentSessionId 指向本会话，若先删了父行，
            // 再按 parentSessionId 反查就查不到任何东西，子会话会永久残留
            // （抽屉按 kind='user' 过滤看不到它们，清理器又只按条数保留最近 N 条）。
            //
            // 也不依赖 ON DELETE CASCADE：messages 表虽然声明了级联，但 Room 默认
            // 不开启 PRAGMA foreign_keys，实际不会触发。所以这里显式「先删消息、
            // 再删会话行」，与 SubAgentSessionPruner 的既有做法保持一致。
            val childIds = sessionDao.idsByParent(id)
            if (childIds.isNotEmpty()) {
                childIds.chunked(500).forEach { batch ->
                    toolCallDao.deleteBySessionIds(batch)
                    messageDao.deleteBySessionIds(batch)
                    sessionDao.deleteByIds(batch)
                }
            }
            // 父会话自己的消息与工具调用记录同样要显式删：Room 默认不开启外键强制，
            // 先清 tool_calls（按 messages 反查）再清 messages 与 session，避免留下孤儿行。
            toolCallDao.deleteBySessionIds(listOf(id))
            messageDao.deleteBySessionIds(listOf(id))
            sessionDao.delete(id)
            // task_states 没有外键，不会随会话级联删除；不清的话会永久残留，
            // 备份恢复后会话 id 被复用时还会把旧任务状态块注入到别的会话（1.23.13）。
            // 父会话与子代理会话合并按 500 条分批删除，避免 N 次逐行 DELETE。
            (listOf(id) + childIds).chunked(500).forEach { batch ->
                taskStateDao?.deleteBySessionIds(batch)
            }
        }
    }

    /** 启动时清存量孤儿任务状态（会话已删、任务状态还在）。返回清掉的行数。 */
    suspend fun purgeOrphanTaskStates(): Int = taskStateDao?.deleteOrphans() ?: 0

    /** 启动时清存量孤儿工具调用记录（对应消息已删、tool_calls 还在）。返回清掉的行数。 */
    suspend fun purgeOrphanToolCalls(): Int = toolCallDao.deleteOrphans()

    /**
     * 手动清理全部子代理会话（1.23.108，批次 B-4）。
     *
     * 与 [SubAgentSessionPruner] 的区别：那个是**自动**保底（每次 spawn 后保留最近 N 条），
     * 这个是用户在设置页主动点的**全清**。两者不互相替代——自动清理保证不无界增长，
     * 手动入口让用户能立刻回收「我不想留任何子代理痕迹」。
     *
     * 顺序同 [deleteSession]：先删消息再删会话。Room 默认不开启外键强制，
     * `ON DELETE CASCADE` 不会真的带走消息，不显式删就是一堆孤儿行。
     *
     * @return (删除的会话数, 删除的消息数)
     */
    suspend fun deleteAllSubAgentSessions(): Pair<Int, Int> {
        var sessions = 0
        var messages = 0
        transactionRunner.run {
            val ids = sessionDao.allSubAgentIds()
            if (ids.isNotEmpty()) {
                ids.chunked(500).forEach { batch ->
                    toolCallDao.deleteBySessionIds(batch)
                    messages += messageDao.deleteBySessionIds(batch)
                    sessions += sessionDao.deleteByIds(batch)
                    taskStateDao?.deleteBySessionIds(batch)
                }
            }
        }
        return sessions to messages
    }

    /** 子代理会话总数（设置页入口的副标题用）。 */
    suspend fun countSubAgentSessions(): Int = sessionDao.countOfKind(SESSION_KIND_SUBAGENT)

    suspend fun deleteMessagesAfter(sessionId: Long, messageId: Long) {
        transactionRunner.run {
            val now = System.currentTimeMillis()
            toolCallDao.deleteAfterMessage(sessionId, messageId)
            messageDao.deleteAfter(sessionId, messageId)
            taskStateDao?.interruptFromMessage(
                sessionId = sessionId,
                fromMessageId = messageId + 1L,
                status = TASK_INTERRUPTED,
                now = now
            )
            invalidateSummaryAndCursor(sessionId, fromMessageId = messageId + 1L)
            sessionDao.touch(sessionId, now)
        }
    }

    /** 全库消息的附件 JSON（供附件垃圾回收收集引用）。 */
    suspend fun allAttachmentsJson(): List<String?> = messageDao.allAttachmentsJson()

    /** 删除 messageId 及其之后的全部消息（含该条本身）。 */
    suspend fun deleteMessagesFrom(sessionId: Long, messageId: Long) {
        transactionRunner.run {
            val now = System.currentTimeMillis()
            toolCallDao.deleteFromMessage(sessionId, messageId)
            messageDao.deleteFrom(sessionId, messageId)
            taskStateDao?.interruptFromMessage(
                sessionId = sessionId,
                fromMessageId = messageId,
                status = TASK_INTERRUPTED,
                now = now
            )
            invalidateSummaryAndCursor(sessionId, fromMessageId = messageId)
            sessionDao.touch(sessionId, now)
        }
    }

    private suspend fun invalidateSummaryAndCursor(sessionId: Long, fromMessageId: Long) {
        val session = sessionDao.findById(sessionId) ?: return
        val upToId = session.summaryUpToId
        if (upToId != null && upToId >= fromMessageId) {
            sessionDao.updateSummary(sessionId, null, null)
        }
        val maxCursor = (fromMessageId - 1L).coerceAtLeast(0L)
        if (session.memoryCursorId > maxCursor) {
            sessionDao.updateMemoryCursor(sessionId, maxCursor)
        }
    }

    suspend fun touchSession(sessionId: Long) =
        sessionDao.touch(sessionId, System.currentTimeMillis())

    /**
     * 进程重启后对账：把「早于本次启动」的残留 streaming 助手消息收尾。
     *
     * 生成中的消息只活在 runJob 协程里，进程被杀时 AgentRunner 的收尾代码根本没机会执行，
     * 那些消息就永远停在 STATUS_STREAMING —— 界面上一直显示「…」，也不会被
     * [com.mobileagent.data.task.TaskSnapshots.isInterrupted] 认成未完成任务。
     * 这里补上收尾，写入的正文与中断标记一致，因此「带到当前会话继续」也能识别。
     *
     * 语义是「早于本次进程启动」而不是「早于当前时刻」：正在运行的任务不受影响。
     * @param appStartedAt 本次进程启动时刻（调用方固定传启动瞬间的那一次取值）
     * @return 收尾的条数
     */
    suspend fun reconcileStaleStreaming(appStartedAt: Long): Int {
        val stale = messageDao.findStaleStreaming(appStartedAt)
        if (stale.isEmpty()) return 0
        transactionRunner.run {
            stale.forEach { message ->
                messageDao.update(
                    message.copy(
                        content = TaskSnapshots.INTERRUPTED_MARKER,
                        status = STATUS_ERROR
                    )
                )
            }
        }
        return stale.size
    }

    suspend fun lastAssistantContent(sessionId: Long): String? =
        messageDao.lastContentByRole(sessionId, ROLE_ASSISTANT)

    /** 最后一条助手消息的状态；null 表示还没有助手消息。 */
    suspend fun lastAssistantStatus(sessionId: Long): String? =
        messageDao.lastStatusByRole(sessionId, ROLE_ASSISTANT)

    suspend fun findLastUserMessageBefore(sessionId: Long, messageId: Long): MessageEntity? =
        messageDao.lastByRoleBefore(sessionId, ROLE_USER, messageId)

    /**
     * 人工改名。DB v35 起同时写 titleState/titleSource = 'user'，
     * 之后任何自动命名都盖不掉它（见 [commitAutoTitle] 的 WHERE 条件）。
     */
    suspend fun renameSession(id: Long, title: String) =
        sessionDao.rename(id, title, System.currentTimeMillis())

    /**
     * 抢占一次自动命名机会（DB v35）。返回 true 表示本次抢到，可以调模型生成标题。
     *
     * [expectedState] / [expectedAttempts] 必须是调用方读到的旧值：任何并发方（另一轮对话、
     * 同轮重复回调、用户刚手动改名）改动过这两列，这里都会返回 false。
     */
    suspend fun claimTitleAttempt(
        sessionId: Long,
        expectedState: String,
        expectedAttempts: Int
    ): Boolean = sessionDao.claimTitleAttempt(sessionId, expectedState, expectedAttempts) > 0

    /**
     * 提交自动生成的标题（DB v35）：写 title + titleState='done' + titleSource=[source]。
     * 返回 false 表示期间标题已被用户改走（titleSource='user'），本次写入被拒。
     *
     * [allowUserOverride] 只在「用户在二次确认弹窗里点了覆盖人工标题」时传 true；
     * 自动命名链路一律用默认 false，人工标题照旧不可被自动覆盖。
     */
    suspend fun commitAutoTitle(
        sessionId: Long,
        title: String,
        source: String,
        allowUserOverride: Boolean = false
    ): Boolean = sessionDao.commitAutoTitle(
        sessionId, title, source, System.currentTimeMillis(), allowUserOverride
    ) > 0

    /** 标记自动命名失败（pending → failed），之后该会话不再自动重试。 */
    suspend fun markTitleFailed(sessionId: Long) = sessionDao.markTitleFailed(sessionId)

    /**
     * 重置自动命名状态（用户手动「重新生成标题」入口，1.23.82）：pending + attempts=0。
     * 返回 1 表示已重置；返回 0 表示该会话标题是人工命名的（titleSource='user'）被拒。
     * [allowUserOverride]=true（用户确认覆盖）时才允许重置人工命名的会话。
     */
    suspend fun resetTitleForRegeneration(sessionId: Long, allowUserOverride: Boolean = false): Int =
        sessionDao.resetTitleForRegeneration(sessionId, allowUserOverride)

    /** 条件自动改名；标题已被用户改过时返回 false，不覆盖人工命名。 */
    suspend fun renameSessionIfTitleMatches(
        id: Long,
        expectedTitle: String,
        newTitle: String
    ): Boolean = sessionDao.renameIfTitleMatches(
        id, expectedTitle, newTitle, System.currentTimeMillis()
    ) > 0

    /** 全库模糊搜索消息内容（按时间倒序）。 */
    suspend fun searchMessages(query: String, limit: Int = 50): List<MessageEntity> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        return messageDao.search(likeContainsPattern(trimmed), limit)
    }

    /** 某个会话的全部消息（按时间正序）。 */
    suspend fun sessionMessages(sessionId: Long): List<MessageEntity> = messageDao.bySession(sessionId)

    /**
     * 某个会话的未完成任务快照；该会话不是「被手动停止」状态时返回 null。
     * 供分享入口带入上下文、recall_task 工具读取用。
     */
    suspend fun taskTail(sessionId: Long): TaskSnapshot? {
        val session = sessionDao.findById(sessionId) ?: return null
        return taskTailForSession(session)
    }

    private suspend fun taskTailForSession(session: SessionEntity): TaskSnapshot? {
        val sessionId = session.id
        // 新路径（1.21.34）：有任务状态记录且可恢复 → 用结构化检查点渲染（信息密度高、不随历史裁剪失真）
        taskStateDao?.latestBySession(sessionId)?.let { ts ->
            if (isRecoverableStatus(ts.status)) {
                val cpText = TaskCheckpoint.decode(ts.checkpointJson)?.let { cp ->
                    renderCheckpointForModel(cp)
                    } ?: buildString {
                        append("以下是一次未完成任务的结构化状态，请接着推进。\n")
                        append("任务目标：").append(ts.goal.take(2000)).append('\n')
                        TaskStateBlock.parseSteps(ts.planJson).takeIf { it.isNotEmpty() }?.let { steps ->
                            append("步骤：\n")
                            steps.forEach { s ->
                                append(if (s.status == "done") "✓ " else "· ").append(s.desc.take(120)).append('\n')
                            }
                        }
                        TaskStateBlock.parseConstraints(ts.constraintsJson).takeIf { it.isNotEmpty() }?.let { cs ->
                            append("关键约束：\n")
                            cs.forEach { append("- ").append(it.take(200)).append('\n') }
                        }
                        ts.notes?.takeIf { it.isNotBlank() }?.let { append("备注：").append(it.take(300)).append('\n') }
                        append("请先对照以上信息确认进度，再继续完成剩余部分。")
                    }
                return TaskSnapshot(
                    sessionId = sessionId,
                    sessionTitle = session.title,
                    userText = ts.goal,
                    toolCalls = emptyList(),
                    interruptedAt = ts.updatedAt,
                    checkpointText = cpText
                )
            }
            return null
        }
        // 旧路径回退：无 TaskState 的历史会话，从消息流提炼（原逻辑逐字保留）
        val messages = messageDao.bySession(sessionId)
        val toolCalls = toolCallDao.observeBySession(sessionId).first()
        return TaskSnapshots.buildTaskSnapshot(session, messages, toolCalls)
    }

    /**
     * 最近若干次被中断的任务，按会话更新时间倒序（最新在前）。
     * 只扫最近 [SCAN_SESSIONS] 个会话：更早的会话基本不可能是「刚被打断」的那个。
     */
    suspend fun recentInterruptedSessions(limit: Int = RECENT_INTERRUPTED_LIMIT): List<TaskSnapshot> {
        if (limit <= 0) return emptyList()
        val result = ArrayList<TaskSnapshot>(limit)
        for (session in sessionDao.recentUserSessions(SCAN_SESSIONS)) {
            val snap = taskTailForSession(session)
            if (snap != null) {
                result += snap
                if (result.size >= limit) break
            }
        }
        return result
    }

    /**
     * 轻量版中断会话 ID 扫描（抽屉徽标用）：
     * 优先看 task_states；无 task_states 的旧会话先查最后一条助手消息状态，
     * 仅在状态非 ok 时才回退全量构建快照，避免每次 sessions 变更触发 N+1 全量加载。
     */
    suspend fun recentInterruptedSessionIds(limit: Int = RECENT_INTERRUPTED_LIMIT): Set<Long> {
        if (limit <= 0) return emptySet()
        val ids = LinkedHashSet<Long>(limit)
        for (session in sessionDao.recentUserSessions(SCAN_SESSIONS)) {
            val ts = taskStateDao?.latestBySession(session.id)
            val interrupted = if (ts != null) {
                isRecoverableStatus(ts.status)
            } else {
                val lastStatus = messageDao.lastStatusByRole(session.id, com.mobileagent.model.ROLE_ASSISTANT)
                if (lastStatus != null && lastStatus != STATUS_OK) {
                    taskTailForSession(session) != null
                } else {
                    false
                }
            }
            if (interrupted) {
                ids.add(session.id)
                if (ids.size >= limit) break
            }
        }
        return ids
    }

    /** 最近一次被中断的任务；没有则 null。 */
    suspend fun recentInterruptedSnapshot(): TaskSnapshot? = recentInterruptedSessions(1).firstOrNull()

    /** 某个会话当前是否处于「未完成」状态（抽屉徽标用）。 */
    suspend fun isSessionInterrupted(sessionId: Long): Boolean =
        taskTail(sessionId) != null

    /** 只改一条消息的正文（用于编辑助手回复，不重跑模型）。 */
    suspend fun updateMessageContent(messageId: Long, text: String) {
        transactionRunner.run {
            messageDao.findById(messageId)?.let { message ->
                messageDao.update(message.copy(content = text))
                val session = sessionDao.findById(message.sessionId)
                val upToId = session?.summaryUpToId
                if (upToId != null && message.id <= upToId) {
                    sessionDao.updateSummary(message.sessionId, null, null)
                }
            }
        }
    }

    /**
     * 从所选消息处创建分支：把「到该条为止」的消息复制到新会话。
     * 只复制消息，不复制工具调用记录（它们属于展示层附属）。
     */
    suspend fun branchSession(
        sessionId: Long,
        upToMessageId: Long,
        fallbackTitle: String,
        titleTemplate: (String) -> String
    ): Long {
        val now = System.currentTimeMillis()
        // 会话行与源会话读取、批量复制消息全部放进同一事务：消除并发改名/删除竞态并减少逐行写盘。
        return transactionRunner.run {
            val source = sessionDao.findById(sessionId)
            val base = source?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle
            val newId = sessionDao.insert(
                SessionEntity(
                    title = titleTemplate(base),
                    createdAt = now,
                    updatedAt = now,
                    branchFromId = sessionId,
                    // 分支是从该助手名下的会话切出来的，必须留在同一个桶里
                    personaId = source?.personaId ?: DEFAULT_PERSONA_ID
                )
            )
            val copied = messageDao.bySession(sessionId)
                .filter { it.id <= upToMessageId }
                .map { message ->
                    message.copy(
                        id = 0,
                        sessionId = newId,
                        status = if (message.status == "streaming") STATUS_OK else message.status
                    )
                }
            if (copied.isNotEmpty()) {
                messageDao.insertAll(copied)
            }
            newId
        }
    }

    /**
     * 取该助手名下最近的会话，没有就新建一个。以前用 observeAll().first()，切助手后
     * 会拿到别个助手的会话 —— 按 personaId 过滤才是对的。
     */
    suspend fun currentOrNewSession(
        fallbackTitle: String,
        personaId: Long = DEFAULT_PERSONA_ID
    ): Long =
        sessionDao.observeByPersona(personaId).first().firstOrNull()?.id
            ?: createSession(fallbackTitle, personaId)

    companion object {
        /** 会话消息一次加载多少条（可“加载更早”翻倍）。 */
        const val MESSAGE_PAGE = 200

        /** 抽屉徽标 / 自动注入时最多关心多少个最近会话。 */
        private const val SCAN_SESSIONS = 30

        /** recall_task 工具默认列出多少条未完成任务。 */
        const val RECENT_INTERRUPTED_LIMIT = 5
    }
}
