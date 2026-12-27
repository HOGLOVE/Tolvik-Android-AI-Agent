package com.mobileagent.data.repo

import com.mobileagent.agent.AgentRunner
import com.mobileagent.data.task.TaskSnapshots
import com.mobileagent.agent.ToolRegistry
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.TaskStateDao
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.data.db.ToolCallRecordRow
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.STATUS_STREAMING
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.TASK_INTERRUPTED
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 进程重启后残留 streaming 助手消息的对账（backlog B3）。 */
class ChatRepositoryTest {

    class FakeSessionDao : SessionDao {
        private val sessions = mutableListOf<SessionEntity>()
        private var nextId = 1L

        override fun observeAll(): Flow<List<SessionEntity>> = flow { emit(sessions.toList()) }

        override suspend fun findById(id: Long): SessionEntity? =
            sessions.firstOrNull { it.id == id }

        override suspend fun insert(session: SessionEntity): Long {
            val id = if (session.id == 0L) nextId++ else session.id
            sessions.add(session.copy(id = id))
            return id
        }

        override suspend fun insertAll(sessions: List<SessionEntity>) {
            sessions.forEach { insert(it) }
        }

        override suspend fun rename(id: Long, title: String, now: Long) {
            val index = sessions.indexOfFirst { it.id == id }
            if (index >= 0) sessions[index] = sessions[index].copy(title = title, updatedAt = now)
        }

        override suspend fun renameIfTitleMatches(id: Long, expectedTitle: String, newTitle: String, now: Long): Int {
            val index = sessions.indexOfFirst { it.id == id && it.title == expectedTitle }
            if (index < 0) return 0
            sessions[index] = sessions[index].copy(title = newTitle, updatedAt = now)
            return 1
        }

        override suspend fun touch(id: Long, now: Long) {
            val index = sessions.indexOfFirst { it.id == id }
            if (index >= 0) sessions[index] = sessions[index].copy(updatedAt = now)
        }

        override suspend fun delete(id: Long) {
            sessions.removeAll { it.id == id }
        }

        override suspend fun updateMemoryCursor(id: Long, cursorId: Long) {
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
        ) {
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

        override suspend fun deleteByPersona(personaId: Long): Int {
            val before = sessions.size
            sessions.removeAll { it.personaId == personaId }
            return before - sessions.size
        }

        override suspend fun deleteByIds(ids: List<Long>): Int {
            if (ids.isEmpty()) return 0
            val doomed = ids.toHashSet()
            val before = sessions.size
            sessions.removeAll { it.id in doomed }
            return before - sessions.size
        }

        override suspend fun idsOfKind(kind: String): List<Long> =
            sessions.filter { it.kind == kind }.sortedBy { it.id }.map { it.id }

        override suspend fun countOfKind(kind: String): Int =
            sessions.count { it.kind == kind }

        override fun observeByPersona(personaId: Long): Flow<List<SessionEntity>> =
            flow { emit(sessions.filter { it.personaId == personaId }.sortedBy { it.id }) }

        override suspend fun assignPersonaToSessions(fromPersonaId: Long, toPersonaId: Long): Int {
            var changed = 0
            for (i in sessions.indices) {
                if (sessions[i].personaId == fromPersonaId) {
                    sessions[i] = sessions[i].copy(personaId = toPersonaId)
                    changed++
                }
            }
            return changed
        }

        override suspend fun countByPersona(personaId: Long): Int =
            sessions.count { it.personaId == personaId }

        override suspend fun all(): List<SessionEntity> = sessions.sortedBy { it.id }

        override suspend fun clear() {
            sessions.clear()
        }

        override suspend fun updateSummary(id: Long, summary: String?, upToId: Long?) {
            val index = sessions.indexOfFirst { it.id == id }
            if (index >= 0) {
                sessions[index] = sessions[index].copy(contextSummary = summary, summaryUpToId = upToId)
            }
        }

        // 1.23.108（批次 B-4）：子代理会话归属查询。
        override suspend fun idsByParent(parentId: Long): List<Long> =
            sessions.filter { it.parentSessionId == parentId }.map { it.id }.sorted()

        override suspend fun allSubAgentIds(): List<Long> =
            sessions.filter { it.kind == SESSION_KIND_SUBAGENT }.map { it.id }.sorted()

        override suspend fun recentUserSessions(limit: Int): List<SessionEntity> = all().filter { it.kind == com.mobileagent.model.SESSION_KIND_USER }.sortedByDescending { it.updatedAt }.take(limit)
        override suspend fun countByParent(parentId: Long): Int =
            sessions.count { it.parentSessionId == parentId }

        // 标题治理状态机（DB v35）：与 SessionDao 的 UPDATE ... WHERE 条件等价，命不中返回 0。
        override suspend fun claimTitleAttempt(id: Long, state: String, attempts: Int): Int {
            val index = sessions.indexOfFirst {
                it.id == id && it.titleState == state && it.titleAttempts == attempts
            }
            if (index < 0) return 0
            sessions[index] = sessions[index].copy(titleAttempts = sessions[index].titleAttempts + 1)
            return 1
        }

        override suspend fun commitAutoTitle(
            id: Long,
            title: String,
            source: String,
            now: Long,
            allowUserOverride: Boolean
        ): Int {
            val index = sessions.indexOfFirst { it.id == id && (it.titleSource != "user" || allowUserOverride) }
            if (index < 0) return 0
            sessions[index] = sessions[index].copy(
                title = title,
                titleState = "done",
                titleSource = source,
                updatedAt = now
            )
            return 1
        }

        override suspend fun markTitleFailed(id: Long) {
            val index = sessions.indexOfFirst { it.id == id && it.titleState == "pending" }
            if (index >= 0) sessions[index] = sessions[index].copy(titleState = "failed")
        }

        override suspend fun resetTitleForRegeneration(id: Long, allowUserOverride: Boolean): Int {
            val index = sessions.indexOfFirst { it.id == id && (it.titleSource != "user" || allowUserOverride) }
            if (index < 0) return 0
            sessions[index] = sessions[index].copy(titleState = "pending", titleAttempts = 0)
            return 1
        }
    }

    private open class FakeMessageDao : MessageDao {
        val messages = mutableListOf<MessageEntity>()
        private var nextId = 1L

        override fun observeBySession(sessionId: Long): Flow<List<MessageEntity>> =
            flow { emit(messages.filter { it.sessionId == sessionId }) }

        override suspend fun bySession(sessionId: Long): List<MessageEntity> =
            messages.filter { it.sessionId == sessionId }.sortedBy { it.id }

        override suspend fun bySessionRecent(sessionId: Long, limit: Int): List<MessageEntity> =
            messages.filter { it.sessionId == sessionId }
                .sortedWith(compareBy({ it.createdAt }, { it.id }))
                .takeLast(limit)

        override suspend fun bySessionPage(
            sessionId: Long,
            afterId: Long,
            limit: Int
        ): List<MessageEntity> {
            val ordered = messages.filter { it.sessionId == sessionId }
                .sortedWith(compareBy({ it.createdAt }, { it.id }))
            val idx = if (afterId == 0L) -1 else ordered.indexOfFirst { it.id == afterId }
            if (afterId != 0L && idx < 0) return emptyList()
            return ordered.drop(idx + 1).take(limit)
        }

        override suspend fun sumTokensBySession(sessionId: Long): Long =
            messages.filter { it.sessionId == sessionId }
                .sumOf { ((it.promptTokens ?: 0) + (it.completionTokens ?: 0)).toLong() }

        override suspend fun lastContentByRole(sessionId: Long, role: String): String? =
            messages.filter { it.sessionId == sessionId && it.role == role }
                .sortedBy { it.id }.lastOrNull()?.content

        override suspend fun lastStatusByRole(sessionId: Long, role: String): String? =
            messages.filter { it.sessionId == sessionId && it.role == role }
                .sortedWith(compareBy({ it.createdAt }, { it.id })).lastOrNull()?.status

        override suspend fun lastByRoleBefore(
            sessionId: Long,
            role: String,
            messageId: Long
        ): MessageEntity? =
            messages.filter { it.sessionId == sessionId && it.role == role && it.id < messageId }
                .sortedBy { it.id }.lastOrNull()

        override fun observeRecent(sessionId: Long, limit: Int): Flow<List<MessageEntity>> = flow {
            emit(
                messages.filter { it.sessionId == sessionId }
                    .sortedBy { it.id }
                    .takeLast(limit)
            )
        }

        override suspend fun countBySession(sessionId: Long): Int =
            messages.count { it.sessionId == sessionId }

        override suspend fun countAfter(sessionId: Long, createdAt: Long, id: Long): Int =
            messages.count {
                it.sessionId == sessionId && (it.createdAt > createdAt || (it.createdAt == createdAt && it.id > id))
            }

        override suspend fun findById(id: Long): MessageEntity? =
            messages.firstOrNull { it.id == id }

        override suspend fun contentMeta(id: Long): com.mobileagent.data.db.MessageContentMeta? =
            com.mobileagent.data.db.MessageContentPaging.meta(messages.firstOrNull { it.id == id })

        override suspend fun prefixUtf16Length(id: Long, sessionId: Long, cpCount: Int): Int? =
            com.mobileagent.data.db.MessageContentPaging.prefixUtf16Length(messages.firstOrNull { it.id == id }, sessionId, cpCount)

        override suspend fun contentRange(id: Long, sessionId: Long, startCp: Int, cpCount: Int): String? =
            com.mobileagent.data.db.MessageContentPaging.range(messages.firstOrNull { it.id == id }, sessionId, startCp, cpCount)

        override suspend fun searchSessionPreviews(
            sessionId: Long,
            pattern: String,
            needle: String,
            backoff: Int,
            windowChars: Int,
            limit: Int
        ): List<com.mobileagent.data.db.MessageSearchHit> =
            com.mobileagent.data.db.MessageContentPaging.previews(messages, sessionId, pattern, needle, backoff, windowChars, limit)

        override suspend fun insert(message: MessageEntity): Long {
            val id = if (message.id == 0L) nextId++ else message.id
            messages.add(message.copy(id = id))
            return id
        }

        override suspend fun insertAll(messages: List<MessageEntity>) {
            messages.forEach { insert(it) }
        }

        override suspend fun update(message: MessageEntity) {
            val index = messages.indexOfFirst { it.id == message.id }
            if (index >= 0) messages[index] = message
        }

        override suspend fun deleteAfter(sessionId: Long, id: Long) {
            messages.removeAll { it.sessionId == sessionId && it.id > id }
        }

        override suspend fun deleteFrom(sessionId: Long, id: Long) {
            messages.removeAll { it.sessionId == sessionId && it.id >= id }
        }

        override suspend fun deleteBySessionIds(sessionIds: List<Long>): Int {
            if (sessionIds.isEmpty()) return 0
            val doomed = sessionIds.toHashSet()
            val before = messages.size
            messages.removeAll { it.sessionId in doomed }
            return before - messages.size
        }

        override suspend fun all(): List<MessageEntity> = messages.sortedBy { it.id }

        override suspend fun clear() {
            messages.clear()
        }

        override suspend fun search(pattern: String, limit: Int): List<MessageEntity> {
            val keyword = pattern.trim('%').replace("\\", "")
            return messages.filter { it.content.contains(keyword) }
                .sortedByDescending { it.createdAt }
                .take(limit)
        }


        override suspend fun bySessionPageAfter(sessionId: Long, afterCreatedAt: Long, afterId: Long, limit: Int): List<MessageEntity> = bySessionPage(sessionId, afterId, limit)
        override suspend fun allAttachmentsJson(): List<String> = all().mapNotNull { it.attachmentsJson }
        override suspend fun findStaleStreaming(before: Long): List<MessageEntity> =
            messages.filter {
                it.role == ROLE_ASSISTANT && it.status == STATUS_STREAMING && it.createdAt < before
            }.sortedBy { it.id }
    }

    class FakeToolCallDao : ToolCallDao {
        val calls = mutableListOf<ToolCallEntity>()
        private var nextId = 1L

        override fun observeByMessage(messageId: Long): Flow<List<ToolCallEntity>> =
            flow { emit(calls.filter { it.messageId == messageId }) }

        override fun observeBySession(sessionId: Long): Flow<List<ToolCallEntity>> =
            flow { emit(emptyList()) }

        override suspend fun insert(call: ToolCallEntity): Long {
            val id = if (call.id == 0L) nextId++ else call.id
            calls.add(call.copy(id = id))
            return id
        }

        override suspend fun insertAll(toolCalls: List<ToolCallEntity>) {
            toolCalls.forEach { insert(it) }
        }

        override suspend fun all(): List<ToolCallEntity> = calls.toList()

        override suspend fun clear() { calls.clear() }

        override fun observeRecentWithSession(limit: Int): Flow<List<ToolCallRecordRow>> =
            flow {
                emit(
                    calls.sortedByDescending { it.id }
                        .take(limit)
                        .map { ToolCallRecordRow(call = it, sessionId = 0L) }
                )
            }

        override suspend fun deleteByIds(ids: List<Long>): Int {
            val doomed = ids.toSet()
            val before = calls.size
            calls.removeAll { it.id in doomed }
            return before - calls.size
        }
        override suspend fun deleteBySessionIds(sessionIds: List<Long>): Int = 0
        override suspend fun deleteAfterMessage(sessionId: Long, messageId: Long): Int = 0
        override suspend fun deleteFromMessage(sessionId: Long, messageId: Long): Int = 0
        override suspend fun deleteOrphans(): Int = 0
    }

    class FakeTokenStatDao : TokenStatDao {
        val rows = mutableListOf<TokenStatEntity>()

        override suspend fun since(since: Long): List<TokenStatEntity> =
            rows.filter { it.createdAt >= since }.sortedByDescending { it.createdAt }

        override suspend fun all(): List<TokenStatEntity> =
            rows.sortedByDescending { it.createdAt }

        override suspend fun page(limit: Int, offset: Int): List<TokenStatEntity> =
            rows.sortedByDescending { it.createdAt }.drop(offset).take(limit)

        override suspend fun count(): Int = rows.size

        override suspend fun insert(stat: TokenStatEntity): Long {
            rows.add(stat)
            return rows.size.toLong()
        }

        override suspend fun insertAll(items: List<TokenStatEntity>) {
            rows.addAll(items)
        }

        override suspend fun deleteById(id: Long): Int {
            val before = rows.size
            rows.removeAll { it.id == id }
            return before - rows.size
        }

        override suspend fun deleteByModel(model: String, since: Long): Int {
            val before = rows.size
            rows.removeAll { it.model == model && it.createdAt >= since }
            return before - rows.size
        }

        override suspend fun deleteByProviderKey(key: String, since: Long): Int {
            val before = rows.size
            rows.removeAll {
                ((it.providerName == key && it.providerName != "") ||
                    (it.providerName == "" && it.providerId == key)) && it.createdAt >= since
            }
            return before - rows.size
        }

        override suspend fun deleteSince(since: Long): Int {
            val before = rows.size
            rows.removeAll { it.createdAt >= since }
            return before - rows.size
        }

        override suspend fun before(before: Long): List<TokenStatEntity> =
            rows.filter { it.createdAt < before }.sortedByDescending { it.createdAt }

        override suspend fun deleteBefore(before: Long): Int {
            val count = rows.count { it.createdAt < before }
            rows.removeAll { it.createdAt < before }
            return count
        }

        override suspend fun clear() {
            rows.clear()
        }
    }

    private class UnusedClient : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        override fun stream(request: ChatRequest): Flow<StreamEvent> =
            flow { throw UnsupportedOperationException("测试不发起真实请求") }
    }

    private fun repo(messageDao: MessageDao, sessions: FakeSessionDao = FakeSessionDao()): ChatRepository {
        val calls = FakeToolCallDao()
        val stats = FakeTokenStatDao()
        return ChatRepository(
            sessions, messageDao, calls,
        )
    }

    @Test
    fun `automatic rename only succeeds while placeholder title remains`() = runTest {
        val sessions = FakeSessionDao()
        val repository = repo(FakeMessageDao(), sessions)
        val sessionId = sessions.insert(
            SessionEntity(title = "新会话", createdAt = 1L, updatedAt = 1L)
        )

        assertEquals(true, repository.renameSessionIfTitleMatches(sessionId, "新会话", "Android 记忆系统"))
        assertEquals(false, repository.renameSessionIfTitleMatches(sessionId, "新会话", "覆盖人工标题"))
        assertEquals("Android 记忆系统", sessions.findById(sessionId)?.title)

        repository.renameSession(sessionId, "手动命名")
        assertEquals(false, repository.renameSessionIfTitleMatches(sessionId, "Android 记忆系统", "自动改名"))
        assertEquals("手动命名", sessions.findById(sessionId)?.title)
    }

    private fun message(id: Long, role: String, createdAt: Long, status: String) = MessageEntity(
        id = id,
        sessionId = 1L,
        role = role,
        content = if (status == STATUS_STREAMING) "半截正文" else "完整正文",
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = status,
        createdAt = createdAt
    )

    @Test
    fun `启动前就残留的 streaming 消息被收尾为中断`() = runTest {
        val dao = FakeMessageDao()
        dao.messages += message(1L, ROLE_ASSISTANT, 100L, STATUS_STREAMING)

        assertEquals(1, repo(dao).reconcileStaleStreaming(500L))

        val fixed = dao.messages.single()
        assertEquals(TaskSnapshots.INTERRUPTED_MARKER, fixed.content)
        assertEquals(STATUS_ERROR, fixed.status)
    }

    @Test
    fun `本次启动后创建的 streaming 消息不动`() = runTest {
        val dao = FakeMessageDao()
        dao.messages += message(1L, ROLE_ASSISTANT, 800L, STATUS_STREAMING)

        assertEquals(0, repo(dao).reconcileStaleStreaming(500L))

        val kept = dao.messages.single()
        assertEquals(STATUS_STREAMING, kept.status)
        assertEquals("半截正文", kept.content)
    }

    @Test
    fun `非 streaming 的历史消息不受影响`() = runTest {
        val dao = FakeMessageDao()
        dao.messages += message(1L, ROLE_ASSISTANT, 100L, STATUS_OK)
        dao.messages += message(2L, ROLE_USER, 100L, STATUS_OK)

        assertEquals(0, repo(dao).reconcileStaleStreaming(500L))
        assertEquals(listOf(STATUS_OK, STATUS_OK), dao.messages.map { it.status })
        assertEquals(listOf("完整正文", "完整正文"), dao.messages.map { it.content })
    }

    // ---- 1.23.13：删会话清 task_states、分支会话事务 ----

    /** 记录是否在事务内被调用；块抛异常时记 failed（真实 Room 事务会据此回滚）。 */
    private class RecordingTx : TransactionRunner {
        var runs = 0
        var failed = false
        var inside = false

        override suspend fun <T> run(block: suspend () -> T): T {
            runs++
            inside = true
            try {
                return block()
            } catch (e: Throwable) {
                failed = true
                throw e
            } finally {
                inside = false
            }
        }
    }

    private class RecordingTaskStateDao(private val tx: RecordingTx) : TaskStateDao {
        val deletedSessions = mutableListOf<Long>()
        var deletedInsideTx = false
        val interruptedCalls = mutableListOf<Triple<Long, Long, String>>()
        var interruptedInsideTx = false
        var orphansToReport = 0

        override suspend fun activeBySession(sessionId: Long): TaskStateEntity? = null
        override fun observeActiveBySession(sessionId: Long): Flow<TaskStateEntity?> = flowOf(null)
        override suspend fun latestBySession(sessionId: Long): TaskStateEntity? = null
        override suspend fun byId(id: Long): TaskStateEntity? = null
        override suspend fun insert(state: TaskStateEntity): Long = 1L
        override suspend fun update(state: TaskStateEntity) { }
        override suspend fun updateCheckpoint(id: Long, checkpointJson: String, now: Long) { }
        override suspend fun finishWithCheckpoint(
            id: Long, status: String, checkpointJson: String, now: Long
        ) { }
        override suspend fun finishAllRunning(sessionId: Long, status: String, now: Long) { }
        override suspend fun interruptFromMessage(
            sessionId: Long, fromMessageId: Long, status: String, now: Long
        ) {
            interruptedCalls += Triple(sessionId, fromMessageId, status)
            interruptedInsideTx = tx.inside
        }
        override suspend fun deleteBySessionIds(sessionIds: List<Long>) { sessionIds.forEach { deleteBySession(it) } }
        override suspend fun deleteBySession(sessionId: Long) {
            deletedSessions += sessionId
            deletedInsideTx = tx.inside
        }
        override suspend fun deleteByPersona(personaId: Long) { }
        override suspend fun deleteOrphans(): Int = orphansToReport
        override suspend fun clear() { }
    }

    private fun repoWith(
        messageDao: MessageDao,
        sessions: FakeSessionDao,
        taskStateDao: TaskStateDao?,
        tx: TransactionRunner
    ): ChatRepository {
        val calls = FakeToolCallDao()
        val stats = FakeTokenStatDao()
        return ChatRepository(
            sessions, messageDao, calls,
            taskStateDao,
            tx
        )
    }

    @Test
    fun `删会话同一事务里连带清掉该会话的任务状态`() = runTest {
        val tx = RecordingTx()
        val taskDao = RecordingTaskStateDao(tx)
        val sessions = FakeSessionDao()
        val repository = repoWith(FakeMessageDao(), sessions, taskDao, tx)
        val id = sessions.insert(SessionEntity(title = "t", createdAt = 1L, updatedAt = 1L))

        repository.deleteSession(id)

        assertNull(sessions.findById(id))
        assertEquals(listOf(id), taskDao.deletedSessions)
        assertTrue("task_states 必须在事务内清理", taskDao.deletedInsideTx)
        assertEquals(1, tx.runs)
    }

    @Test
    fun `未启用任务状态DAO时删会话照常工作`() = runTest {
        val tx = RecordingTx()
        val sessions = FakeSessionDao()
        val repository = repoWith(FakeMessageDao(), sessions, null, tx)
        val id = sessions.insert(SessionEntity(title = "t", createdAt = 1L, updatedAt = 1L))

        repository.deleteSession(id)

        assertNull(sessions.findById(id))
    }

    @Test
    fun `清孤儿任务状态返回DAO报告的行数`() = runTest {
        val tx = RecordingTx()
        val taskDao = RecordingTaskStateDao(tx).also { it.orphansToReport = 3 }
        val repository = repoWith(FakeMessageDao(), FakeSessionDao(), taskDao, tx)
        assertEquals(3, repository.purgeOrphanTaskStates())

        val noDao = repoWith(FakeMessageDao(), FakeSessionDao(), null, tx)
        assertEquals(0, noDao.purgeOrphanTaskStates())
    }

    @Test
    fun `分支会话整个复制过程在同一个事务里`() = runTest {
        val tx = RecordingTx()
        val messages = FakeMessageDao()
        val sessions = FakeSessionDao()
        val repository = repoWith(messages, sessions, null, tx)
        val source = sessions.insert(SessionEntity(title = "src", createdAt = 1L, updatedAt = 1L))
        (1..3).forEach { i ->
            messages.insert(message(0, ROLE_USER, i.toLong(), STATUS_OK).copy(sessionId = source, content = "m$i"))
        }

        val branchId = repository.branchSession(source, upToMessageId = 2L, fallbackTitle = "f") { "分支:$it" }

        assertEquals(1, tx.runs)
        assertFalse(tx.failed)
        assertEquals(listOf("m1", "m2"), messages.bySession(branchId).map { it.content })
    }

    @Test
    fun `分支会话复制中途失败时异常穿出事务让Room回滚`() = runTest {
        val tx = RecordingTx()
        var inserted = 0
        val failing = object : FakeMessageDao() {
            override suspend fun insert(message: MessageEntity): Long {
                // 只在「复制到新会话」时失败：第 2 条抛错
                if (message.id == 0L && message.content.startsWith("m") && ++inserted == 2) {
                    throw IllegalStateException("磁盘满")
                }
                return super.insert(message)
            }
        }
        val sessions = FakeSessionDao()
        val repository = repoWith(failing, sessions, null, tx)
        val source = sessions.insert(SessionEntity(title = "src", createdAt = 1L, updatedAt = 1L))
        // 先造源消息（这几条 insert 也会经过 failing.insert，用 id≠0 绕过计数）
        (1..3).forEach { i ->
            failing.insert(message(i.toLong(), ROLE_USER, i.toLong(), STATUS_OK).copy(sessionId = source, content = "m$i"))
        }

        val error = runCatching {
            repository.branchSession(source, upToMessageId = 3L, fallbackTitle = "f") { it }
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertTrue("异常必须穿出事务块，真实 Room 才会回滚", tx.failed)
    }

    // ---------------------------------------------- 批次 B-4（1.23.108，DB v38）

    /** 造一个父会话 + N 个子代理会话，各自带一条消息。返回 (父 id, 子 id 列表)。 */
    private suspend fun seedParentWithChildren(
        sessions: FakeSessionDao,
        messages: FakeMessageDao,
        childCount: Int
    ): Pair<Long, List<Long>> {
        val parentId = sessions.insert(
            SessionEntity(title = "父会话", createdAt = 1L, updatedAt = 1L)
        )
        val childIds = (1..childCount).map { i ->
            val childId = sessions.insert(
                SessionEntity(
                    title = "子代理$i", createdAt = i.toLong(), updatedAt = i.toLong(),
                    kind = SESSION_KIND_SUBAGENT, parentSessionId = parentId
                )
            )
            messages.insert(
                message(0L, ROLE_USER, i.toLong(), STATUS_OK).copy(sessionId = childId)
            )
            childId
        }
        messages.insert(message(0L, ROLE_USER, 99L, STATUS_OK).copy(sessionId = parentId))
        return parentId to childIds
    }

    @Test
    fun `删父会话连带删掉子代理会话及其消息`() = runTest {
        val sessions = FakeSessionDao()
        val messages = FakeMessageDao()
        val repository = repo(messages, sessions)
        val (parentId, childIds) = seedParentWithChildren(sessions, messages, 2)

        repository.deleteSession(parentId)

        assertNull("父会话应被删除", sessions.findById(parentId))
        childIds.forEach { childId ->
            assertNull("子代理会话 $childId 必须随父会话一起删除", sessions.findById(childId))
            assertEquals(
                "子代理会话 $childId 的消息必须一并删除，否则留下孤儿行",
                0, messages.messages.count { it.sessionId == childId }
            )
        }
        assertEquals(
            "父会话自己的消息也要删",
            0, messages.messages.count { it.sessionId == parentId }
        )
    }

    @Test
    fun `删父会话时同事务清掉子会话的任务状态`() = runTest {
        val tx = RecordingTx()
        val taskDao = RecordingTaskStateDao(tx)
        val sessions = FakeSessionDao()
        val messages = FakeMessageDao()
        val repository = repoWith(messages, sessions, taskDao, tx)
        val (parentId, childIds) = seedParentWithChildren(sessions, messages, 2)

        repository.deleteSession(parentId)

        // 子会话的 task_states 不会随父会话那行带走，必须逐个显式清
        assertTrue(
            "子代理会话的 task_states 没清，实际=${taskDao.deletedSessions}",
            taskDao.deletedSessions.containsAll(childIds)
        )
        assertTrue(taskDao.deletedSessions.contains(parentId))
        assertTrue("全部清理必须在同一个事务里", taskDao.deletedInsideTx)
    }

    @Test
    fun `删父会话不影响无关的用户会话`() = runTest {
        val sessions = FakeSessionDao()
        val messages = FakeMessageDao()
        val repository = repo(messages, sessions)
        val (parentId, _) = seedParentWithChildren(sessions, messages, 1)
        val bystander = sessions.insert(
            SessionEntity(title = "无关会话", createdAt = 5L, updatedAt = 5L)
        )

        repository.deleteSession(parentId)

        assertEquals(
            "idsByParent 只按 parentSessionId 匹配，不该波及别的会话",
            "无关会话", sessions.findById(bystander)?.title
        )
    }

    @Test
    fun `手动清理只删子代理会话且返回会话与消息条数`() = runTest {
        val sessions = FakeSessionDao()
        val messages = FakeMessageDao()
        val repository = repo(messages, sessions)
        val (parentId, childIds) = seedParentWithChildren(sessions, messages, 3)

        val (deletedSessions, deletedMessages) = repository.deleteAllSubAgentSessions()

        assertEquals("应删掉全部 3 条子代理会话", 3, deletedSessions)
        assertEquals("每个子会话各 1 条消息", 3, deletedMessages)
        childIds.forEach { assertNull("子代理会话 $it 应被删除", sessions.findById(it)) }
        assertEquals(
            "用户自己的父会话必须留着——手动清理的文案承诺过「不影响你的对话」",
            "父会话", sessions.findById(parentId)?.title
        )
        assertEquals(
            "父会话的消息也不能被顺手删掉",
            1, messages.messages.count { it.sessionId == parentId }
        )
    }

    @Test
    fun `手动清理在没有子代理会话时是安全的空操作`() = runTest {
        val sessions = FakeSessionDao()
        val messages = FakeMessageDao()
        val repository = repo(messages, sessions)
        sessions.insert(SessionEntity(title = "只有用户会话", createdAt = 1L, updatedAt = 1L))
        messages.insert(message(0L, ROLE_USER, 1L, STATUS_OK).copy(sessionId = 1L))

        val (deletedSessions, deletedMessages) = repository.deleteAllSubAgentSessions()

        assertEquals(0, deletedSessions)
        assertEquals(0, deletedMessages)
        assertEquals("空操作不该删掉用户会话", 1, sessions.all().size)
        assertEquals("空操作不该删掉消息", 1, messages.messages.size)
    }

    @Test
    fun `子代理会话计数只数 kind 为 subagent 的行`() = runTest {
        val sessions = FakeSessionDao()
        val messages = FakeMessageDao()
        val repository = repo(messages, sessions)
        seedParentWithChildren(sessions, messages, 2)

        assertEquals(
            "设置页入口的条数只算子代理会话，不能把用户会话算进去",
            2, repository.countSubAgentSessions()
        )
    }

    @Test
    fun `deleteMessagesFrom 和 deleteMessagesAfter 在事务内联动中断关联任务`() = runTest {
        val tx = RecordingTx()
        val sessions = FakeSessionDao()
        val messages = FakeMessageDao()
        val taskDao = RecordingTaskStateDao(tx)
        val repository = repoWith(messages, sessions, taskDao, tx)
        val sid = sessions.insert(SessionEntity(title = "s", createdAt = 1L, updatedAt = 1L))
        messages.insert(message(10L, ROLE_USER, 1L, STATUS_OK).copy(sessionId = sid))

        repository.deleteMessagesFrom(sid, 10L)
        assertTrue("deleteMessagesFrom 必须在事务内中断任务", taskDao.interruptedInsideTx)
        assertEquals(listOf(Triple(sid, 10L, TASK_INTERRUPTED)), taskDao.interruptedCalls)

        taskDao.interruptedCalls.clear()
        taskDao.interruptedInsideTx = false
        repository.deleteMessagesAfter(sid, 10L)
        assertTrue("deleteMessagesAfter 必须在事务内中断后续任务", taskDao.interruptedInsideTx)
        assertEquals(listOf(Triple(sid, 11L, TASK_INTERRUPTED)), taskDao.interruptedCalls)
    }
}
