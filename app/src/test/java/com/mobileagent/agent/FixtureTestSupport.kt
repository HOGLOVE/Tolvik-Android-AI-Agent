package com.mobileagent.agent

import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.data.db.ToolCallRecordRow
import com.mobileagent.data.db.MessageDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.STATUS_STREAMING
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.ToolResult
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.NonStreamChoice
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 固定任务测试夹具支撑（1.23.32）：
 * - 与 AgentRunnerTest 相同模式的内存 DAO / 可编程客户端 / 可编程工具；
 * - 统一测试结果结构 [FixtureTaskResult] 与运行登记表 [FixtureRunRegistry]。
 *
 * 全部为 JVM 纯实现（无 android.* 依赖），与生产 AgentRunner 真实管线对接，
 * 断言对象是最终构造的 [ChatRequest]（不是中间配置对象）。
 */
internal object FixtureRunRegistry {
    private val results = mutableListOf<FixtureTaskResult>()

    @Synchronized
    fun record(result: FixtureTaskResult) {
        results.add(result)
    }

    @Synchronized
    fun all(): List<FixtureTaskResult> = results.toList()

    @Synchronized
    fun clear() = results.clear()

    fun renderReport(): String = buildString {
        appendLine("fixture-report run_id=${System.currentTimeMillis()} tasks=${all().size}")
        all().forEach { appendLine(it.render()) }
    }
}

/** 统一测试结果结构：不同 Provider / 模型共用，可用于版本间对比（任务五）。 */
@Serializable
internal data class FixtureTaskResult(
    val taskId: String,
    val taskName: String,
    val provider: String,
    val model: String,
    val requestMode: String,
    val keyParams: Map<String, String>,
    val success: Boolean,
    val toolCalled: Boolean,
    val toolRounds: Int,
    val exceptionType: String? = null,
    val errorType: String? = null,
    val score: Double,
    val failureReason: String? = null,
    val runId: String = ""
) {
    fun render(): String = buildString {
        append("[").append(taskId).append("] ").append(taskName)
        append(" provider=").append(provider).append(" model=").append(model)
        append(" mode=").append(requestMode)
        append(" success=").append(success).append(" score=").append(score)
        append(" tool_called=").append(toolCalled).append(" tool_rounds=").append(toolRounds)
        keyParams.forEach { (k, v) -> append(' ').append(k).append('=').append(v) }
        exceptionType?.let { append(" exception=").append(it) }
        errorType?.let { append(" error_type=").append(it) }
        failureReason?.let { append(" failure=\"").append(it.take(120)).append('"') }
        append(" run=").append(runId)
    }
}

// ---------- 内存 DAO（与 AgentRunnerTest 同模式） ----------

internal class FixtureSessionDao : SessionDao {
    val sessions = mutableListOf<SessionEntity>()
    private var nextId = 1L

    override fun observeAll(): Flow<List<SessionEntity>> = flow { emit(sessions.toList()) }

    override fun observeByPersona(personaId: Long): Flow<List<SessionEntity>> =
        flow { emit(sessions.filter { it.personaId == personaId }) }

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

    override suspend fun findById(id: Long): SessionEntity? = sessions.firstOrNull { it.id == id }

    override suspend fun insert(session: SessionEntity): Long {
        val id = if (session.id == 0L) nextId++ else session.id
        sessions.add(session.copy(id = id))
        return id
    }

    override suspend fun insertAll(sessions: List<SessionEntity>) {
        sessions.forEach { insert(it) }
    }

    override suspend fun rename(id: Long, title: String, now: Long) {}

    override suspend fun renameIfTitleMatches(id: Long, expectedTitle: String, newTitle: String, now: Long): Int = 0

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

    override suspend fun updateMemoryCursor(id: Long, cursorId: Long) {}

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

    override suspend fun touch(id: Long, now: Long) {}

    override suspend fun delete(id: Long) {
        sessions.removeAll { it.id == id }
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

    // 标题治理状态机（DB v35）：按 SessionDao 的 WHERE 条件做条件写，命不中返回 0。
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

internal class FixtureMessageDao : MessageDao {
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

    override suspend fun lastByRoleBefore(sessionId: Long, role: String, messageId: Long): MessageEntity? =
        messages.filter { it.sessionId == sessionId && it.role == role && it.id < messageId }
            .sortedBy { it.id }.lastOrNull()

    override fun observeRecent(sessionId: Long, limit: Int): Flow<List<MessageEntity>> = flow {
        emit(messages.filter { it.sessionId == sessionId }.sortedBy { it.id }.takeLast(limit))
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

    override suspend fun bySessionPageAfter(sessionId: Long, afterCreatedAt: Long, afterId: Long, limit: Int): List<MessageEntity> = bySessionPage(sessionId, afterId, limit)
    override suspend fun allAttachmentsJson(): List<String> = all().mapNotNull { it.attachmentsJson }
    override suspend fun findStaleStreaming(before: Long): List<MessageEntity> =
        messages.filter { it.role == ROLE_ASSISTANT && it.status == STATUS_STREAMING && it.createdAt < before }
            .sortedBy { it.id }

    override suspend fun search(pattern: String, limit: Int): List<MessageEntity> {
        val keyword = pattern.trim('%').replace("\\", "")
        return messages.filter { it.content.contains(keyword) }
            .sortedByDescending { it.createdAt }
            .take(limit)
    }

}

internal class FixtureToolCallDao : ToolCallDao {
    val calls = mutableListOf<com.mobileagent.model.ToolCallEntity>()
    private var nextId = 1L

    override fun observeByMessage(messageId: Long): Flow<List<com.mobileagent.model.ToolCallEntity>> =
        flow { emit(calls.filter { it.messageId == messageId }) }

    override fun observeBySession(sessionId: Long): Flow<List<com.mobileagent.model.ToolCallEntity>> =
        flow { emit(emptyList()) }

    override suspend fun insert(call: com.mobileagent.model.ToolCallEntity): Long {
        val id = if (call.id == 0L) nextId++ else call.id
        calls.add(call.copy(id = id))
        return id
    }

    override suspend fun insertAll(toolCalls: List<com.mobileagent.model.ToolCallEntity>) {
        toolCalls.forEach { insert(it) }
    }

    override suspend fun all(): List<com.mobileagent.model.ToolCallEntity> = calls.toList()

    override suspend fun clear() {
        calls.clear()
    }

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


internal class FixtureTokenStatDao : TokenStatDao {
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

// ---------- 可编程工具与客户端 ----------

/** 可编程工具：按名调用并返回固定文本（含可选附件），记录调用次数与参数。 */
internal class FixtureTool(
    override val name: String,
    private val resultText: String = "ok",
    private val resultAttachments: List<Attachment> = emptyList()
) : AgentTool {
    override val description = "fixture tool $name"
    override val requiredArgs = emptyList<String>()
    var invocations = 0
    val arguments = mutableListOf<JsonObject>()

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("q") {
            put("type", "string")
            put("description", "参数")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        invocations++
        arguments.add(args)
        return ToolResult.ok(resultText, resultAttachments)
    }
}

/** 一轮脚本应答：正文 / 工具调用 / usage / 思考增量 / 可选网络错误（驱动重试）。 */
internal data class ScriptedRound(
    val content: String = "",
    val toolCalls: List<WireToolCall> = emptyList(),
    val usage: WireUsage? = null,
    val reasoning: String? = null,
    /** 非空时该轮直接抛 IOException（不消耗脚本正文），用于重试与失败场景。 */
    val error: java.io.IOException? = null,
    val finishReason: String = "stop"
)

/**
 * 可编程 OpenAiClient：流式与非流式都从同一脚本序列取轮次，捕获全部最终请求。
 * 重试安全：脚本耗尽后重复最后一轮（与 AgentRunnerTest.FakeClient 一致）。
 */
internal class ScriptedClient(private val rounds: List<ScriptedRound>) :
    OpenAiClient(baseUrl = "http://localhost", apiKey = "test-key") {

    val requests = mutableListOf<ChatRequest>()
    val modes = mutableListOf<String>()
    private var index = 0

    private fun next(): ScriptedRound {
        val round = rounds[index.coerceAtMost(rounds.size - 1)]
        if (index < rounds.size - 1) index++
        return round
    }

    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
        requests.add(request)
        modes.add("stream")
        val round = next()
        round.error?.let { throw it }
        round.reasoning?.takeIf { it.isNotEmpty() }?.let { emit(StreamEvent.Reasoning(it)) }
        if (round.content.isNotEmpty()) emit(StreamEvent.Content(round.content))
        emit(StreamEvent.Completed(round.content, round.toolCalls, finishReason = round.finishReason, usage = round.usage))
    }

    override fun chat(request: ChatRequest): NonStreamResponse {
        requests.add(request)
        modes.add("chat")
        val round = next()
        round.error?.let { throw it }
        return NonStreamResponse(
            choices = listOf(
                NonStreamChoice(
                    message = WireMessage(
                        role = "assistant",
                        content = JsonPrimitive(round.content),
                        toolCalls = round.toolCalls
                    )
                )
            ),
            usage = round.usage
        )
    }

    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
}

/** 便捷：构造一条工具调用脚本（与 AgentRunnerTest.toolCall 同构）。 */
internal fun toolCall(id: String, name: String, args: String) =
    WireToolCall(id = id, function = WireFunctionCall(name = name, arguments = args))

// ---------- 设置与 Runner 构造 ----------

internal fun fixtureSettings(
    model: String = "gpt-4o-mini",
    vararg enabled: String,
    stream: Boolean = true,
    temperature: Double = 0.7,
    thinkingLevel: com.mobileagent.model.ThinkingLevel = com.mobileagent.model.ThinkingLevel.OFF,
    deviceVision: Boolean = false,
    maxRounds: Int = 4
) = AppSettings(
    baseUrl = "https://api.openai.com/v1",
    apiKey = "sk-fixture-key",
    providerId = "openai",
    model = model,
    enabledTools = enabled.toSet(),
    maxToolRounds = maxRounds,
    deviceVision = deviceVision,
    streamEnabled = stream,
    temperature = temperature,
    thinkingLevel = thinkingLevel
)

internal fun fixtureRunner(
    sessionDao: FixtureSessionDao = FixtureSessionDao(),
    messageDao: FixtureMessageDao = FixtureMessageDao(),
    toolCallDao: FixtureToolCallDao = FixtureToolCallDao(),
    tokenStatDao: FixtureTokenStatDao = FixtureTokenStatDao(),
    tools: List<AgentTool> = emptyList(),
    client: OpenAiClient
): AgentRunner = AgentRunner(
    sessionDao,
    messageDao,
    toolCallDao,
    ToolRegistry { if (tools.isEmpty()) emptyList() else listOf(BuiltinToolSource(tools)) },
    tokenStatDao,
    clock = { 1_000L },
    clientFactory = { _, _, _, _ -> client }
)

/** 便捷：从捕获请求中提取全部消息的文本内容拼串（断言用）。 */
internal fun ChatRequest.flattenedContent(): String = messages.joinToString("\n") { m ->
    (m.content as? JsonPrimitive)?.content ?: m.content.toString()
}
