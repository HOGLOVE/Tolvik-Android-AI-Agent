package com.mobileagent.agent

import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.data.task.ToolCallDigest
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.TaskStateDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.data.db.ToolCallRecordRow
import com.mobileagent.data.task.TaskSnapshot
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.data.task.TaskStep
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_INTERRUPTED
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.STATUS_STREAMING
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.model.encodeAttachments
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.mobileagent.model.ToolResult
import com.mobileagent.model.Verbosity

class AgentRunnerTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class FakeSessionDao : SessionDao {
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

        // 标题治理状态机（DB v35）：语义对齐 SessionDao 里的 UPDATE ... WHERE 条件，
        // 命不中条件返回 0，与 SQLite 的 changed-rows 一致。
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

    private class FakeMessageDao : MessageDao {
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

        override suspend fun bySessionPageAfter(sessionId: Long, afterCreatedAt: Long, afterId: Long, limit: Int): List<MessageEntity> = bySessionPage(sessionId, afterId, limit)
        override suspend fun allAttachmentsJson(): List<String> = all().mapNotNull { it.attachmentsJson }
        override suspend fun findStaleStreaming(before: Long): List<MessageEntity> =
            messages.filter {
                it.role == ROLE_ASSISTANT && it.status == STATUS_STREAMING && it.createdAt < before
            }.sortedBy { it.id }

        override suspend fun search(pattern: String, limit: Int): List<MessageEntity> {
            val keyword = pattern.trim('%').replace("\\", "")
            return messages.filter { it.content.contains(keyword) }
                .sortedByDescending { it.createdAt }
                .take(limit)
        }

    }

    private class FakeToolCallDao : ToolCallDao {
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

    private class FakeTokenStatDao : TokenStatDao {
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

    private class RecordingTool(
        override val name: String = "echo",
        private val attachments: List<Attachment> = emptyList()
    ) : AgentTool {
        var invocations = 0
        override val description = "测试工具"
        override val requiredArgs = listOf("q")
        override fun properties(): JsonObject = buildJsonObject {
            putJsonObject("q") {
                put("type", "string")
                put("description", "查询内容")
            }
        }

        override suspend fun invoke(args: JsonObject): ToolResult {
            invocations++
            return ToolResult.ok("ok:${args.stringArg("q")}", attachments)
        }
    }

    private data class FakeRound(
        val content: String,
        val toolCalls: List<WireToolCall> = emptyList(),
        val usage: WireUsage? = null,
        /** 该轮的思考过程增量；非空时先于正文发出 Reasoning 事件。 */
        val reasoning: String? = null
    )

    private class FakeClient(private val rounds: List<FakeRound>) :
        OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {

        val requests = mutableListOf<ChatRequest>()
        private var index = 0

        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            requests.add(request)
            val round = rounds[minOf(index, rounds.size - 1)]
            index++
            round.reasoning?.takeIf { it.isNotEmpty() }?.let { emit(StreamEvent.Reasoning(it)) }
            if (round.content.isNotEmpty()) emit(StreamEvent.Content(round.content))
            emit(StreamEvent.Completed(round.content, round.toolCalls, finishReason = "stop", usage = round.usage))
        }

        override fun chat(request: ChatRequest): NonStreamResponse =
            throw UnsupportedOperationException("test uses stream")

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private class ChatClient(private val reply: String) :
        OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {

        var chatted = false

        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow { }

        override fun chat(request: ChatRequest): NonStreamResponse {
            chatted = true
            return NonStreamResponse(
                choices = listOf(
                    NonStreamChoice(message = WireMessage(role = "assistant", content = JsonPrimitive(reply)))
                )
            )
        }

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private fun toolCall(id: String, name: String, args: String) =
        WireToolCall(id = id, function = WireFunctionCall(name = name, arguments = args))

    private fun settings(
        vararg enabled: String,
        maxRounds: Int = 4,
        deviceVision: Boolean = false
    ) = AppSettings(
        baseUrl = "https://api.openai.com/v1",
        apiKey = "test-key",
        providerId = "openai",
        enabledTools = enabled.toSet(),
        maxToolRounds = maxRounds,
        deviceVision = deviceVision
    )

    @Test
    fun `备用模型引用会连同供应商连接槽一起切换`() {
        val primary = settings().copy(
            providerId = "openai",
            apiKey = "sk-openai",
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
            fallbackModel = "kimi@kimi-k2",
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = "openai",
                    apiKey = "sk-openai",
                    baseUrl = "https://api.openai.com/v1",
                    model = "gpt-4o-mini"
                ),
                ProviderConfig(
                    providerId = "kimi",
                    apiKey = "sk-kimi",
                    baseUrl = "https://api.moonshot.cn/v1",
                    model = "kimi-k2"
                )
            )
        )
        val requests = requestModelSettings(primary)
        assertEquals(2, requests.size)
        assertEquals("openai", requests[0].providerId)
        assertEquals("gpt-4o-mini", requests[0].model)
        assertEquals("kimi", requests[1].providerId)
        assertEquals("https://api.moonshot.cn/v1", requests[1].baseUrl)
        assertEquals("sk-kimi", requests[1].apiKey)
        assertEquals("kimi-k2", requests[1].model)
    }

    @Test
    fun `旧格式备用模型仍沿用当前供应商`() {
        val primary = settings().copy(fallbackModel = "gpt-4.1-mini")
        val requests = requestModelSettings(primary)
        assertEquals(2, requests.size)
        assertEquals("openai", requests[1].providerId)
        assertEquals("gpt-4.1-mini", requests[1].model)
    }

    @Test
    fun `empty enabled tools sends no tool definitions`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        val runner = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "hello", settings(), personaPrompt = null).toList()

        assertNull(client.requests.single().tools)
    }

    @Test
    fun `tool schema uses object wrapper with properties and required`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        val runner = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "hello", settings("echo"), personaPrompt = null).toList()

        val params = client.requests.single().tools!!.single().function!!.parameters
        assertEquals("object", params["type"]!!.jsonPrimitive.content)
        assertNotNull(params["properties"]!!.jsonObject["q"])
        assertEquals(
            listOf("q"),
            params["required"]!!.jsonArray.map { it.jsonPrimitive.content }
        )
    }

    @Test
    fun `executes tool call then finishes`() = runTest {
        val tool = RecordingTool()
        val messageDao = FakeMessageDao()
        val client = FakeClient(
            listOf(
                FakeRound("", listOf(toolCall("c1", "echo", "{\"q\":\"hi\"}"))),
                FakeRound("done")
            )
        )
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val events = runner.run(1L, "hello", settings("echo"), personaPrompt = null).toList()

        assertEquals(1, tool.invocations)
        assertEquals(2, client.requests.size)
        assertTrue(events.any { it is AgentEvent.ToolEnd && it.ok })
        assertTrue(events.any { it is AgentEvent.Finished })
    }

    @Test
    fun `stops after max tool rounds`() = runTest {
        val tool = RecordingTool()
        val client = FakeClient(listOf(FakeRound("", listOf(toolCall("c1", "echo", "{\"q\":\"x\"}")))))
        val runner = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "hello", settings("echo", maxRounds = 2), personaPrompt = null).toList()

        assertEquals(1, tool.invocations)
        assertEquals(2, client.requests.size)
    }

    @Test
    fun `zero max rounds keeps running past any fixed limit`() = runTest {
        val tool = RecordingTool()
        // 12 轮工具调用（超过旧默认上限 8）+ 最后的收尾回复。
        // 参数逐轮变化：1.21.34 起 LoopDetector 会拦截「同参同工具」连发（防空转），
        // 本测试验证的是「无固定轮次上限」，与防空转语义正交。
        val client = FakeClient(
            List(12) { FakeRound("", listOf(toolCall("c$it", "echo", "{\"q\":\"x$it\"}"))) } + FakeRound("done")
        )
        val messageDao = FakeMessageDao()
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val events = runner.run(1L, "hello", settings("echo", maxRounds = 0), personaPrompt = null).toList()

        assertEquals(12, tool.invocations)
        assertEquals(13, client.requests.size)
        // 不限制时轮次事件不带上限，也不会出现「已达到最大」的截断消息
        val roundEvents = events.filterIsInstance<AgentEvent.Round>()
        assertEquals(13, roundEvents.size)
        assertTrue(roundEvents.all { it.max == 0 })
        assertTrue(messageDao.messages.none { it.content.contains("已达到最大工具调用轮次") })
    }

    @Test
    fun `image attachment becomes multimodal content`() = runTest {
        val image = folder.newFile("pic.png")
        image.writeBytes(byteArrayOf(1, 2, 3, 4))
        val attachmentsJson = encodeAttachments(
            listOf(
                Attachment(
                    path = image.absolutePath,
                    name = "pic.png",
                    mime = "image/png",
                    kind = Attachment.KIND_IMAGE
                )
            )
        )
        val messageDao = FakeMessageDao()
        messageDao.messages.add(
            MessageEntity(
                id = 1,
                sessionId = 1L,
                role = "user",
                content = "看图",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = null,
                status = STATUS_OK,
                createdAt = 0,
                attachmentsJson = attachmentsJson
            )
        )
        val client = FakeClient(listOf(FakeRound("ok")))
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "hi", settings("echo"), personaPrompt = null).toList()

        val withImage = client.requests.single().messages
            .filter { it.content is JsonArray }
            .flatMap { (it.content as JsonArray) }
            .filterIsInstance<JsonObject>()
        assertTrue(withImage.any { it["type"]?.jsonPrimitive?.content == "image_url" })
    }

    @Test
    fun `tool image is injected as a vision message when enabled`() = runTest {
        val tool = snappingTool()
        val client = FakeClient(
            listOf(
                FakeRound("", listOf(toolCall("c1", "snap", "{}"))),
                FakeRound("done")
            )
        )
        val runner = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "看看屏幕", settings("snap", deviceVision = true), personaPrompt = null).toList()

        val messages = client.requests.last().messages
        val toolIndex = messages.indexOfFirst { it.role == "tool" && it.toolCallId == "c1" }
        assertTrue("工具结果应在请求历史里", toolIndex >= 0)

        val injected = messages.getOrNull(toolIndex + 1)
        assertEquals("user", injected?.role)
        val images = (injected?.content as JsonArray).filterIsInstance<JsonObject>()
            .filter { it["type"]?.jsonPrimitive?.content == "image_url" }
        assertEquals(1, images.size)
        val url = (images.single()["image_url"] as JsonObject)["url"]?.jsonPrimitive?.content
        assertTrue(url.orEmpty().startsWith("data:image/jpeg;base64,"))
    }

    @Test
    fun `tool image is not sent when vision disabled`() = runTest {
        val tool = snappingTool()
        val client = FakeClient(
            listOf(
                FakeRound("", listOf(toolCall("c1", "snap", "{}"))),
                FakeRound("done")
            )
        )
        val runner = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "看看屏幕", settings("snap"), personaPrompt = null).toList()

        val images = client.requests.last().messages
            .filter { it.content is JsonArray }
            .flatMap { (it.content as JsonArray) }
            .filterIsInstance<JsonObject>()
            .filter { it["type"]?.jsonPrimitive?.content == "image_url" }
        assertTrue("关开关时不应带图片", images.isEmpty())
    }

    /** 会返回一张图片附件的工具（如 device 截屏）。建工具时要调一次、别放进每次重算的 provider。 */
    private fun snappingTool(): RecordingTool {
        val image = folder.newFile("shot.jpg")
        image.writeBytes(byteArrayOf(9, 8, 7))
        return RecordingTool(
            name = "snap",
            attachments = listOf(
                Attachment(image.absolutePath, "shot.jpg", "image/jpeg", Attachment.KIND_IMAGE)
            )
        )
    }

    @Test
    fun `records token usage for each round`() = runTest {
        val statDao = FakeTokenStatDao()
        val client = FakeClient(
            listOf(
                FakeRound(
                    "",
                    listOf(toolCall("c1", "echo", "{\"q\":\"hi\"}")),
                    usage = WireUsage(promptTokens = 100, completionTokens = 5)
                ),
                FakeRound("done", usage = WireUsage(promptTokens = 120, completionTokens = 9))
            )
        )
        val runner = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            statDao,
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "hi", settings("echo"), personaPrompt = null).toList()

        assertEquals(2, statDao.rows.size)
        assertEquals("OpenAI", statDao.rows.first().providerName)
        assertEquals(100, statDao.rows.first().promptTokens)
        assertEquals(9, statDao.rows.last().completionTokens)
        assertTrue(statDao.rows.all { it.ok })
    }

    /** 指定模型必失败，用于验证降级到备用模型。 */
    private class FailingModelClient(private val failModel: String, private val reply: String) :
        OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {

        val requestedModels = mutableListOf<String>()

        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            requestedModels += request.model
            if (request.model == failModel) throw IOException("boom")
            emit(StreamEvent.Completed(reply, emptyList(), finishReason = "stop"))
        }

        override fun chat(request: ChatRequest): NonStreamResponse =
            throw UnsupportedOperationException("test uses stream")

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    @Test
    fun `falls back to fallback model when primary keeps failing`() = runTest {
        val statDao = FakeTokenStatDao()
        val client = FailingModelClient(failModel = "primary", reply = "ok")
        val runner = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            statDao,
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )
        val settings = settings("echo").copy(model = "primary", fallbackModel = "backup")

        val events = runner.run(1L, "hi", settings, personaPrompt = null).toList()

        assertTrue(client.requestedModels.contains("primary"))
        assertTrue(client.requestedModels.contains("backup"))
        assertTrue(events.any { it is AgentEvent.Finished })
        assertTrue(events.none { it is AgentEvent.Error })
        // token 统计必须记实际请求的模型（backup），不能记成主模型，否则按模型分组会串
        assertEquals(listOf("backup"), statDao.rows.map { it.model })
    }

    /**
     * 第一次以 400 报文点名拒绝采样参数，之后正常回复。用于验证 O1 的反应式降级
     * 真的走完了「收到 400 → 置标记 → 重发一次 → 成功」，而不是只做判定。
     */
    private class RejectOnceClient(private val reply: String) :
        OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {

        val requests = mutableListOf<ChatRequest>()

        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            requests += request
            if (requests.size == 1) {
                throw IOException(
                    "HTTP 400 Bad Request: {\"error\":{\"message\":" +
                        "\"temperature is not supported for this model\"}}"
                )
            }
            emit(StreamEvent.Content(reply))
            emit(StreamEvent.Completed(reply, emptyList(), finishReason = "stop"))
        }

        override fun chat(request: ChatRequest): NonStreamResponse =
            throw UnsupportedOperationException("test uses stream")

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    @Test
    fun `400 点名采样参数后自动去掉该字段重发并成功`() = runTest {
        val messageDao = FakeMessageDao()
        val client = RejectOnceClient("降级后的回答")
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )
        val settings = settings("echo").copy(model = "deepseek-chat")

        val events = runner.run(1L, "hi", settings, personaPrompt = null).toList()

        // 必须重发一次，而不是把 400 直接抛给用户
        assertEquals("应重发一次而不是直接失败", 2, client.requests.size)
        assertNotNull("首次请求本该带 temperature", client.requests[0].temperature)
        assertNull("降级后不能再带 temperature", client.requests[1].temperature)
        assertNull("降级后不能再带 reasoning_effort", client.requests[1].reasoningEffort)
        assertTrue(events.any { it is AgentEvent.Finished })
        assertTrue("降级成功后不该冒出错误事件", events.none { it is AgentEvent.Error })
        // 降级后正常收尾，助手消息不能停在失败态
        val assistant = messageDao.messages.single { it.role == ROLE_ASSISTANT }
        assertEquals(STATUS_OK, assistant.status)
    }

    // ---------- 流式中断：可重试判定（A2）与流式终态收尾（A1） ----------

    /**
     * 可脚本化的流式客户端：[failures] 按请求次序抛出（可先吐出 [partialContent] /
     * [partialReasoning] 再抛，模拟「流到一半被掐断」），之后正常返回 [reply]。
     */
    private class FlakyStreamClient(
        private val failures: List<Throwable>,
        private val partialContent: String = "",
        private val partialReasoning: String = "",
        private val reply: String = "重试后的回答"
    ) : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {

        val requests = mutableListOf<ChatRequest>()

        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            requests += request
            val failure = failures.getOrNull(requests.size - 1)
            if (failure != null) {
                if (partialReasoning.isNotEmpty()) emit(StreamEvent.Reasoning(partialReasoning))
                if (partialContent.isNotEmpty()) emit(StreamEvent.Content(partialContent))
                throw failure
            }
            emit(StreamEvent.Content(reply))
            emit(StreamEvent.Completed(reply, emptyList(), finishReason = "stop"))
        }

        override fun chat(request: ChatRequest): NonStreamResponse =
            throw UnsupportedOperationException("test uses stream")

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    @Test
    fun `流式中断判定命中上游掐流与 HTTP 0 占位`() {
        assertTrue(isRetryableStreamInterruption(IOException("stream was reset: CANCEL")))
        // 插件桥没拿到状态码时兜成 HTTP 0，报文里还夹着上游原文
        assertTrue(
            isRetryableStreamInterruption(
                IOException("Error: 上游流式 HTTP 0: 错误: stream was reset: CANCEL (main.js#783)")
            )
        )
        assertTrue(isRetryableStreamInterruption(IOException("上游流式 HTTP 0")))
        // 常见连接中断原文，判定不区分大小写
        assertTrue(isRetryableStreamInterruption(IOException("SoCkeT HaNg Up")))
        assertTrue(isRetryableStreamInterruption(IOException("ECONNRESET")))
    }

    @Test
    fun `普通超时与无关异常不命中流式中断判定`() {
        assertFalse(isRetryableStreamInterruption(IOException("timeout")))
        assertFalse(isRetryableStreamInterruption(IOException("HTTP 400 Bad Request: bad request")))
        assertFalse(isRetryableStreamInterruption(IllegalStateException("boom")))
        // 没有消息文本的异常无从判定，按不可重试处理
        assertFalse(isRetryableStreamInterruption(IOException()))
    }

    @Test
    fun `未收到任何增量时流中断自动重试并成功`() = runTest {
        val messageDao = FakeMessageDao()
        val client = FlakyStreamClient(failures = listOf(IOException("stream was reset: CANCEL")))
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val events = runner.run(1L, "hi", settings("echo"), personaPrompt = null).toList()

        assertEquals("一个增量都没收到，应当自动重试一次", 2, client.requests.size)
        assertTrue(events.any { it is AgentEvent.Finished })
        assertTrue("重试成功后不该冒出错误事件", events.none { it is AgentEvent.Error })
        val assistant = messageDao.messages.single { it.role == ROLE_ASSISTANT }
        // A1：首次失败时 finally 兜底写过 STATUS_ERROR，重试前必须复位回 STREAMING，
        // 否则成功终态会被「已写过终态」的保护挡掉
        assertEquals(STATUS_OK, assistant.status)
        assertEquals("重试后的回答", assistant.content)
    }

    @Test
    fun `已收到正文增量后流中断不自动重试`() = runTest {
        val messageDao = FakeMessageDao()
        val client = FlakyStreamClient(
            failures = List(10) { IOException("stream was reset: CANCEL") },
            partialContent = "半截正文"
        )
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val events = runner.run(1L, "hi", settings("echo"), personaPrompt = null).toList()

        assertEquals("已经输出过正文，重试会造成重复正文", 1, client.requests.size)
        val error = events.filterIsInstance<AgentEvent.Error>().single()
        assertEquals("stream was reset: CANCEL", error.message)
        val assistant = messageDao.messages.single { it.role == ROLE_ASSISTANT }
        assertEquals(STATUS_ERROR, assistant.status)
        assertEquals("请求失败: stream was reset: CANCEL", assistant.content)
    }

    @Test
    fun `只收到思考增量后流中断也不自动重试`() = runTest {
        val messageDao = FakeMessageDao()
        val client = FlakyStreamClient(
            failures = List(10) { IOException("stream was reset: CANCEL") },
            partialReasoning = "正在思考"
        )
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "hi", settings("echo"), personaPrompt = null).toList()

        assertEquals("reasoning 增量也算已输出，重试会重复草稿", 1, client.requests.size)
        val assistant = messageDao.messages.single { it.role == ROLE_ASSISTANT }
        assertEquals(STATUS_ERROR, assistant.status)
    }

    @Test
    fun `流式中断重试耗尽后仍按既有文案落错`() = runTest {
        val messageDao = FakeMessageDao()
        val client = FlakyStreamClient(
            failures = List(10) { IOException("stream was reset: CANCEL") }
        )
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val events = runner.run(1L, "hi", settings("echo"), personaPrompt = null).toList()

        // 首发 + 2 次重试（MAX_REQUEST_RETRIES = 2）全失败才放弃
        assertEquals(3, client.requests.size)
        val error = events.filterIsInstance<AgentEvent.Error>().single()
        assertEquals("humanize 文案维持原样", "stream was reset: CANCEL", error.message)
        val assistant = messageDao.messages.single { it.role == ROLE_ASSISTANT }
        assertEquals(STATUS_ERROR, assistant.status)
        assertEquals("请求失败: stream was reset: CANCEL", assistant.content)
    }

    @Test
    fun `流中途异常后助手消息不残留 streaming`() = runTest {
        val messageDao = FakeMessageDao()
        // 非 IOException 且不带中断特征 → 不进重试链，直接上抛
        val client = FlakyStreamClient(
            failures = List(10) { IllegalStateException("插件桥脚本错误") },
            partialContent = "半截正文"
        )
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val events = runner.run(1L, "hi", settings("echo"), personaPrompt = null).toList()

        assertEquals(1, client.requests.size)
        assertTrue(events.any { it is AgentEvent.Error })
        val assistant = messageDao.messages.single { it.role == ROLE_ASSISTANT }
        assertFalse("异常后助手消息不能残留 streaming", assistant.status == STATUS_STREAMING)
        assertEquals(STATUS_ERROR, assistant.status)
        assertEquals("请求失败: 插件桥脚本错误", assistant.content)
    }

    @Test
    fun `已收到正文后被取消不残留 streaming 且内容为中断标记`() = runTest {
        val messageDao = FakeMessageDao()
        val client = FlakyStreamClient(
            failures = List(10) { kotlinx.coroutines.CancellationException("stopped") },
            partialContent = "半截正文"
        )
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val failure = runCatching {
            runner.run(1L, "hi", settings("echo"), personaPrompt = null).toList()
        }

        assertTrue(failure.isFailure)
        assertEquals("取消不进重试链", 1, client.requests.size)
        val assistant = messageDao.messages.single { it.role == ROLE_ASSISTANT }
        assertFalse("取消后不能停留在 streaming", assistant.status == STATUS_STREAMING)
        assertEquals(STATUS_ERROR, assistant.status)
        assertTrue(assistant.content.contains("已停止"))
    }

    @Test
    fun `drops empty assistant messages from request history`() = runTest {
        val messageDao = FakeMessageDao()
        messageDao.messages.add(
            MessageEntity(
                id = 42,
                sessionId = 1L,
                role = ROLE_ASSISTANT,
                content = "",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = "m",
                status = STATUS_OK,
                createdAt = 0
            )
        )
        val client = FakeClient(listOf(FakeRound("hi")))
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "hello", settings("echo"), personaPrompt = null).toList()

        val sent = client.requests.single().messages
        assertTrue(sent.none { it.role == "assistant" && it.content == null && it.toolCalls == null })
    }

    @Test
    fun `non stream settings use chat endpoint`() = runTest {
        val client = ChatClient("hi")
        val runner = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val events = runner.run(
            1L, "hello", settings("echo").copy(streamEnabled = false), personaPrompt = null
        ).toList()

        assertTrue(client.chatted)
        assertTrue(events.any { it is AgentEvent.Finished })
    }

    @Test
    fun `deny permission does not execute tool`() = runTest {
        val tool = RecordingTool()
        val client = FakeClient(listOf(FakeRound("", listOf(toolCall("c1", "echo", "{\"q\":\"x\"}"))), FakeRound("done")))
        val runner = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )
        val denied = settings("echo").copy(toolPermission = com.mobileagent.model.ToolPermission.DENY)

        runner.run(1L, "hello", denied, personaPrompt = null).toList()

        assertEquals(0, tool.invocations)
    }

    @Test
    fun `malformed tool arguments are reported instead of silently empty`() = runTest {
        val tool = RecordingTool()
        val messageDao = FakeMessageDao()
        val client = FakeClient(
            listOf(
                // 故意给非法 JSON：旧实现会静默变成空参，工具照跑
                FakeRound("", listOf(toolCall("c1", "echo", "{not json"))),
                FakeRound("done")
            )
        )
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val events = runner.run(1L, "hello", settings("echo"), personaPrompt = null).toList()

        // 工具一次都不该被调用
        assertEquals(0, tool.invocations)
        val toolEnd = events.filterIsInstance<AgentEvent.ToolEnd>().single()
        assertTrue("参数非法应标记为失败", !toolEnd.ok)
        // 错误文本必须回灌给模型，让它看到「JSON 非法」而不是「缺少参数」
        val toolMessages = messageDao.messages.filter { it.role == "tool" }
        assertTrue(toolMessages.any { it.content.contains("参数 JSON 非法") })
    }

    @Test
    fun `cancelled round marks message as not streaming`() = runTest {
        val messageDao = FakeMessageDao()
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                throw kotlinx.coroutines.CancellationException("stopped")
            }
        }
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        val failure = runCatching {
            runner.run(1L, "hello", settings("echo"), personaPrompt = null).toList()
        }

        assertTrue(failure.isFailure)
        val assistant = messageDao.messages.single { it.role == ROLE_ASSISTANT }
        assertEquals("取消后不能停留在 streaming", com.mobileagent.model.STATUS_ERROR, assistant.status)
        assertTrue(assistant.content.contains("已停止"))
    }

    @Test
    fun `streaming leftovers are not sent back to the model`() = runTest {
        val messageDao = FakeMessageDao()
        // 历史里留一条上一轮被取消的半截 streaming 消息
        messageDao.messages += MessageEntity(
            id = 7,
            sessionId = 1,
            role = ROLE_ASSISTANT,
            content = "",
            toolCallsJson = null,
            toolCallId = null,
            name = null,
            model = "m",
            status = com.mobileagent.model.STATUS_STREAMING,
            createdAt = 500
        )
        val client = FakeClient(listOf(FakeRound("hi")))
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "hello", settings("echo"), personaPrompt = null).toList()

        val sent = client.requests.single().messages
        assertTrue(
            "半截 streaming 消息不能回灌，否则接口报 400",
            sent.none { it.role == ROLE_ASSISTANT && it.content == null && it.toolCalls == null }
        )
    }

    // ---------- trimHistoryWindow：历史裁剪 ----------

    private fun msg(id: Long, role: String) = MessageEntity(
        id = id,
        sessionId = 1L,
        role = role,
        content = "c$id",
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id
    )

    @Test
    fun `trimHistoryWindow 不足窗口时原样返回`() {
        val history = listOf(msg(1L, ROLE_USER), msg(2L, ROLE_ASSISTANT))
        assertEquals(history, trimHistoryWindow(history, 40))
    }

    @Test
    fun `trimHistoryWindow 超窗时保留尾部窗口并丢掉开头孤儿 tool`() {
        // 42 条：user(0) + 38 条孤儿 tool(1..38) + assistant(39) + tool(40,41)。
        // 条数兜底窗口有滞回（historyWindowFloorMessages）：超 40 条后回落到 80% 水位 =
        // 40 × 4 / 5 = 32 条，故窗口（32 条）= tool(10..38 孤儿) + assistant(39) + tool(40,41)：
        // 旧实现按「窗口内第一条 user」对齐会丢掉整段历史（已复现过该事故），
        // 修复后只丢窗口开头的孤儿 tool，从 assistant 起保留
        val history = buildList {
            add(msg(0L, ROLE_USER))
            repeat(38) { add(msg(it + 1L, ROLE_TOOL)) }
            add(msg(39L, ROLE_ASSISTANT))
            add(msg(40L, ROLE_TOOL))
            add(msg(41L, ROLE_TOOL))
        }
        val trimmed = trimHistoryWindow(history, 40)
        assertEquals(listOf("c39", "c40", "c41"), trimmed.map { it.content })
    }

    @Test
    fun `trimHistoryWindow 窗口全为 tool 时返回空`() {
        val history = buildList {
            add(msg(0L, ROLE_USER))
            repeat(41) { add(msg(it + 1L, ROLE_TOOL)) }
        }
        // 41 条 > 40：滞回水位 = 40 × 4 / 5 = 32 条，窗口 32 条全是 tool，无从定位非 tool 起点
        assertTrue(trimHistoryWindow(history, 40).isEmpty())
    }

    @Test
    fun `trimHistoryWindow 窗口开头是 assistant 时从 assistant 起保留`() {
        // 41 条：user(0..8) + assistant(9) + tool(10..40)。
        // 条数兜底窗口有滞回（historyWindowFloorMessages）：超 40 条后回落到 80% 水位 =
        // 40 × 4 / 5 = 32 条，故窗口（32 条）= [assistant(9), tool(10..40)]，
        // 开头即 assistant，不裁
        val history = buildList {
            add(msg(0L, ROLE_USER))
            repeat(8) { add(msg(it + 1L, ROLE_USER)) }
            add(msg(9L, ROLE_ASSISTANT))
            repeat(31) { add(msg(it + 10L, ROLE_TOOL)) }
        }
        val trimmed = trimHistoryWindow(history, 40)
        assertEquals((9L..40L).map { "c$it" }, trimmed.map { it.content })
    }

    // ---------- trimHistoryByBudget：按字符预算裁剪 ----------

    private fun longMsg(id: Long, role: String, chars: Int) = MessageEntity(
        id = id,
        sessionId = 1L,
        role = role,
        content = "x".repeat(chars),
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id
    )

    @Test
    fun `trimHistoryByBudget 预算内原样返回`() {
        val history = (1L..5L).map { longMsg(it, ROLE_USER, 10) }
        assertEquals(history, trimHistoryByBudget(history, 1000, 2))
    }

    @Test
    fun `trimHistoryByBudget 超预算时从头部裁`() {
        // 10 条 × 100 字符 = 1000，预算 300 + 至少保 2 条 → 保留尾部 3 条
        val history = (1L..10L).map { longMsg(it, ROLE_USER, 100) }
        val trimmed = trimHistoryByBudget(history, 300, 2)
        assertEquals(listOf(8L, 9L, 10L), trimmed.map { it.id })
    }

    @Test
    fun `trimHistoryByBudget 至少保留最近 N 条`() {
        // 一条 10 万字符的输出也不许把上下文削成 1 条
        val history = listOf(
            longMsg(1L, ROLE_USER, 10),
            longMsg(2L, ROLE_ASSISTANT, 10),
            longMsg(3L, ROLE_TOOL, 100_000),
            longMsg(4L, ROLE_USER, 10)
        )
        val trimmed = trimHistoryByBudget(history, 100, 3)
        assertTrue("至少保留 3 条，实际 ${trimmed.size}", trimmed.size >= 3)
        assertEquals(4L, trimmed.last().id)
    }

    @Test
    fun `trimHistoryByBudget 切点落在 tool 上时回退到 tool_calls`() {
        // 预算刚好只够最后一条 tool：切点落在 tool 上，必须向前带上 assistant(tool_calls)
        val assistant = longMsg(2L, ROLE_ASSISTANT, 10).copy(toolCallsJson = "[{\"id\":\"c1\"}]")
        val history = listOf(
            longMsg(1L, ROLE_USER, 500),
            assistant,
            longMsg(3L, ROLE_TOOL, 10)
        )
        val trimmed = trimHistoryByBudget(history, 12, 1)
        assertEquals("窗口不能以孤儿 tool 开头", ROLE_ASSISTANT, trimmed.first().role)
        assertEquals(listOf(2L, 3L), trimmed.map { it.id })
    }

    @Test
    fun `trimHistoryByBudget 空列表与零预算`() {
        assertTrue(trimHistoryByBudget(emptyList(), 100).isEmpty())
        val history = (1L..3L).map { longMsg(it, ROLE_USER, 10) }
        // maxChars<=0 视为不裁剪（与「0=不限」口径一致）
        assertEquals(history, trimHistoryByBudget(history, 0))
    }

    // ---------- clipToolOutput / wireCharCount ----------

    @Test
    fun `clipToolOutput 短内容原样返回`() {
        val text = "hello"
        assertEquals(text, clipToolOutput(text, head = 10, tail = 10))
    }

    @Test
    fun `clipToolOutput 长内容保首尾并标注省略量`() {
        val text = "A".repeat(100) + "B".repeat(100)
        val clipped = clipToolOutput(text, head = 10, tail = 5)
        assertTrue(clipped.startsWith("A".repeat(10)))
        assertTrue(clipped.endsWith("B".repeat(5)))
        assertTrue("少了省略提示", clipped.contains("已省略 185 字符"))
    }

    @Test
    fun `clipToolOutput 恰好等于阈值不截断`() {
        val text = "A".repeat(15)
        assertEquals(text, clipToolOutput(text, head = 10, tail = 5))
    }

    @Test
    fun `wireCharCount 工具消息按截断后计价`() {
        val long = longMsg(1L, ROLE_TOOL, 100_000)
        assertEquals(
            clipToolOutput(long.content).length,
            wireCharCount(long)
        )
        val user = longMsg(2L, ROLE_USER, 100_000)
        assertEquals(100_000, wireCharCount(user))
    }

    @Test
    fun `wireCharCount 思考过程只在回传开关打开时计价`() {
        val m = longMsg(1L, ROLE_ASSISTANT, 10).copy(reasoningContent = "y".repeat(90))
        // 开关关闭：思考不回灌，实际发送只有正文，计价也不该算它（1.21.11 修）
        assertEquals(10, wireCharCount(m, replayReasoning = false))
        // 开关打开：思考真的进请求，必须算，否则实际体积静默超预算
        assertEquals(100, wireCharCount(m, replayReasoning = true))
    }

    @Test
    fun `trimHistoryByBudget 关回传时不为思考扣预算`() {
        // 4 条 assistant：正文 10 字 + 思考 100 字。关闭回传时实际发送只有 40 字，
        // 预算 45 应当一条都不裁；若仍按含思考计价（440）会裁到只剩 1 条。
        val history = (1L..4L).map {
            longMsg(it, ROLE_ASSISTANT, 10).copy(reasoningContent = "x".repeat(100))
        }
        assertEquals(history, trimHistoryByBudget(history, 45, 1, replayReasoning = false))
        val trimmedOn = trimHistoryByBudget(history, 45, 1, replayReasoning = true)
        assertTrue("开关打开时思考必须计入体积", trimmedOn.size < history.size)
    }

    // ---------- spillHistoryToBudget：先压老工具输出，不裁头（1.21.13 缓存前缀稳定化） ----------

    @Test
    fun `spillHistoryToBudget 预算内返回 null`() {
        val history = (1L..3L).map { longMsg(it, ROLE_USER, 10) }
        assertNull(spillHistoryToBudget(history, 1000, minRecentMessages = 1))
    }

    @Test
    fun `spillHistoryToBudget 超预算时压缩老工具输出而不删消息`() {
        // 一条 4 万字符的工具输出（已按 clipToolOutput 计价）就吃掉 2000 预算的 1.2 倍
        val history = listOf(
            longMsg(1L, ROLE_USER, 10),
            longMsg(2L, ROLE_ASSISTANT, 10),
            longMsg(3L, ROLE_TOOL, 40_000),
            longMsg(4L, ROLE_USER, 10)
        )
        val spilled = spillHistoryToBudget(history, 2_000, minRecentMessages = 1)
        assertNotNull("超预算时应优先压缩而不是裁头", spilled)
        spilled!!
        // 关键不变式：条数、顺序、id 全部保留 —— 前缀缓存的锚点就在这里
        assertEquals(history.map { it.id }, spilled.map { it.id })
        assertTrue("工具输出必须被压短", spilled[2].content.length < history[2].content.length)
        // 占位文本由原文长度确定性生成 → 同一历史再压一次已无收益，返回 null（幂等）
        assertNull(
            "二次压缩必须幂等，否则每轮前缀都会变",
            spillHistoryToBudget(spilled, 2_000, minRecentMessages = 1)
        )
    }

    @Test
    fun `spillHistoryToBudget 不动最近 N 条里的工具输出`() {
        // 最近一条是被保护的 tool：压它等于逼模型把命令重跑一遍
        val history = listOf(
            longMsg(1L, ROLE_TOOL, 40_000),
            longMsg(2L, ROLE_TOOL, 40_000)
        )
        val spilled = spillHistoryToBudget(history, 3_000, minRecentMessages = 1)
        assertNotNull(spilled)
        spilled!!
        assertEquals("最近一条必须原样保留", history[1].content, spilled[1].content)
        assertTrue("更老的一条才该被压", spilled[0].content.length < history[0].content.length)
    }

    @Test
    fun `spillHistoryToBudget 不破坏错误行上下文`() {
        val failure = "exit=1\n" + "log\n".repeat(8_000) + "error: missing symbol Foo\n" + "tail\n".repeat(8_000)
        val history = listOf(
            longMsg(1L, ROLE_TOOL, failure.length).copy(content = failure, status = STATUS_ERROR),
            longMsg(2L, ROLE_USER, 10)
        )
        val spilled = spillHistoryToBudget(history, 2_000, minRecentMessages = 1)
        assertNull("错误日志不能被普通头尾压缩", spilled)
    }

    @Test
    fun `spillHistoryToBudget 不破坏声明为连续前缀的文件结果`() {
        val history = listOf(
            longMsg(1L, ROLE_TOOL, 40_000).copy(name = "read_file"),
            longMsg(2L, ROLE_USER, 10)
        )
        val spilled = spillHistoryToBudget(
            history,
            2_000,
            minRecentMessages = 1,
            outputPolicyFor = { name ->
                if (name == "read_file") ToolOutputPolicy(maxInlineChars = 18_000, clipMode = ToolOutputClipMode.PREFIX)
                else ToolOutputPolicy.DEFAULT
            }
        )
        assertNull("连续文件片段不能被通用头尾压缩改写", spilled)
    }

    @Test
    fun `spillHistoryToBudget 没有可压项时交回裁头`() {
        // 全是短 user 消息：压无可压，必须返回 null 让调用方回落 trimHistoryByBudget
        val history = (1L..5L).map { longMsg(it, ROLE_USER, 10) }
        assertNull(spillHistoryToBudget(history, 10, minRecentMessages = 1))
    }

    @Test
    fun `spillHistoryToBudget 压完仍远超预算时交回裁头`() {
        // 大头是不可压缩的长正文（user 消息），压完工具输出依旧超 2 倍预算
        val history = listOf(
            longMsg(1L, ROLE_TOOL, 40_000),
            longMsg(2L, ROLE_USER, 50_000)
        )
        assertNull(spillHistoryToBudget(history, 2_000, minRecentMessages = 1))
    }

    // ---- 未完成任务上下文（TaskSnapshot 注入） ----
    /** 只出现在兜底指令里的措辞；快照正文也有「不要根据工作区文件」，不能用它做反向断言。 */
    private val GUARD_ONLY_MARK = "请直接问用户要继续哪一件事"

    private fun snap(
        sessionId: Long = 3L,
        title: String = "修搜索页崩溃",
        userText: String = "搜索页点一下就崩"
    ) = TaskSnapshot(
        sessionId = sessionId,
        sessionTitle = title,
        userText = userText,
        toolCalls = listOf(
            ToolCallDigest("read_file", ok = true, argsPreview = "{}", resultPreview = "内容")
        ),
        interruptedAt = 500L
    )

    private fun runnerWith(
        client: FakeClient,
        latest: (suspend () -> TaskSnapshot?)? = null
    ) = AgentRunner(
        FakeSessionDao(),
        FakeMessageDao(),
        FakeToolCallDao(),
        ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
        FakeTokenStatDao(),
        clock = { 1000L },
        latestInterruptedTask = latest,
        clientFactory = { _, _, _, _ -> client }
    )

    @Test
    fun `长任务轮间裁头把任务原文固定在最后一轮请求的 user 消息里`() = runTest {
        val goal = "请持续执行五轮工具操作并完成这项长任务，不要中途忘记目标"
        val longArgs = """{"q":"${"x".repeat(22_000)}"}"""
        val client = FakeClient(
            List(5) { index -> FakeRound("", listOf(toolCall("long-$index", "echo", longArgs))) } +
                FakeRound("任务完成")
        )
        var taskState = TaskStateEntity(
            id = 1L,
            sessionId = 1L,
            goal = goal,
            status = "RUNNING",
            planJson = TaskStateBlock.encodeSteps(
                listOf(TaskStep(id = 1, desc = "完成五轮工具操作", status = STEP_IN_PROGRESS))
            ),
            createdAt = 1L,
            updatedAt = 1L
        )
        val taskDao = object : TaskStateDao {
            override suspend fun activeBySession(sessionId: Long): TaskStateEntity? =
                taskState.takeIf { it.sessionId == sessionId && it.status == "RUNNING" }
            override fun observeActiveBySession(sessionId: Long): Flow<TaskStateEntity?> = flowOf(null)
            override suspend fun latestBySession(sessionId: Long): TaskStateEntity? =
                taskState.takeIf { it.sessionId == sessionId }
            override suspend fun byId(id: Long): TaskStateEntity? =
                taskState.takeIf { it.id == id }
            override suspend fun insert(state: TaskStateEntity): Long {
                taskState = state.copy(id = 1L)
                return 1L
            }
            override suspend fun update(state: TaskStateEntity) { taskState = state }
            override suspend fun updateCheckpoint(id: Long, checkpointJson: String, now: Long) {
                if (taskState.id == id) {
                    taskState = taskState.copy(checkpointJson = checkpointJson, updatedAt = now)
                }
            }
            override suspend fun finishWithCheckpoint(
                id: Long, status: String, checkpointJson: String, now: Long
            ) {
                if (taskState.id == id) {
                    taskState = taskState.copy(
                        status = status, checkpointJson = checkpointJson, updatedAt = now
                    )
                }
            }
            override suspend fun finishAllRunning(sessionId: Long, status: String, now: Long) {
                if (taskState.sessionId == sessionId && taskState.status == "RUNNING") {
                    taskState = taskState.copy(status = status, updatedAt = now)
                }
            }
            override suspend fun interruptFromMessage(
                sessionId: Long, fromMessageId: Long, status: String, now: Long
            ) {
                if (taskState.sessionId == sessionId && taskState.status == "RUNNING" &&
                    (taskState.seedMessageId == null || taskState.seedMessageId!! >= fromMessageId)
                ) {
                    taskState = taskState.copy(status = status, updatedAt = now)
                }
            }
            override suspend fun deleteBySession(sessionId: Long) { }
            override suspend fun deleteBySessionIds(sessionIds: List<Long>) { sessionIds.forEach { deleteBySession(it) } }
            override suspend fun deleteByPersona(personaId: Long) { }
            override suspend fun deleteOrphans(): Int = 0
            override suspend fun clear() { }
        }
        val runner = AgentRunner(
            FakeSessionDao(),
            FakeMessageDao(),
            FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client },
            taskStateDaoOrNull = taskDao
        )

        runner.run(1L, goal, settings("echo", maxRounds = 6), personaPrompt = null).toList()

        assertEquals("应完成五轮工具调用及最终收尾", 6, client.requests.size)
        val finalRequestMessages = client.requests.last().messages
        // 1.23.9 起轮间裁头把任务原文固定在保留段之前（pinUserText）。本用例只守这一条机制：
        // 长任务裁头后，原文必须仍以 user 消息形态留在最后一轮请求里。
        // 「原文确实不在窗口、只能靠 system 状态块补回」是另一条独立机制，由下一条用例守——
        // 一条用例若接受「任一路径成立即绿」，任一机制失效都会被另一条掩盖。
        val goalInUser = finalRequestMessages.any {
            it.role == ROLE_USER && it.content.toString().contains(goal)
        }
        assertTrue(
            "1.23.9 起轮间裁头必须把任务原文固定回保留段之前，最后一轮 user 消息里仍能看到目标",
            goalInUser
        )
        // 固定生效时状态块会省略「目标」行（避免同一段原文重复注入），故这里不要求 goalInSystem。
        // 「原文确实不在窗口、只能靠状态块补回」是另一条机制，由下一条独立用例守——
        // 不能让一条用例在任一机制成功时掩盖另一条失效。
    }

    @Test
    fun `任务原文不在窗口时由 system 状态块把目标补回最后一轮请求`() = runTest {
        val goal = "请持续执行五轮工具操作并完成这项长任务，不要中途忘记目标"
        // 构造「原文压根不在回灌历史里」的现场：会话摘要水位前移到所有已入库消息之后，
        // AgentRunner 的 `allHistory.filter { it.id > summaryUpToId }` 会把包括本轮 user 消息
        // 在内的历史全部滤掉。pinUserText 只认「历史里已有的那条原文」，原文不在 items 里
        // 它无从固定——会话恢复、摘要前移、落库文本被改写都会走到这条路径，
        // 所以状态块是必须独立成立的第二道防线。
        val sessionDao = FakeSessionDao()
        sessionDao.insert(
            SessionEntity(
                id = 1L,
                title = "长任务",
                createdAt = 1L,
                updatedAt = 1L,
                contextSummary = "更早的摘要",
                summaryUpToId = 9_999L
            )
        )
        val client = FakeClient(
            List(3) { index -> FakeRound("", listOf(toolCall("r-$index", "echo", """{"q":"y"}"""))) } +
                FakeRound("任务完成")
        )
        var taskState = TaskStateEntity(
            id = 1L,
            sessionId = 1L,
            goal = goal,
            status = "RUNNING",
            planJson = TaskStateBlock.encodeSteps(
                listOf(TaskStep(id = 1, desc = "完成工具操作", status = STEP_IN_PROGRESS))
            ),
            createdAt = 1L,
            updatedAt = 1L
        )
        val taskDao = object : TaskStateDao {
            override suspend fun activeBySession(sessionId: Long): TaskStateEntity? =
                taskState.takeIf { it.sessionId == sessionId && it.status == "RUNNING" }
            override fun observeActiveBySession(sessionId: Long): Flow<TaskStateEntity?> = flowOf(null)
            override suspend fun latestBySession(sessionId: Long): TaskStateEntity? =
                taskState.takeIf { it.sessionId == sessionId }
            override suspend fun byId(id: Long): TaskStateEntity? =
                taskState.takeIf { it.id == id }
            override suspend fun insert(state: TaskStateEntity): Long {
                taskState = state.copy(id = 1L)
                return 1L
            }
            override suspend fun update(state: TaskStateEntity) { taskState = state }
            override suspend fun updateCheckpoint(id: Long, checkpointJson: String, now: Long) {
                if (taskState.id == id) {
                    taskState = taskState.copy(checkpointJson = checkpointJson, updatedAt = now)
                }
            }
            override suspend fun finishWithCheckpoint(
                id: Long, status: String, checkpointJson: String, now: Long
            ) {
                if (taskState.id == id) {
                    taskState = taskState.copy(
                        status = status, checkpointJson = checkpointJson, updatedAt = now
                    )
                }
            }
            override suspend fun finishAllRunning(sessionId: Long, status: String, now: Long) {
                if (taskState.sessionId == sessionId && taskState.status == "RUNNING") {
                    taskState = taskState.copy(status = status, updatedAt = now)
                }
            }
            override suspend fun interruptFromMessage(
                sessionId: Long, fromMessageId: Long, status: String, now: Long
            ) {
                if (taskState.sessionId == sessionId && taskState.status == "RUNNING" &&
                    (taskState.seedMessageId == null || taskState.seedMessageId!! >= fromMessageId)
                ) {
                    taskState = taskState.copy(status = status, updatedAt = now)
                }
            }
            override suspend fun deleteBySession(sessionId: Long) { }
            override suspend fun deleteBySessionIds(sessionIds: List<Long>) { sessionIds.forEach { deleteBySession(it) } }
            override suspend fun deleteByPersona(personaId: Long) { }
            override suspend fun deleteOrphans(): Int = 0
            override suspend fun clear() { }
        }
        val runner = AgentRunner(
            sessionDao,
            FakeMessageDao(),
            FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client },
            taskStateDaoOrNull = taskDao
        )

        runner.run(1L, goal, settings("echo", maxRounds = 4), personaPrompt = null).toList()

        val last = client.requests.last().messages
        assertTrue(
            "测试前提：原文不在回灌历史里，最后一轮不该有任何 user 消息带着目标",
            last.none { it.role == ROLE_USER && it.content.toString().contains(goal) }
        )
        assertTrue(
            "原文不在窗口时，system 状态块必须把任务目标补回最后一轮请求",
            last.any {
                it.role == ROLE_SYSTEM && it.content.toString().contains("【任务目标】") &&
                    it.content.toString().contains(goal)
            }
        )
    }

    @Test
    fun `带入的未完成任务快照插在摘要之后历史之前`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        val sessionDao = FakeSessionDao()
        sessionDao.insert(
            SessionEntity(
                id = 1L,
                title = "s",
                createdAt = 1L,
                updatedAt = 1L,
                contextSummary = "更早的摘要",
                summaryUpToId = null
            )
        )
        val runner = AgentRunner(
            sessionDao,
            FakeMessageDao(),
            FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(
            1L, "现在怎么了", settings(), personaPrompt = null,
            carryOver = snap()
        ).toList()

        val messages = client.requests.single().messages
        val summaryIndex = messages.indexOfFirst {
            it.role == "system" && it.content.toString().contains("更早的摘要")
        }
        val carryIndex = messages.indexOfFirst {
            it.role == "system" && it.content.toString().contains("搜索页点一下就崩")
        }
        val userIndex = messages.indexOfFirst { it.role == "user" }
        assertTrue(summaryIndex >= 0)
        assertTrue(carryIndex >= 0)
        assertTrue(userIndex >= 0)
        // 静态 system 段置顶（messages[0]），动态段保持：摘要 → 未完成任务 → 历史
        assertEquals("system", messages.first().role)
        assertTrue(summaryIndex < carryIndex)
        assertTrue(carryIndex < userIndex)
    }

    @Test
    fun `没有快照时不插入未完成任务消息`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        runnerWith(client).run(1L, "hello", settings(), personaPrompt = null).toList()

        assertTrue(
            client.requests.single().messages.none {
                it.role == "system" && it.content.toString().contains("尚未完成")
            }
        )
    }

    @Test
    fun `新会话自动注入最近一次中断任务`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        val runner = runnerWith(client) { snap() }

        // 新会话：历史里只有刚插入的这条用户消息
        runner.run(1L, "继续", settings(), personaPrompt = null).toList()

        val messages = client.requests.single().messages
        assertTrue(
            messages.any {
                it.role == "system" && it.content.toString().contains("搜索页点一下就崩")
            }
        )
        // 有快照时不再加「禁止猜任务」的兜底指令
        assertTrue(messages.none { it.content.toString().contains(GUARD_ONLY_MARK) })
    }

    @Test
    fun `老会话不会自动注入中断任务`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        val messageDao = FakeMessageDao()
        messageDao.insert(
            MessageEntity(
                sessionId = 1L,
                role = ROLE_USER,
                content = "之前的话",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = null,
                status = STATUS_OK,
                createdAt = 1L
            )
        )
        val runner = AgentRunner(
            FakeSessionDao(),
            messageDao,
            FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            latestInterruptedTask = { snap() },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "继续说", settings(), personaPrompt = null).toList()

        assertTrue(
            client.requests.single().messages.none {
                it.role == "system" && it.content.toString().contains("尚未完成")
            }
        )
    }

    @Test
    fun `用户要求继续但没有任何任务上下文时插入兜底指令`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        runnerWith(client).run(1L, "继续", settings(), personaPrompt = null).toList()

        val messages = client.requests.single().messages
        assertTrue(messages.any { it.content.toString().contains(GUARD_ONLY_MARK) })
        assertTrue(messages.any { it.content.toString().contains("recall_task") })
    }

    @Test
    fun `普通消息不加兜底指令`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        runnerWith(client).run(1L, "今天天气如何", settings(), personaPrompt = null).toList()

        assertTrue(
            client.requests.single().messages.none { it.content.toString().contains(GUARD_ONLY_MARK) }
        )
    }

    @Test
    fun `带入快照即使用户说继续也不再要兜底指令`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        runnerWith(client).run(
            1L, "继续", settings(), personaPrompt = null,
            carryOver = snap()
        ).toList()

        assertTrue(
            client.requests.single().messages.none { it.content.toString().contains(GUARD_ONLY_MARK) }
        )
    }

    @Test
    fun `默认注入简洁风格指令到系统提示词`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        runnerWith(client).run(1L, "hello", settings(), personaPrompt = null).toList()

        val system = client.requests.single().messages.single { it.role == "system" }
        assertTrue(system.content.toString().contains("结论先行"))
    }

    @Test
    fun `风格指令在人设提示词之前`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        runnerWith(client).run(
            1L, "hello", settings(), personaPrompt = "你是测试人设"
        ).toList()

        val system = client.requests.single().messages.single { it.role == "system" }
        val text = system.content.toString()
        assertTrue(text.contains("结论先行"))
        assertTrue(text.contains("你是测试人设"))
        assertTrue(
            "风格指令必须排在前面",
            text.indexOf("结论先行") < text.indexOf("你是测试人设")
        )
    }

    @Test
    fun `详细档不注入 300 字上限`() = runTest {
        val client = FakeClient(listOf(FakeRound("hi")))
        runnerWith(client).run(
            1L, "hello",
            settings().copy(verbosity = Verbosity.DETAILED),
            personaPrompt = null
        ).toList()

        val system = client.requests.single().messages.single { it.role == "system" }
        assertTrue(system.content.toString().contains("可以展开细节"))
        assertTrue(!system.content.toString().contains("300 字"))
    }

    @Test
    fun `parallel gate is per runner instance`() {
        // 父子代理共用同一进程级闸门会死锁：父协程持有 permit 等子代理，
        // 子代理的并行批次又抢同一批 permit。所以每个实例各拿一把。
        val client = FakeClient(listOf(FakeRound("hi")))
        val first = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clientFactory = { _, _, _, _ -> client }
        )
        val second = AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clientFactory = { _, _, _, _ -> client }
        )

        assertTrue(first.parallelGate !== second.parallelGate)
    }

    @Test
    fun `memories go into a standalone system message between history and new user text`() = runTest {
        val messageDao = FakeMessageDao()
        messageDao.insert(
            MessageEntity(
                sessionId = 1L,
                role = ROLE_USER,
                content = "旧提问",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = null,
                status = STATUS_OK,
                createdAt = 0
            )
        )
        messageDao.insert(
            MessageEntity(
                sessionId = 1L,
                role = ROLE_ASSISTANT,
                content = "旧回答",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = null,
                status = STATUS_OK,
                createdAt = 0
            )
        )
        val client = FakeClient(listOf(FakeRound("ok")))
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(
            1L,
            "新提问",
            settings(),
            personaPrompt = "你是测试助手",
            memories = listOf("喜欢简洁", "用中文")
        ).toList()

        val messages = client.requests.single().messages
        val memory = messages.single { it.role == ROLE_SYSTEM && it.content.toString().contains("关于用户的长期记忆") }
        val memoryText = (memory.content as JsonPrimitive).content
        assertTrue(memoryText.startsWith("关于用户的长期记忆（供参考）："))
        // 1.21.21：注入条目改为编号（编号即引用锚点），不再是 "- " 列表
        assertTrue(memoryText.contains("1. 喜欢简洁"))
        assertTrue(memoryText.contains("2. 用中文"))
        assertTrue(memoryText.contains("[1]"))

        // 记忆不再是主 system 串的一部分
        val mainSystems = messages.filter { it.role == ROLE_SYSTEM && it !== memory }
        assertTrue(mainSystems.isEmpty() || mainSystems.none { it.content.toString().contains("关于用户的长期记忆") })
        assertTrue(mainSystems.any { it.content.toString().contains("你是测试助手") })

        // 位置：全部历史之后、本轮新用户消息之前
        val memoryIndex = messages.indexOf(memory)
        val lastHistoryIndex = messages.indexOfLast { it.role == ROLE_ASSISTANT }
        val newUserIndex = messages.indexOfLast {
            it.role == ROLE_USER && (it.content as? JsonPrimitive)?.content == "新提问"
        }
        assertTrue(lastHistoryIndex in 0 until memoryIndex)
        assertTrue(newUserIndex > memoryIndex)
        assertEquals(newUserIndex, memoryIndex + 1)
    }

    // ---- 思考过程回传（1.21.10） ----
    // 开关是供应商条目级的，默认关。关时线上请求零变化，开时带 tool_calls 的
    // assistant 消息必须附 reasoning_content（DeepSeek / Kimi 否则 400）。

    private fun reasoningSettings(replay: Boolean) = settings("echo").copy(
        providerConfigs = listOf(ProviderConfig(providerId = "openai", replayReasoning = replay))
    )

    /** 一轮带思考 + tool_call，一轮收尾；返回首轮之后的（第二轮）请求。 */
    private suspend fun runWithReasoning(
        replay: Boolean,
        messageDao: FakeMessageDao = FakeMessageDao()
    ): ChatRequest {
        val client = FakeClient(
            listOf(
                FakeRound("", listOf(toolCall("c1", "echo", "{\"q\":\"hi\"}")), reasoning = "我想先回显"),
                FakeRound("done")
            )
        )
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(RecordingTool()))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )
        runner.run(1L, "hi", reasoningSettings(replay), personaPrompt = null).toList()
        return client.requests.last()
    }

    @Test
    fun `默认不回传思考过程`() = runTest {
        val messageDao = FakeMessageDao()
        val sent = runWithReasoning(replay = false, messageDao = messageDao)

        val assistantWithCalls = sent.messages.filter { it.role == ROLE_ASSISTANT && it.toolCalls != null }
        assertTrue("带 tool_calls 的 assistant 消息应在历史里", assistantWithCalls.isNotEmpty())
        assertTrue(
            "开关关时不得出现 reasoning_content（否则向不认识该字段的端点投毒）",
            sent.messages.none { it.reasoningContent != null }
        )
        // 但本地落库照旧：气泡要展示思考过程
        assertNotNull(
            "关回传不影响本地记录思考过程",
            messageDao.messages.firstOrNull { it.reasoningContent != null }?.reasoningContent
        )
    }

    @Test
    fun `开关打开后带tool_calls的assistant回传思考过程`() = runTest {
        val sent = runWithReasoning(replay = true)

        val withCalls = sent.messages.filter { it.role == ROLE_ASSISTANT && it.toolCalls != null }
        assertEquals("我想先回显", withCalls.firstOrNull()?.reasoningContent)
    }

    @Test
    fun `重放历史时不带思考过程_除非开关打开`() = runTest {
        val messageDao = FakeMessageDao()
        messageDao.messages.add(
            MessageEntity(
                id = 41,
                sessionId = 1L,
                role = ROLE_ASSISTANT,
                content = "上一轮的答复",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = null,
                status = STATUS_OK,
                createdAt = 900L,
                reasoningContent = "旧的思考"
            )
        )
        val sentOff = runWithReasoning(replay = false, messageDao = messageDao)
        assertTrue(
            "开关关时旧消息的思考过程也不能回灌",
            sentOff.messages.none { it.reasoningContent != null }
        )

        val sentOn = runWithReasoning(replay = true, messageDao = FakeMessageDao().apply {
            messages.add(
                MessageEntity(
                    id = 41, sessionId = 1L, role = ROLE_ASSISTANT, content = "上一轮的答复",
                    toolCallsJson = null, toolCallId = null, name = null, model = null,
                    status = STATUS_OK, createdAt = 900L, reasoningContent = "旧的思考"
                )
            )
        })
        assertTrue(
            "开关打开时旧消息的思考过程要一并回灌",
            sentOn.messages.any { it.reasoningContent == "旧的思考" }
        )
    }

    @Test
    fun `空正文带附件时落库与请求体都不为空`() = runTest {
        val messageDao = FakeMessageDao()
        val client = FakeClient(listOf(FakeRound("收到")))
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { emptyList() }, FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )
        val note = folder.newFile("任务.txt")
        note.writeText("把首页改成深色")

        runner.run(
            1L,
            "   ",
            settings(),
            personaPrompt = null,
            attachments = listOf(
                Attachment(note.absolutePath, "任务.txt", "text/plain", Attachment.KIND_TEXT)
            )
        ).toList()

        val stored = messageDao.messages.single { it.role == ROLE_USER }
        assertTrue("落库正文不能为空", stored.content.isNotBlank())
        assertTrue("要说明只发了附件", stored.content.contains("1 个附件"))

        val sent = client.requests.first().messages.first { it.role == ROLE_USER }
        assertNotNull("请求体里 user 消息不能丢掉 content 字段", sent.content)
        assertTrue(
            "文本附件正文仍要并进请求体",
            sent.content!!.jsonPrimitive.content.contains("把首页改成深色")
        )
    }

    @Test
    fun `无附件的空正文落库补占位而不是空串`() = runTest {
        val messageDao = FakeMessageDao()
        val client = FakeClient(listOf(FakeRound("?")))
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { emptyList() }, FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "", settings(), personaPrompt = null).toList()

        val stored = messageDao.messages.single { it.role == ROLE_USER }
        assertEquals(blankUserTextPlaceholder(0), stored.content)

        val sent = client.requests.first().messages.first { it.role == ROLE_USER }
        assertNotNull("空正文回灌时 content 不能是 null", sent.content)
        assertEquals(blankUserTextPlaceholder(0), sent.content!!.jsonPrimitive.content)
    }

    @Test
    fun `正常正文不会被占位覆盖`() = runTest {
        val messageDao = FakeMessageDao()
        val client = FakeClient(listOf(FakeRound("ok")))
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { emptyList() }, FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )

        runner.run(1L, "帮我看下日志", settings(), personaPrompt = null).toList()

        assertEquals("帮我看下日志", messageDao.messages.single { it.role == ROLE_USER }.content)
    }

    @Test
    fun `quoted prefix reaches request but never the stored message`() = runTest {
        val messageDao = FakeMessageDao()
        val client = FakeClient(listOf(FakeRound("done")))
        val runner = AgentRunner(
            FakeSessionDao(), messageDao, FakeToolCallDao(),
            ToolRegistry { emptyList() },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )
        val typed = "按这个继续"
        val prefixed = "> 引用 #7 · 你：上周的结论是什么？\n\n$typed"

        runner.run(
            1L, prefixed, settings(), personaPrompt = null, storedText = typed
        ).toList()

        // 落库/历史只存用户原话：引用前缀不该跟着进库
        assertEquals(typed, messageDao.messages.single { it.role == ROLE_USER }.content)
        // 但本轮请求里模型仍须看到前缀，否则「引用了哪条」这个信息就丢了
        val sent = client.requests.first().messages.first { it.role == ROLE_USER }
        assertTrue(sent.content.toString().contains("引用 #7"))
    }

    // ---------- historyBudgetChars（P2-10：上下文窗口 → 历史预算） ----------

    @Test
    fun `historyBudgetChars 未配置窗口回落到既有常量 48000`() {
        assertEquals(48_000, historyBudgetChars(0))
        assertEquals(48_000, historyBudgetChars(-1))
    }

    @Test
    fun `historyBudgetChars 大窗口按比例增长并受本地保护上限约束`() {
        // 1.23.111：128000 × 0.65 = 83200 tokens → 83200 × 5 ÷ 2 = 208000 字符。
        assertEquals(208_000, historyBudgetChars(128_000))
        assertEquals(LOCAL_HISTORY_MAX_CHARS, historyBudgetChars(2_000_000))
        assertEquals(LOCAL_HISTORY_MAX_CHARS, historyBudgetChars(1_048_576))
    }

    @Test
    fun `historyBudgetChars 小窗口地板不超过输入额度`() {
        // 地板取 min(24000, 输入额度字符数)。8000 窗口整段输入只有
        // 8000 × 5 ÷ 2 = 20000 字符，抬到 24000 会直接超出预检上限。
        assertEquals(20_000, historyBudgetChars(8_000))
        // 1 token 窗口：额度只有 2 字符，地板同步降到 2，不再硬抬到 24000。
        assertEquals(2, historyBudgetChars(1))
    }

    // ---------- 1.23.24：历史预算与预检同源（扣输出预留） ----------

    @Test
    fun `historyBudgetChars 扣除输出预留后按输入额度派生`() {
        // 字符换算与预检同口径（×5÷2）。
        // (128000 − 65536) × 0.65 = 40601 tokens；40601 × 5 ÷ 2 = 101502
        assertEquals(101_502, historyBudgetChars(128_000, outputReserveTokens = 65_536))
        // 预留为 0：128000 × 0.65 = 83200 → 83200 × 5 ÷ 2 = 208000
        assertEquals(208_000, historyBudgetChars(128_000, outputReserveTokens = 0))
        // 预留吃光窗口：输入额度为 0，返回 1 而不是 0——0 会被下游当成「未配置」而整段放行。
        // 该配置实际不可达：effectiveOutputReserve 会先把预留钳到窗口的 25%。
        assertEquals(1, historyBudgetChars(128_000, outputReserveTokens = 131_072))
        // 未配置窗口时回落值不受预留影响
        assertEquals(48_000, historyBudgetChars(0, outputReserveTokens = 65_536))
    }

    @Test
    fun `outputReserveFor 档位映射与预检口径一致`() {
        assertEquals(8_192, RequestBudget.outputReserveFor("none"))
        assertEquals(131_072, RequestBudget.outputReserveFor("max"))
        // 1.23.36：档位分级——low 与 none 同档，medium 居中，high 32K，无档位按 high 兜底。
        // 此前四档全为 65,536，用户把 high 降到 low 也救不回预算。
        assertEquals(32_768, RequestBudget.outputReserveFor("high"))
        assertEquals(8_192, RequestBudget.outputReserveFor("low"))
        assertEquals(16_384, RequestBudget.outputReserveFor("medium"))
        assertEquals(32_768, RequestBudget.outputReserveFor(null))
    }

    @Test
    fun `historyBudgetChars 常规窗口按比例折算`() {
        // 64000 × 0.65 = 41600 → ×5÷2 = 104000
        assertEquals(104_000, historyBudgetChars(64_000))
        // 20000 × 0.65 = 13000 → ×5÷2 = 32500
        assertEquals(32_500, historyBudgetChars(20_000))
        // 10000 × 0.65 = 6500 → ×5÷2 = 16250 → 仍低于下界 24_000，被抬住
        assertEquals(24_000, historyBudgetChars(10_000))
    }

    @Test
    fun `compressThresholdChars 落在派生预算的 0_85 以内且高于保留区`() {
        for (window in listOf(128_000, 64_000, 32_000, 8_000)) {
            val budget = historyBudgetChars(window)
            val keepRecentChars = 1_000
            val maxHistoryChars = (budget * 0.85).toInt()
            val threshold = TokenBudget.compressThresholdChars(window, keepRecentChars, maxHistoryChars)
            assertTrue(
                "window=$window threshold=$threshold 应 <= ${maxHistoryChars}",
                threshold <= maxHistoryChars
            )
            assertTrue(
                "window=$window threshold=$threshold 应 > keepRecent=$keepRecentChars",
                threshold > keepRecentChars
            )
        }
    }

    // ---- 高危工具始终确认（run_shell / device）----

    private fun highRiskRunner(tool: RecordingTool, toolName: String): AgentRunner {
        val client = FakeClient(
            listOf(FakeRound("", listOf(toolCall("c1", toolName, "{\"q\":\"x\"}"))), FakeRound("done"))
        )
        return AgentRunner(
            FakeSessionDao(), FakeMessageDao(), FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client }
        )
    }

    @Test
    fun `高危工具在全局允许下仍需确认且拒绝后不执行`() = runTest {
        val tool = RecordingTool(name = "run_shell")
        val runner = highRiskRunner(tool, "run_shell")
        var confirms = 0

        runner.run(1L, "hello", settings("run_shell"), personaPrompt = null).collect { event ->
            if (event is AgentEvent.ConfirmTool) {
                confirms++
                event.respond(ToolDecision.DENY)
            }
        }

        assertEquals(1, confirms)
        assertEquals(0, tool.invocations)
    }

    @Test
    fun `高危工具确认允许后执行`() = runTest {
        val tool = RecordingTool(name = "device")
        val runner = highRiskRunner(tool, "device")

        runner.run(1L, "hello", settings("device"), personaPrompt = null).collect { event ->
            if (event is AgentEvent.ConfirmTool) event.respond(ToolDecision.ALLOW_ONCE)
        }

        assertEquals(1, tool.invocations)
    }

    @Test
    fun `关闭高危确认开关后全局允许直接执行`() = runTest {
        val tool = RecordingTool(name = "run_shell")
        val runner = highRiskRunner(tool, "run_shell")
        var confirms = 0

        runner.run(
            1L, "hello", settings("run_shell").copy(confirmHighRisk = false), personaPrompt = null
        ).collect { if (it is AgentEvent.ConfirmTool) confirms++ }

        assertEquals(0, confirms)
        assertEquals(1, tool.invocations)
    }

    @Test
    fun `非高危工具在全局允许下不弹确认`() = runTest {
        val tool = RecordingTool(name = "echo")
        val runner = highRiskRunner(tool, "echo")
        var confirms = 0

        runner.run(1L, "hello", settings("echo"), personaPrompt = null)
            .collect { if (it is AgentEvent.ConfirmTool) confirms++ }

        assertEquals(0, confirms)
        assertEquals(1, tool.invocations)
    }

    @Test
    fun `无人值守运行时高危工具自动拒绝而不是挂起`() = runTest {
        val tool = RecordingTool(name = "run_shell")
        val runner = highRiskRunner(tool, "run_shell")
        var confirms = 0

        runner.run(
            1L, "hello", settings("run_shell"), personaPrompt = null, autoDenyConfirmation = true
        ).collect { if (it is AgentEvent.ConfirmTool) confirms++ }

        assertEquals(0, confirms)
        assertEquals(0, tool.invocations)
    }

    @Test
    fun `轮间刷新：上一轮写进库的新步骤在下一轮状态块可见`() = runTest {
        val goal = "请持续执行多轮工具操作并完成这项长任务"
        val client = FakeClient(
            listOf(
                FakeRound("", listOf(toolCall("r-0", "echo", """{"q":"x"}"""))),
                FakeRound("任务完成")
            )
        )
        var taskState = TaskStateEntity(
            id = 1L,
            sessionId = 1L,
            goal = goal,
            status = "RUNNING",
            planJson = TaskStateBlock.encodeSteps(
                listOf(TaskStep(id = 1, desc = "旧计划步骤", status = STEP_IN_PROGRESS))
            ),
            createdAt = 1L,
            updatedAt = 1L
        )
        val taskDao = object : TaskStateDao {
            override suspend fun activeBySession(sessionId: Long): TaskStateEntity? =
                taskState.takeIf { it.sessionId == sessionId && it.status == "RUNNING" }
            override fun observeActiveBySession(sessionId: Long): Flow<TaskStateEntity?> = flowOf(null)
            override suspend fun latestBySession(sessionId: Long): TaskStateEntity? =
                taskState.takeIf { it.sessionId == sessionId }
            override suspend fun byId(id: Long): TaskStateEntity? =
                taskState.takeIf { it.id == id }
            override suspend fun insert(state: TaskStateEntity): Long {
                taskState = state.copy(id = 1L)
                return 1L
            }
            override suspend fun update(state: TaskStateEntity) { taskState = state }
            override suspend fun updateCheckpoint(id: Long, checkpointJson: String, now: Long) {
                if (taskState.id == id) {
                    taskState = taskState.copy(checkpointJson = checkpointJson, updatedAt = now)
                }
            }
            override suspend fun finishWithCheckpoint(
                id: Long, status: String, checkpointJson: String, now: Long
            ) {
                if (taskState.id == id) {
                    taskState = taskState.copy(
                        status = status, checkpointJson = checkpointJson, updatedAt = now
                    )
                }
            }
            override suspend fun finishAllRunning(sessionId: Long, status: String, now: Long) {
                if (taskState.sessionId == sessionId && taskState.status == "RUNNING") {
                    taskState = taskState.copy(status = status, updatedAt = now)
                }
            }
            override suspend fun interruptFromMessage(
                sessionId: Long, fromMessageId: Long, status: String, now: Long
            ) {
                if (taskState.sessionId == sessionId && taskState.status == "RUNNING" &&
                    (taskState.seedMessageId == null || taskState.seedMessageId!! >= fromMessageId)
                ) {
                    taskState = taskState.copy(status = status, updatedAt = now)
                }
            }
            override suspend fun deleteBySession(sessionId: Long) { }
            override suspend fun deleteBySessionIds(sessionIds: List<Long>) { sessionIds.forEach { deleteBySession(it) } }
            override suspend fun deleteByPersona(personaId: Long) { }
            override suspend fun deleteOrphans(): Int = 0
            override suspend fun clear() { }
        }
        // 模拟 task(plan)：工具调用时把新计划写进库，而 AgentRunner 手里的快照还是旧的
        val planTool = object : AgentTool {
            override val name = "echo"
            override val description = "测试工具"
            override val requiredArgs = listOf("q")
            override fun properties(): JsonObject = buildJsonObject {
                putJsonObject("q") {
                    put("type", "string")
                    put("description", "查询内容")
                }
            }
            override suspend fun invoke(args: JsonObject): ToolResult {
                taskState = taskState.copy(
                    planJson = TaskStateBlock.encodeSteps(
                        listOf(TaskStep(id = 1, desc = "新计划步骤", status = STEP_IN_PROGRESS))
                    ),
                    updatedAt = 2_000L
                )
                return ToolResult.ok("ok")
            }
        }
        val runner = AgentRunner(
            FakeSessionDao(),
            FakeMessageDao(),
            FakeToolCallDao(),
            ToolRegistry { listOf(BuiltinToolSource(listOf(planTool))) },
            FakeTokenStatDao(),
            clock = { 1000L },
            clientFactory = { _, _, _, _ -> client },
            taskStateDaoOrNull = taskDao
        )

        runner.run(1L, goal, settings("echo", maxRounds = 4), personaPrompt = null).toList()

        assertEquals(2, client.requests.size)
        val firstSystem = client.requests[0].messages.filter { it.role == ROLE_SYSTEM }
        assertTrue(
            "第一轮状态块应是 run 开头的旧快照",
            firstSystem.any { it.content.toString().contains("旧计划步骤") }
        )
        val secondSystem = client.requests[1].messages.filter { it.role == ROLE_SYSTEM }
        assertTrue(
            "第二轮状态块应看到上一轮写进库的新计划（1.24.7 轮间刷新）",
            secondSystem.any { it.content.toString().contains("新计划步骤") }
        )
        assertFalse(
            "第二轮状态块不该再渲染旧快照的步骤",
            secondSystem.any { it.content.toString().contains("旧计划步骤") }
        )
    }

    // ---- 1.24.9 persistFinalOutcome 三态（CONTINUE_TOOLS / NUDGE_RETRY / DONE）----

    /** 插入一条流式占位的 assistant 消息，返回其 id（persistFinalOutcome 的入参）。 */
    private suspend fun insertStreamingAssistant(messageDao: FakeMessageDao): Long =
        messageDao.insert(
            MessageEntity(
                sessionId = 1L,
                role = ROLE_ASSISTANT,
                content = "",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = "gpt-4o-mini",
                status = STATUS_STREAMING,
                createdAt = 1000L
            )
        )

    private fun outcomeRunner(messageDao: FakeMessageDao) = AgentRunner(
        FakeSessionDao(), messageDao, FakeToolCallDao(),
        ToolRegistry { emptyList() }, FakeTokenStatDao(),
        clock = { 1000L }
    )

    @Test
    fun `persistFinalOutcome 有 tool_calls 时返回 CONTINUE_TOOLS 且不改写消息`() = runTest {
        val messageDao = FakeMessageDao()
        val runner = outcomeRunner(messageDao)
        val id = insertStreamingAssistant(messageDao)

        val signal = runner.persistFinalOutcome(
            assistantMessageId = id,
            outcome = RoundOutcome(
                content = "我先读一下配置",
                toolCalls = listOf(toolCall("call-1", "echo", "{\"q\":\"x\"}"))
            ),
            settings = settings(),
            runAttachments = emptyList()
        )

        assertEquals(AgentRunner.FinalOutcomeSignal.CONTINUE_TOOLS, signal)
        assertEquals(
            "有 tool_calls 不是收尾，消息不得被改写",
            STATUS_STREAMING,
            messageDao.findById(id)!!.status
        )
    }

    @Test
    fun `persistFinalOutcome 熔断态直接落中断态不注入续推`() = runTest {
        val messageDao = FakeMessageDao()
        val runner = outcomeRunner(messageDao)
        val id = insertStreamingAssistant(messageDao)

        val signal = runner.persistFinalOutcome(
            assistantMessageId = id,
            outcome = RoundOutcome(content = "我已经检查完配置，接下来要改代码。", toolCalls = emptyList()),
            settings = settings(),
            runAttachments = emptyList(),
            interrupted = true,
            idleNudgeCount = 0
        )

        // 1.24.13（118334f）：上下文熔断不再注入 IDLE_NUDGE_NOTICE（与 BREAKER_NOTICE 冲突），
        // 直接落 STATUS_INTERRUPTED，由 UI 的「原地续推」承接。
        assertEquals(AgentRunner.FinalOutcomeSignal.DONE, signal)
        assertEquals(
            "熔断态不得把半截计划当最终回答落库",
            STATUS_INTERRUPTED,
            messageDao.findById(id)!!.status
        )
    }

    @Test
    fun `persistFinalOutcome 熔断态用尽续推后落 STATUS_INTERRUPTED`() = runTest {
        val messageDao = FakeMessageDao()
        val runner = outcomeRunner(messageDao)
        val id = insertStreamingAssistant(messageDao)

        val signal = runner.persistFinalOutcome(
            assistantMessageId = id,
            outcome = RoundOutcome(content = "已经改完 A 文件，B 文件还没动。", toolCalls = emptyList()),
            settings = settings(),
            runAttachments = emptyList(),
            interrupted = true,
            // MAX_IDLE_NUDGES = 2，用尽后收尾
            idleNudgeCount = 2
        )

        assertEquals(AgentRunner.FinalOutcomeSignal.DONE, signal)
        val msg = messageDao.findById(id)!!
        assertEquals(STATUS_INTERRUPTED, msg.status)
        assertEquals("已完成的进度说明要保留在正文里", "已经改完 A 文件，B 文件还没动。", msg.content)
    }

    @Test
    fun `persistFinalOutcome 以行动预告收尾时先续推`() = runTest {
        val messageDao = FakeMessageDao()
        val runner = outcomeRunner(messageDao)
        val id = insertStreamingAssistant(messageDao)

        val signal = runner.persistFinalOutcome(
            assistantMessageId = id,
            outcome = RoundOutcome(content = "接下来我会先读配置，再改代码：", toolCalls = emptyList()),
            settings = settings(),
            runAttachments = emptyList()
        )

        assertEquals(AgentRunner.FinalOutcomeSignal.NUDGE_RETRY, signal)
        // 续推前应收口本轮占位消息为 STATUS_OK，避免下一轮新建消息后留下孤儿 STATUS_STREAMING 行
        assertEquals(STATUS_OK, messageDao.findById(id)!!.status)
    }

    @Test
    fun `persistFinalOutcome 正常结论返回 DONE 并落最终回答`() = runTest {
        val messageDao = FakeMessageDao()
        val runner = outcomeRunner(messageDao)
        val id = insertStreamingAssistant(messageDao)

        val signal = runner.persistFinalOutcome(
            assistantMessageId = id,
            outcome = RoundOutcome(content = "已修复，测试全绿。", toolCalls = emptyList()),
            settings = settings().copy(streamEnabled = false),
            runAttachments = emptyList()
        )

        assertEquals(AgentRunner.FinalOutcomeSignal.DONE, signal)
        val msg = messageDao.findById(id)!!
        assertEquals(STATUS_OK, msg.status)
        assertEquals("已修复，测试全绿。", msg.content)
    }

    @Test
    fun `persistFinalOutcome 空内容返回 DONE 并落错误占位`() = runTest {
        val messageDao = FakeMessageDao()
        val runner = outcomeRunner(messageDao)
        val id = insertStreamingAssistant(messageDao)

        val signal = runner.persistFinalOutcome(
            assistantMessageId = id,
            outcome = RoundOutcome(content = "", toolCalls = emptyList()),
            settings = settings(),
            runAttachments = emptyList()
        )

        assertEquals(AgentRunner.FinalOutcomeSignal.DONE, signal)
        val msg = messageDao.findById(id)!!
        assertEquals(STATUS_ERROR, msg.status)
        assertTrue(msg.content.contains("模型没有返回内容"))
    }
}
