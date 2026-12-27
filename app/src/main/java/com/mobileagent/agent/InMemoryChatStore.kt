package com.mobileagent.agent

import com.mobileagent.data.db.MessageContentMeta
import com.mobileagent.data.db.MessageContentPaging
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.MessageSearchHit
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.data.db.ToolCallRecordRow
import com.mobileagent.data.db.ToolResultPagingSql
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.SESSION_KIND_USER
import com.mobileagent.model.SESSION_TITLE_STATE_DONE
import com.mobileagent.model.SESSION_TITLE_STATE_FAILED
import com.mobileagent.model.SESSION_TITLE_STATE_PENDING
import com.mobileagent.model.SESSION_TITLE_STATE_USER
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.STATUS_STREAMING
import com.mobileagent.model.ToolCallEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** 子代理用的内存态存储：不落库、不刷会话列表。 */
class InMemoryChatStore : ChatStore {

    private val lock = Any()
    private val sessions = mutableListOf<SessionEntity>()
    private val messages = mutableListOf<MessageEntity>()
    private val toolCalls = mutableListOf<ToolCallEntity>()
    private var sessionSeq = 1L
    private var messageSeq = 1L
    private var toolCallSeq = 1L

    /** 已记录的工具调用（供子代理步骤展示）。 */
    val recordedToolCalls: List<ToolCallEntity> get() = synchronized(lock) { toolCalls.toList() }

    /** [ChatStore] 契约：与上面的属性同源，只是接口方法要求 suspend。 */
    override suspend fun recordedToolCalls(): List<ToolCallEntity> = recordedToolCalls

    /** 取消路径专用：内存版本来就是同步快照，直接返回即可。 */
    override fun recordedToolCallsNow(): List<ToolCallEntity> = recordedToolCalls

    /** 内存实现恒为单会话；未建会话前为 null。 */
    override suspend fun sessionId(): Long? = synchronized(lock) { sessions.firstOrNull()?.id }

    /** 已落库消息的只读快照（1.23.33：供测试核对完整结果保存与引用稳定性）。 */
    val recordedMessages: List<MessageEntity> get() = synchronized(lock) { messages.toList() }

    override val sessionDao: SessionDao = object : SessionDao {
        override fun observeAll(): Flow<List<SessionEntity>> =
            flow { emit(synchronized(lock) { sessions.sortedWith(compareByDescending<SessionEntity> { it.updatedAt }.thenByDescending { it.id }) }) }

        override suspend fun findById(id: Long): SessionEntity? = synchronized(lock) { sessions.firstOrNull { it.id == id } }

        override suspend fun insert(session: SessionEntity): Long = synchronized(lock) {
            val id = if (session.id == 0L) sessionSeq++ else session.id
            sessions.add(session.copy(id = id))
            id
        }

        override suspend fun insertAll(items: List<SessionEntity>) {
            items.forEach { insert(it) }
        }

        override suspend fun rename(id: Long, title: String, now: Long) = synchronized(lock) {
            val index = sessions.indexOfFirst { it.id == id }
            if (index >= 0) {
                // 与 SessionDao.rename 同语义：人工改名同时置 titleState/titleSource = "user"，
                // 否则内存态下后续自动命名会把人工标题盖掉。
                sessions[index] = sessions[index].copy(
                    title = title,
                    titleState = SESSION_TITLE_STATE_USER,
                    titleSource = "user",
                    updatedAt = now
                )
            }
        }

        override suspend fun renameIfTitleMatches(
            id: Long,
            expectedTitle: String,
            newTitle: String,
            now: Long
        ): Int = synchronized(lock) {
            val index = sessions.indexOfFirst { it.id == id && it.title == expectedTitle }
            if (index < 0) return@synchronized 0
            sessions[index] = sessions[index].copy(title = newTitle, updatedAt = now)
            1
        }

        /** 与 [SessionDao.claimTitleAttempt] 同语义（CAS）：状态与次数都对得上才占一次机会。 */
        override suspend fun claimTitleAttempt(id: Long, state: String, attempts: Int): Int = synchronized(lock) {
            val index = sessions.indexOfFirst {
                it.id == id && it.titleState == state && it.titleAttempts == attempts
            }
            if (index < 0) return@synchronized 0
            sessions[index] = sessions[index].copy(titleAttempts = sessions[index].titleAttempts + 1)
            1
        }

        /**
         * 与 [SessionDao.commitAutoTitle] 同语义：人工命名过的会话（titleSource = "user"）默认拒写，
         * 只有 allowUserOverride = true（用户在确认弹窗里点了覆盖）才放行。
         * 约定与生产 SQL 一致，写 done 但**不动** titleAttempts。
         */
        override suspend fun commitAutoTitle(
            id: Long,
            title: String,
            source: String,
            now: Long,
            allowUserOverride: Boolean
        ): Int = synchronized(lock) {
            val index = sessions.indexOfFirst { it.id == id && (it.titleSource != "user" || allowUserOverride) }
            if (index < 0) return@synchronized 0
            sessions[index] = sessions[index].copy(
                title = title,
                titleState = SESSION_TITLE_STATE_DONE,
                titleSource = source,
                updatedAt = now
            )
            1
        }

        /** 与 [SessionDao.markTitleFailed] 同语义：只有 pending 才降级为 failed 终态。 */
        override suspend fun markTitleFailed(id: Long) = synchronized(lock) {
            val index = sessions.indexOfFirst { it.id == id && it.titleState == SESSION_TITLE_STATE_PENDING }
            if (index >= 0) sessions[index] = sessions[index].copy(titleState = SESSION_TITLE_STATE_FAILED)
        }

        /**
         * 与 [SessionDao.resetTitleForRegeneration] 同语义：只重置状态与次数，刻意不改 titleSource。
         * 人工标题默认拒绝重置，allowUserOverride = true 时放行。
         */
        override suspend fun resetTitleForRegeneration(id: Long, allowUserOverride: Boolean): Int = synchronized(lock) {
            val index = sessions.indexOfFirst { it.id == id && (it.titleSource != "user" || allowUserOverride) }
            if (index < 0) return@synchronized 0
            sessions[index] = sessions[index].copy(
                titleState = SESSION_TITLE_STATE_PENDING,
                titleAttempts = 0
            )
            1
        }

        override suspend fun touch(id: Long, now: Long) = synchronized(lock) {
            val index = sessions.indexOfFirst { it.id == id }
            if (index >= 0) sessions[index] = sessions[index].copy(updatedAt = now)
        }

        override suspend fun delete(id: Long) { synchronized(lock) { sessions.removeAll { it.id == id } } }

        override suspend fun deleteByPersona(personaId: Long): Int = synchronized(lock) {
            val before = sessions.size
            sessions.removeAll { it.personaId == personaId }
            before - sessions.size
        }

        /** 1.23.108：按 id 批量删（子代理会话清理用）。语义与 Room 的 `DELETE WHERE id IN (…)` 一致。 */
        override suspend fun deleteByIds(ids: List<Long>): Int = synchronized(lock) {
            if (ids.isEmpty()) return@synchronized 0
            val doomed = ids.toHashSet()
            val before = sessions.size
            sessions.removeAll { it.id in doomed }
            before - sessions.size
        }

        /** 1.23.108：某类会话的 id，从旧到新（id 自增即时间序）。 */
        override suspend fun idsOfKind(kind: String): List<Long> = synchronized(lock) {
            sessions.filter { it.kind == kind }.sortedBy { it.id }.map { it.id }
        }

        /** 1.23.108：某类会话条数。 */
        override suspend fun countOfKind(kind: String): Int = synchronized(lock) {
            sessions.count { it.kind == kind }
        }

        override fun observeByPersona(personaId: Long): Flow<List<SessionEntity>> =
            flow { emit(synchronized(lock) { sessions.filter { it.personaId == personaId }.sortedWith(compareByDescending<SessionEntity> { it.updatedAt }.thenByDescending { it.id }) }) }

        override suspend fun assignPersonaToSessions(fromPersonaId: Long, toPersonaId: Long): Int = synchronized(lock) {
            var changed = 0
            for (i in sessions.indices) {
                if (sessions[i].personaId == fromPersonaId) {
                    sessions[i] = sessions[i].copy(personaId = toPersonaId)
                    changed++
                }
            }
            changed
        }

        override suspend fun countByPersona(personaId: Long): Int = synchronized(lock) {
            sessions.count { it.personaId == personaId }
        }

        override suspend fun updateMemoryCursor(id: Long, cursorId: Long) = synchronized(lock) {
            val index = sessions.indexOfFirst { it.id == id }
            if (index >= 0) sessions[index] = sessions[index].copy(memoryCursorId = cursorId)
        }

        override suspend fun updateRunOverrides(
            id: Long,
            providerId: String?,
            model: String?,
            thinking: String?,
            perf: String?,
            imageModel: String?,
            videoModel: String?
        ) = synchronized(lock) {
            val index = sessions.indexOfFirst { it.id == id }
            if (index >= 0) {
                sessions[index] = sessions[index].copy(
                    providerOverride = providerId,
                    modelOverride = model,
                    thinkingOverride = thinking,
                    perfOverride = perf,
                    imageModelOverride = imageModel,
                    videoModelOverride = videoModel
                )
            }
        }

        override suspend fun all(): List<SessionEntity> = synchronized(lock) { sessions.sortedBy { it.id } }

        override suspend fun clear() { synchronized(lock) { sessions.clear() } }

        override suspend fun updateSummary(id: Long, summary: String?, upToId: Long?) = synchronized(lock) {
            val index = sessions.indexOfFirst { it.id == id }
            if (index >= 0) {
                sessions[index] = sessions[index].copy(contextSummary = summary, summaryUpToId = upToId)
            }
        }

        // 1.23.108（批次 B-4）：子代理会话归属查询。
        // 内存实现本来就是单会话/临时态，没有父子关系，按契约返回空即可；
        // 但方法必须实现，否则 ChatStore 的匿名实现编译不过。
        override suspend fun idsByParent(parentId: Long): List<Long> = synchronized(lock) {
            sessions.filter { it.parentSessionId == parentId }.map { it.id }.sorted()
        }

        override suspend fun allSubAgentIds(): List<Long> = synchronized(lock) {
            sessions.filter { it.kind == SESSION_KIND_SUBAGENT }.map { it.id }.sorted()
        }

        override suspend fun countByParent(parentId: Long): Int =
            synchronized(lock) { sessions.count { it.parentSessionId == parentId } }

        override suspend fun recentUserSessions(limit: Int): List<SessionEntity> =
            synchronized(lock) {
                sessions.filter { it.kind == SESSION_KIND_USER }
                    .sortedByDescending { it.updatedAt }
                    .take(limit)
            }
    }

    override val messageDao: MessageDao = object : MessageDao {
        override fun observeBySession(sessionId: Long): Flow<List<MessageEntity>> =
            flow { emit(synchronized(lock) { messages.filter { it.sessionId == sessionId } }) }

        override suspend fun bySession(sessionId: Long): List<MessageEntity> =
            synchronized(lock) { messages.filter { it.sessionId == sessionId }.sortedBy { it.id } }

        override suspend fun bySessionRecent(sessionId: Long, limit: Int): List<MessageEntity> = synchronized(lock) {
            messages.filter { it.sessionId == sessionId }
                .sortedWith(compareBy({ it.createdAt }, { it.id }))
                .takeLast(limit)
        }

        override suspend fun bySessionPage(
            sessionId: Long,
            afterId: Long,
            limit: Int
        ): List<MessageEntity> = synchronized(lock) {
            val ordered = messages.filter { it.sessionId == sessionId }
                .sortedWith(compareBy({ it.createdAt }, { it.id }))
            val anchorIndex = if (afterId == 0L) -1 else ordered.indexOfFirst { it.id == afterId }
            if (afterId != 0L && anchorIndex < 0) return@synchronized emptyList()
            ordered.drop(anchorIndex + 1).take(limit)
        }

        override suspend fun sumTokensBySession(sessionId: Long): Long = synchronized(lock) {
            messages.filter { it.sessionId == sessionId }
                .sumOf { ((it.promptTokens ?: 0) + (it.completionTokens ?: 0)).toLong() }
        }

        override suspend fun lastContentByRole(sessionId: Long, role: String): String? = synchronized(lock) {
            messages.filter { it.sessionId == sessionId && it.role == role }
                .sortedBy { it.id }
                .lastOrNull()?.content
        }

        override suspend fun lastStatusByRole(sessionId: Long, role: String): String? = synchronized(lock) {
            messages.filter { it.sessionId == sessionId && it.role == role }
                .sortedBy { it.id }
                .lastOrNull()?.status
        }

        override suspend fun lastByRoleBefore(
            sessionId: Long,
            role: String,
            messageId: Long
        ): MessageEntity? = synchronized(lock) {
            messages.filter { it.sessionId == sessionId && it.role == role && it.id < messageId }
                .sortedBy { it.id }
                .lastOrNull()
        }

        override fun observeRecent(sessionId: Long, limit: Int): Flow<List<MessageEntity>> = flow {
            emit(
                synchronized(lock) {
                    messages.filter { it.sessionId == sessionId }
                        .sortedBy { it.id }
                        .takeLast(limit)
                }
            )
        }

        override suspend fun countBySession(sessionId: Long): Int = synchronized(lock) {
            messages.count { it.sessionId == sessionId }
        }

        override suspend fun countAfter(sessionId: Long, createdAt: Long, id: Long): Int = synchronized(lock) {
            messages.count {
                it.sessionId == sessionId && (it.createdAt > createdAt || (it.createdAt == createdAt && it.id > id))
            }
        }

        override suspend fun findById(id: Long): MessageEntity? = synchronized(lock) { messages.firstOrNull { it.id == id } }

        /** 与 [ToolResultPagingSql] 同语义（唯一实现见 [MessageContentPaging]）。 */
        override suspend fun contentMeta(id: Long): MessageContentMeta? = synchronized(lock) {
            MessageContentPaging.meta(messages.firstOrNull { it.id == id })
        }

        override suspend fun prefixUtf16Length(id: Long, sessionId: Long, cpCount: Int): Int? = synchronized(lock) {
            MessageContentPaging.prefixUtf16Length(messages.firstOrNull { it.id == id }, sessionId, cpCount)
        }

        override suspend fun contentRange(id: Long, sessionId: Long, startCp: Int, cpCount: Int): String? = synchronized(lock) {
            MessageContentPaging.range(messages.firstOrNull { it.id == id }, sessionId, startCp, cpCount)
        }

        override suspend fun searchSessionPreviews(
            sessionId: Long,
            pattern: String,
            needle: String,
            backoff: Int,
            windowChars: Int,
            limit: Int
        ): List<MessageSearchHit> = synchronized(lock) {
            MessageContentPaging.previews(messages.toList(), sessionId, pattern, needle, backoff, windowChars, limit)
        }

        override suspend fun insert(message: MessageEntity): Long = synchronized(lock) {
            val id = if (message.id == 0L) messageSeq++ else message.id
            messages.add(message.copy(id = id))
            id
        }

        override suspend fun insertAll(items: List<MessageEntity>) {
            items.forEach { insert(it) }
        }

        override suspend fun update(message: MessageEntity) = synchronized(lock) {
            val index = messages.indexOfFirst { it.id == message.id }
            if (index >= 0) messages[index] = message
        }

        override suspend fun deleteAfter(sessionId: Long, id: Long) { synchronized(lock) { messages.removeAll { it.sessionId == sessionId && it.id > id } } }

        override suspend fun deleteFrom(sessionId: Long, id: Long) { synchronized(lock) { messages.removeAll { it.sessionId == sessionId && it.id >= id } } }

        /** 1.23.108：按会话批量删消息（子代理会话清理用）。返回删除条数。 */
        override suspend fun deleteBySessionIds(sessionIds: List<Long>): Int = synchronized(lock) {
            if (sessionIds.isEmpty()) return@synchronized 0
            val doomed = sessionIds.toHashSet()
            val before = messages.size
            messages.removeAll { it.sessionId in doomed }
            before - messages.size
        }

        override suspend fun all(): List<MessageEntity> = synchronized(lock) { messages.sortedBy { it.id } }

        override suspend fun clear() { synchronized(lock) { messages.clear() } }

        override suspend fun search(pattern: String, limit: Int): List<MessageEntity> = synchronized(lock) {
            // 内存态只用于子代理，搜索不做通配符匹配
            val keyword = pattern.trim('%').replace("\\", "")
            messages.filter { it.content.contains(keyword) }
                .sortedByDescending { it.createdAt }
                .take(limit)
        }

        override suspend fun bySessionPageAfter(
            sessionId: Long,
            afterCreatedAt: Long,
            afterId: Long,
            limit: Int
        ): List<MessageEntity> = synchronized(lock) {
            val ordered = messages
                .filter { it.sessionId == sessionId }
                .sortedWith(compareBy<MessageEntity> { it.createdAt }.thenBy { it.id })
            val filtered = if (afterId <= 0L) {
                ordered
            } else {
                ordered.filter { it.createdAt > afterCreatedAt || (it.createdAt == afterCreatedAt && it.id > afterId) }
            }
            filtered.take(limit.coerceAtLeast(0))
        }

        override suspend fun allAttachmentsJson(): List<String> = all().mapNotNull { it.attachmentsJson }
        override suspend fun findStaleStreaming(before: Long): List<MessageEntity> = synchronized(lock) {
            messages.filter {
                it.role == ROLE_ASSISTANT &&
                    it.status == STATUS_STREAMING &&
                    it.createdAt < before
            }.sortedBy { it.id }
        }
    }

    /**
     * 内存替身也要遵守「正文只存一份」（1.23.45）：结果正文由调用方写进 messages，
     * ToolCallEntity.resultText 留空。这里按 toolCallId 回填，语义与 Room 的
     * COALESCE 子查询一致——否则子代理读到的工具结果全是空串。
     */
    private fun ToolCallEntity.withResolvedText(): ToolCallEntity {
        if (resultText.isNotEmpty() || toolCallId.isEmpty()) return this
        // 与 Room 版一致：只在本条记录所属会话里找，否则本地生成的 call id
        //（call_read_file_0 这类）跨会话重复时会读到别人的正文。
        val sessionId = messages.firstOrNull { it.id == messageId }?.sessionId
        return copy(
            resultText = messages.firstOrNull {
                it.role == ROLE_TOOL && it.toolCallId == toolCallId &&
                    (sessionId == null || it.sessionId == sessionId)
            }?.content ?: ""
        )
    }

    override val toolCallDao: ToolCallDao = object : ToolCallDao {
        override fun observeByMessage(messageId: Long): Flow<List<ToolCallEntity>> =
            flow {
                emit(synchronized(lock) { toolCalls.filter { it.messageId == messageId }.map { it.withResolvedText() } })
            }

        /**
         * 按会话查工具调用（1.23.108 补全）。
         *
         * 原先是 `emit(emptyList())` 的空实现——子代理场景只走 [observeByMessage]，
         * 从未按会话查过，所以一直没暴露。批次 B 的 [PersistentChatStore] 要用它，
         * 补成与 Room 版 [ToolCallSql.BY_SESSION] 同语义：按 messageId 关联会话、id 升序。
         *
         * `withResolvedText()` 不能省：与 Room 版一样，正文只存在 messages 里，
         * 这里要按 toolCallId 回填，否则读到的 resultText 全是空串。
         */
        override fun observeBySession(sessionId: Long): Flow<List<ToolCallEntity>> =
            flow {
                emit(synchronized(lock) {
                    val messageIds = messages.filter { it.sessionId == sessionId }.map { it.id }.toSet()
                    toolCalls.filter { it.messageId in messageIds }
                        .sortedBy { it.id }
                        .map { it.withResolvedText() }
                })
            }

        override suspend fun insert(call: ToolCallEntity): Long = synchronized(lock) {
            val id = if (call.id == 0L) toolCallSeq++ else call.id
            toolCalls.add(call.copy(id = id))
            id
        }

        override suspend fun insertAll(items: List<ToolCallEntity>) {
            items.forEach { insert(it) }
        }

        override suspend fun all(): List<ToolCallEntity> = synchronized(lock) { toolCalls.map { it.withResolvedText() } }

        override suspend fun clear() { synchronized(lock) { toolCalls.clear() } }

        override fun observeRecentWithSession(limit: Int): Flow<List<ToolCallRecordRow>> =
            flow {
                emit(synchronized(lock) {
                    toolCalls.sortedByDescending { it.id }
                        .take(limit)
                        .map { ToolCallRecordRow(call = it.withResolvedText(), sessionId = 0L) }
                })
            }

        override suspend fun deleteByIds(ids: List<Long>): Int = synchronized(lock) {
            val doomed = ids.toSet()
            val before = toolCalls.size
            toolCalls.removeAll { it.id in doomed }
            before - toolCalls.size
        }

        override suspend fun deleteBySessionIds(sessionIds: List<Long>): Int = synchronized(lock) {
            val sessionSet = sessionIds.toSet()
            val messageIds = messages.filter { it.sessionId in sessionSet }.map { it.id }.toSet()
            val before = toolCalls.size
            toolCalls.removeAll { it.messageId in messageIds }
            before - toolCalls.size
        }

        override suspend fun deleteAfterMessage(sessionId: Long, messageId: Long): Int = synchronized(lock) {
            val messageIds = messages.filter { it.sessionId == sessionId && it.id > messageId }.map { it.id }.toSet()
            val before = toolCalls.size
            toolCalls.removeAll { it.messageId in messageIds }
            before - toolCalls.size
        }

        override suspend fun deleteFromMessage(sessionId: Long, messageId: Long): Int = synchronized(lock) {
            val messageIds = messages.filter { it.sessionId == sessionId && it.id >= messageId }.map { it.id }.toSet()
            val before = toolCalls.size
            toolCalls.removeAll { it.messageId in messageIds }
            before - toolCalls.size
        }

        override suspend fun deleteOrphans(): Int = synchronized(lock) {
            val liveMessageIds = messages.map { it.id }.toSet()
            val before = toolCalls.size
            toolCalls.removeAll { it.messageId !in liveMessageIds }
            before - toolCalls.size
        }
    }
}
