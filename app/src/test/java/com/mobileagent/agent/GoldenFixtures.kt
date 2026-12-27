package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.data.db.ToolCallRecordRow
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.STATUS_STREAMING
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.model.ToolResult
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * WP-2.1 步骤 0：特征化 golden 回放基建。
 *
 * 目的：给 `AgentRunner.run()` 的后续拆分立一条「行为不变」的基线。
 * 拆分前先把可观测行为（AgentEvent 序列 / 请求序列 / 落库消息）固化成快照，
 * 拆分后只要快照不变，就说明搬家没改语义。
 *
 * 三条稳定性原则：
 * 1. **时钟固定**：`AgentRunner` 与 `ToolExecutionEngine` 都接受注入的 `clock`，
 *    这里用每次调用递增固定步长的 [FixedClock]，让 `elapsedMs`/`createdAt` 可复现。
 * 2. **ID 固定**：各 Fake DAO 的 ID 从 1 严格递增，不依赖真实数据库自增。
 * 3. **剔除不稳定字段**：`ConfirmTool.respond` 是 lambda 无法序列化，
 *    统一降级成 `ConfirmTool(name=..., perCallOnly=...)`。
 *
 * 这些替身刻意与 `AgentRunnerTest` 里的 private 类分开：
 * 那边是逐条断言用的，这边是给 golden 用的，改动互不牵连。
 */

/** 每次调用前进固定步长的时钟，保证 duration/elapsed 可复现。 */
class FixedClock(
    private val start: Long = 1_700_000_000_000L,
    private val stepMs: Long = 1_000L
) : () -> Long {
    private var current = start
    private var first = true
    override fun invoke(): Long {
        if (first) {
            first = false
            return current
        }
        current += stepMs
        return current
    }
}

/** 预设一轮模型输出。 */
data class GoldenRound(
    val content: String,
    val toolCalls: List<WireToolCall> = emptyList(),
    val usage: WireUsage? = null,
    val reasoning: String? = null
)

/**
 * 按预设轮次回放的假客户端。
 * 记录每一次 [ChatRequest]，供 golden 比对「请求序列」。
 */
class GoldenClient(private val rounds: List<GoldenRound>) :
    OpenAiClient(baseUrl = "http://localhost", apiKey = "golden-key") {

    val requests = mutableListOf<ChatRequest>()
    private var index = 0

    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
        requests.add(request)
        val round = rounds[minOf(index, rounds.size - 1)]
        index++
        round.reasoning?.takeIf { it.isNotEmpty() }?.let { emit(StreamEvent.Reasoning(it)) }
        if (round.content.isNotEmpty()) emit(StreamEvent.Content(round.content))
        emit(
            StreamEvent.Completed(
                round.content,
                round.toolCalls,
                finishReason = "stop",
                usage = round.usage
            )
        )
    }

    override fun chat(request: ChatRequest): NonStreamResponse =
        throw UnsupportedOperationException("golden 用例只用流式")

    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
}

/** 固定行为的假工具：成功返回 `ok:<q>`，失败返回错误。 */
class GoldenTool(
    override val name: String = "echo",
    private val shouldFail: Boolean = false,
    private val attachments: List<Attachment> = emptyList(),
    /** 覆写来源即可改变 trust 等级：非内置来源 → UNTRUSTED → 结果回灌时加围栏。 */
    override val sourceId: String = BUILTIN_TOOL_SOURCE
) : AgentTool {
    var invocations = 0
    override val description = "golden 测试工具"
    override val requiredArgs = listOf("q")
    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("q") {
            put("type", "string")
            put("description", "查询内容")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        invocations++
        val q = args["q"]?.toString()?.trim('"') ?: ""
        return if (shouldFail) {
            ToolResult.error("boom:$q")
        } else {
            ToolResult.ok("ok:$q", attachments)
        }
    }
}

/**
 * 先抛若干次网络异常、之后正常回放的客户端，用于覆盖「重试 + 换备用模型」路径。
 *
 * 抛的必须是 `IOException` 这类网络类异常——`AgentRunner` 的重试判定只对网络异常
 * 生效，抛 IllegalArgumentException 会直接冒泡成 Error 事件，测不到降级逻辑。
 */
class FlakyGoldenClient(
    private val failures: Int,
    private val rounds: List<GoldenRound>
) : OpenAiClient(baseUrl = "http://localhost", apiKey = "golden-key") {

    val requests = mutableListOf<ChatRequest>()
    var attempts = 0
        private set
    private var index = 0

    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
        requests.add(request)
        attempts++
        if (attempts <= failures) throw java.io.IOException("golden 模拟网络失败 #$attempts")
        val round = rounds[minOf(index, rounds.size - 1)]
        index++
        if (round.content.isNotEmpty()) emit(StreamEvent.Content(round.content))
        emit(
            StreamEvent.Completed(
                round.content,
                round.toolCalls,
                finishReason = "stop",
                usage = round.usage
            )
        )
    }

    override fun chat(request: ChatRequest): NonStreamResponse =
        throw UnsupportedOperationException("golden 用例只用流式")

    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
}

/**
 * 发完 delta 之后抛 `CancellationException` 的客户端，用于覆盖「取消」路径。
 *
 * 为什么必须**先发 delta 再抛**：取消分支要结算的是「在途尝试」——
 * `progress.partialCompletionChars / 3` 只有在收到过正文时才非零；
 * 直接抛的话 `inflightPromptEstimate` 与 partial 字符都是 0，
 * 结算退化成「零消耗」，测不出 `:808` 那段的真实语义。
 */
class CancellingGoldenClient(
    private val partialContent: String = "半截回答"
) : OpenAiClient(baseUrl = "http://localhost", apiKey = "golden-key") {

    val requests = mutableListOf<ChatRequest>()

    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
        requests.add(request)
        emit(StreamEvent.Content(partialContent))
        // 与真实取消同型：kotlinx.coroutines 的 CancellationException 子类。
        throw kotlinx.coroutines.CancellationException("golden 模拟用户取消")
    }

    override fun chat(request: ChatRequest): NonStreamResponse =
        throw UnsupportedOperationException("golden 用例只用流式")

    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
}

/** 假的摘要管理器：返回固定摘要，不打网络。 */
internal class GoldenSummaryManager(
    private val result: String? = "GOLDEN-SUMMARY"
) : SummaryManager(
    clientFactory = { _, _, _, _ -> throw UnsupportedOperationException("不应发起真实请求") }
) {
    var calls = 0
        private set

    override suspend fun compressContext(
        settings: com.mobileagent.model.AppSettings,
        previousSummary: String?,
        messages: List<MessageEntity>,
        strictHint: Boolean,
        outputPolicyFor: (String?) -> ToolOutputPolicy,
        retryOnFailure: Boolean
    ): String? {
        calls++
        return result
    }
}

/** 假的任务规划器：返回固定步骤，不打网络。 */
internal class GoldenTaskPlanner(
    private val steps: List<String> = listOf("步骤一", "步骤二")
) : TaskPlanner(
    clientFactory = { _, _, _, _ -> throw UnsupportedOperationException("不应发起真实请求") }
) {
    var calls = 0
        private set

    override suspend fun plan(
        userText: String,
        texts: AgentTexts,
        settings: com.mobileagent.model.AppSettings
    ): List<String>? {
        calls++
        return steps
    }
}

// ---------------- Fake DAO：ID 严格从 1 递增 ----------------

class GoldenSessionDao : SessionDao {
    private val sessions = mutableListOf<SessionEntity>()
    private var nextId = 1L

    override fun observeAll(): Flow<List<SessionEntity>> = flow { emit(sessions.toList()) }
    override suspend fun findById(id: Long): SessionEntity? = sessions.firstOrNull { it.id == id }

    override suspend fun insert(session: SessionEntity): Long {
        val id = if (session.id == 0L) nextId++ else session.id
        sessions.add(session.copy(id = id))
        return id
    }

    override suspend fun insertAll(sessions: List<SessionEntity>) = sessions.forEach { insert(it) }
    override suspend fun rename(id: Long, title: String, now: Long) {
        val i = sessions.indexOfFirst { it.id == id }
        if (i >= 0) sessions[i] = sessions[i].copy(title = title, updatedAt = now)
    }

    override suspend fun renameIfTitleMatches(
        id: Long,
        expectedTitle: String,
        newTitle: String,
        now: Long
    ): Int {
        val i = sessions.indexOfFirst { it.id == id && it.title == expectedTitle }
        if (i < 0) return 0
        sessions[i] = sessions[i].copy(title = newTitle, updatedAt = now)
        return 1
    }

    override suspend fun touch(id: Long, now: Long) {
        val i = sessions.indexOfFirst { it.id == id }
        if (i >= 0) sessions[i] = sessions[i].copy(updatedAt = now)
    }

    override suspend fun delete(id: Long) { sessions.removeAll { it.id == id } }
    override suspend fun updateMemoryCursor(id: Long, cursorId: Long) {
        val i = sessions.indexOfFirst { it.id == id }
        if (i >= 0) sessions[i] = sessions[i].copy(memoryCursorId = cursorId)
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
        val i = sessions.indexOfFirst { it.id == id }
        if (i >= 0) {
            sessions[i] = sessions[i].copy(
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
    override suspend fun clear() { sessions.clear() }

    override suspend fun updateSummary(id: Long, summary: String?, upToId: Long?) {
        val i = sessions.indexOfFirst { it.id == id }
        if (i >= 0) sessions[i] = sessions[i].copy(contextSummary = summary, summaryUpToId = upToId)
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
        val i = sessions.indexOfFirst {
            it.id == id && it.titleState == state && it.titleAttempts == attempts
        }
        if (i < 0) return 0
        sessions[i] = sessions[i].copy(titleAttempts = sessions[i].titleAttempts + 1)
        return 1
    }

    override suspend fun commitAutoTitle(
        id: Long,
        title: String,
        source: String,
        now: Long,
        allowUserOverride: Boolean
    ): Int {
        val i = sessions.indexOfFirst { it.id == id && (it.titleSource != "user" || allowUserOverride) }
        if (i < 0) return 0
        sessions[i] = sessions[i].copy(
            title = title,
            titleState = "done",
            titleSource = source,
            updatedAt = now
        )
        return 1
    }

    override suspend fun markTitleFailed(id: Long) {
        val i = sessions.indexOfFirst { it.id == id && it.titleState == "pending" }
        if (i >= 0) sessions[i] = sessions[i].copy(titleState = "failed")
    }

    override suspend fun resetTitleForRegeneration(id: Long, allowUserOverride: Boolean): Int {
        val i = sessions.indexOfFirst { it.id == id && (it.titleSource != "user" || allowUserOverride) }
        if (i < 0) return 0
        sessions[i] = sessions[i].copy(titleState = "pending", titleAttempts = 0)
        return 1
    }
}

class GoldenMessageDao : MessageDao {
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
            it.sessionId == sessionId &&
                (it.createdAt > createdAt || (it.createdAt == createdAt && it.id > id))
        }

    override suspend fun findById(id: Long): MessageEntity? =
        messages.firstOrNull { it.id == id }

    override suspend fun contentMeta(id: Long): com.mobileagent.data.db.MessageContentMeta? =
        com.mobileagent.data.db.MessageContentPaging.meta(messages.firstOrNull { it.id == id })

    override suspend fun prefixUtf16Length(id: Long, sessionId: Long, cpCount: Int): Int? =
        com.mobileagent.data.db.MessageContentPaging
            .prefixUtf16Length(messages.firstOrNull { it.id == id }, sessionId, cpCount)

    override suspend fun contentRange(
        id: Long,
        sessionId: Long,
        startCp: Int,
        cpCount: Int
    ): String? =
        com.mobileagent.data.db.MessageContentPaging
            .range(messages.firstOrNull { it.id == id }, sessionId, startCp, cpCount)

    override suspend fun searchSessionPreviews(
        sessionId: Long,
        pattern: String,
        needle: String,
        backoff: Int,
        windowChars: Int,
        limit: Int
    ): List<com.mobileagent.data.db.MessageSearchHit> =
        com.mobileagent.data.db.MessageContentPaging
            .previews(messages, sessionId, pattern, needle, backoff, windowChars, limit)

    override suspend fun insert(message: MessageEntity): Long {
        val id = if (message.id == 0L) nextId++ else message.id
        messages.add(message.copy(id = id))
        return id
    }

    override suspend fun insertAll(messages: List<MessageEntity>) =
        messages.forEach { insert(it) }

    override suspend fun update(message: MessageEntity) {
        val i = messages.indexOfFirst { it.id == message.id }
        if (i >= 0) messages[i] = message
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
    override suspend fun clear() { messages.clear() }

    override suspend fun bySessionPageAfter(sessionId: Long, afterCreatedAt: Long, afterId: Long, limit: Int): List<MessageEntity> = bySessionPage(sessionId, afterId, limit)
    override suspend fun allAttachmentsJson(): List<String> = all().mapNotNull { it.attachmentsJson }
    override suspend fun findStaleStreaming(before: Long): List<MessageEntity> =
        messages.filter {
            it.role == com.mobileagent.model.ROLE_ASSISTANT &&
                it.status == STATUS_STREAMING && it.createdAt < before
        }.sortedBy { it.id }

    override suspend fun search(pattern: String, limit: Int): List<MessageEntity> {
        val keyword = pattern.trim('%').replace("\\", "")
        return messages.filter { it.content.contains(keyword) }
            .sortedByDescending { it.createdAt }
            .take(limit)
    }

}

class GoldenToolCallDao : ToolCallDao {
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

    override suspend fun insertAll(toolCalls: List<ToolCallEntity>) =
        toolCalls.forEach { insert(it) }

    override suspend fun all(): List<ToolCallEntity> = calls.toList()
    override suspend fun clear() { calls.clear() }

    override fun observeRecentWithSession(limit: Int): Flow<List<ToolCallRecordRow>> = flow {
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

class GoldenTokenStatDao : TokenStatDao {
    val rows = mutableListOf<TokenStatEntity>()

    override suspend fun since(since: Long): List<TokenStatEntity> =
        rows.filter { it.createdAt >= since }.sortedByDescending { it.createdAt }

    override suspend fun all(): List<TokenStatEntity> = rows.sortedByDescending { it.createdAt }

    override suspend fun page(limit: Int, offset: Int): List<TokenStatEntity> =
        rows.sortedByDescending { it.createdAt }.drop(offset).take(limit)

    override suspend fun count(): Int = rows.size

    override suspend fun insert(stat: TokenStatEntity): Long {
        rows.add(stat)
        return rows.size.toLong()
    }

    override suspend fun insertAll(items: List<TokenStatEntity>) { rows.addAll(items) }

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

    override suspend fun clear() { rows.clear() }
}

/** 假任务状态 DAO：只实现 AgentRunner 用到的几个方法，ID 从 1 递增。 */
internal class GoldenTaskStateDao : com.mobileagent.data.db.TaskStateDao {
    val states = mutableListOf<com.mobileagent.model.TaskStateEntity>()
    private var nextId = 1L

    override suspend fun activeBySession(sessionId: Long): com.mobileagent.model.TaskStateEntity? =
        states.filter {
            it.sessionId == sessionId && it.status == com.mobileagent.model.TASK_RUNNING
        }.maxByOrNull { it.id }

    override fun observeActiveBySession(sessionId: Long): Flow<com.mobileagent.model.TaskStateEntity?> =
        flowOf(null)

    override suspend fun latestBySession(sessionId: Long): com.mobileagent.model.TaskStateEntity? =
        states.filter { it.sessionId == sessionId }.maxByOrNull { it.id }

    override suspend fun byId(id: Long): com.mobileagent.model.TaskStateEntity? =
        states.firstOrNull { it.id == id }

    override suspend fun insert(state: com.mobileagent.model.TaskStateEntity): Long {
        val id = if (state.id == 0L) nextId++ else state.id
        states.add(state.copy(id = id))
        return id
    }

    override suspend fun update(state: com.mobileagent.model.TaskStateEntity) {
        val i = states.indexOfFirst { it.id == state.id }
        if (i >= 0) states[i] = state
    }

    override suspend fun updateCheckpoint(id: Long, checkpointJson: String, now: Long) {
        val i = states.indexOfFirst { it.id == id }
        if (i >= 0) {
            states[i] = states[i].copy(checkpointJson = checkpointJson, updatedAt = now)
        }
    }

    override suspend fun finishWithCheckpoint(
        id: Long, status: String, checkpointJson: String, now: Long
    ) {
        val i = states.indexOfFirst { it.id == id }
        if (i >= 0) {
            states[i] = states[i].copy(
                status = status, checkpointJson = checkpointJson, updatedAt = now
            )
        }
    }

    override suspend fun finishAllRunning(sessionId: Long, status: String, now: Long) {
        for (i in states.indices) {
            if (states[i].sessionId == sessionId &&
                states[i].status == com.mobileagent.model.TASK_RUNNING
            ) {
                states[i] = states[i].copy(status = status, updatedAt = now)
            }
        }
    }

    override suspend fun interruptFromMessage(
        sessionId: Long, fromMessageId: Long, status: String, now: Long
    ) {
        for (i in states.indices) {
            val s = states[i]
            if (s.sessionId == sessionId &&
                s.status == com.mobileagent.model.TASK_RUNNING &&
                (s.seedMessageId == null || s.seedMessageId >= fromMessageId)
            ) {
                states[i] = s.copy(status = status, updatedAt = now)
            }
        }
    }

    override suspend fun deleteBySessionIds(sessionIds: List<Long>) { sessionIds.forEach { deleteBySession(it) } }

    override suspend fun deleteBySession(sessionId: Long) {
        states.removeAll { it.sessionId == sessionId }
    }

    override suspend fun deleteByPersona(personaId: Long) = Unit
    override suspend fun deleteOrphans(): Int = 0
    override suspend fun clear() { states.clear() }
}
