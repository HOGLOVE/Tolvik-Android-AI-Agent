package com.mobileagent.data.backup

import com.mobileagent.model.DeviceScriptEntity
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.TokenStatArchiveEntity
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.TodoEntity
import com.mobileagent.model.ToolCallEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCodecTest {

    private fun payload() = BackupPayload(
        exportedAt = 123L,
        preferences = mapOf("api_key" to "s:sk-test", "auto_compress" to "b:true"),
        sessions = listOf(SessionEntity(id = 1, title = "会话", createdAt = 1, updatedAt = 2)),
        deviceScripts = listOf(
            DeviceScriptEntity(id = 1, name = "登录", stepsJson = "[]", createdAt = 5)
        ),
        messages = listOf(
            MessageEntity(
                id = 1,
                sessionId = 1,
                role = "user",
                content = "你好",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = null,
                status = STATUS_OK,
                createdAt = 1
            )
        )
    )

    @Test
    fun roundTripsAllFields() {
        val decoded = BackupCodec.decode(BackupCodec.encode(payload()))!!

        assertEquals(1, decoded.sessions.size)
        assertEquals("会话", decoded.sessions.first().title)
        assertEquals("你好", decoded.messages.first().content)
        assertEquals("s:sk-test", decoded.preferences["api_key"])
        assertEquals("登录", decoded.deviceScripts.first().name)
    }

    @Test
    fun rejectsIncompatibleVersion() {
        val json = BackupCodec.encode(payload()).replace("\"version\": 1", "\"version\": 99")

        assertNull(BackupCodec.decode(json))
    }

    @Test
    fun rejectsGarbage() {
        assertNull(BackupCodec.decode("not json at all"))
        assertNull(BackupCodec.decode(""))
    }

    @Test
    fun encodesCurrentVersionByDefault() {
        val raw = BackupCodec.encode(BackupPayload())

        assertEquals(BackupCodec.BACKUP_VERSION, BackupCodec.decode(raw)!!.version)
    }

    @Test
    fun roundTripsToolCallsAndExtensions() {
        val decoded = BackupCodec.decode(
            BackupCodec.encode(
                BackupPayload(
                    exportedAt = 42L,
                    toolCalls = listOf(
                        ToolCallEntity(
                            id = 9,
                            messageId = 3,
                            name = "run_shell",
                            argsJson = "{\"cmd\":\"ls\"}",
                            resultText = "ok",
                            ok = true,
                            elapsedMs = 12,
                            createdAt = 5
                        )
                    ),
                    extensions = mapOf("mcp_servers" to "[]", "plugins" to "[{\"id\":\"x\"}]"),
                    todos = listOf(TodoEntity(id = 1, text = "待办", done = true, createdAt = 1))
                )
            )
        )!!

        assertEquals(1, decoded.toolCalls.size)
        assertEquals(9L, decoded.toolCalls.first().id)
        assertEquals(3L, decoded.toolCalls.first().messageId)
        assertEquals("run_shell", decoded.toolCalls.first().name)
        assertEquals("{\"cmd\":\"ls\"}", decoded.toolCalls.first().argsJson)
        assertEquals(mapOf("mcp_servers" to "[]", "plugins" to "[{\"id\":\"x\"}]"), decoded.extensions)
        assertEquals(true, decoded.todos.first().done)
    }

    @Test
    fun roundTripsEmptyDatabase() {
        val decoded = BackupCodec.decode(BackupCodec.encode(BackupPayload()))!!

        assertEquals(BackupCodec.BACKUP_VERSION, decoded.version)
        assertTrue(decoded.sessions.isEmpty())
        assertTrue(decoded.messages.isEmpty())
        assertTrue(decoded.personas.isEmpty())
        assertTrue(decoded.memories.isEmpty())
        assertTrue(decoded.scheduledTasks.isEmpty())
        assertTrue(decoded.favorites.isEmpty())
        assertTrue(decoded.todos.isEmpty())
        assertTrue(decoded.deviceScripts.isEmpty())
        assertTrue(decoded.toolCalls.isEmpty())
        assertTrue(decoded.preferences.isEmpty())
        assertTrue(decoded.extensions.isEmpty())
    }

    @Test
    fun missingOptionalFieldsFallBackToDefaults() {
        val decoded = BackupCodec.decode("""{"version":1}""")!!

        assertEquals(0L, decoded.exportedAt)
        assertTrue(decoded.sessions.isEmpty())
        assertTrue(decoded.messages.isEmpty())
        assertTrue(decoded.preferences.isEmpty())
        assertTrue(decoded.extensions.isEmpty())
    }

    @Test
    fun missingVersionFieldDefaultsToCurrent() {
        val decoded = BackupCodec.decode("""{"exportedAt":9}""")!!

        assertEquals(BackupCodec.BACKUP_VERSION, decoded.version)
        assertEquals(9L, decoded.exportedAt)
    }

    @Test
    fun ignoresUnknownKeys() {
        val raw = BackupCodec.encode(payload())
            .replace("\"exportedAt\": 123,", "\"futureField\": {\"x\": 1}, \"exportedAt\": 123,")

        val decoded = BackupCodec.decode(raw)!!

        assertEquals(123L, decoded.exportedAt)
        assertEquals(1, decoded.sessions.size)
    }

    @Test
    fun rejectsPayloadWithBrokenEntity() {
        // 会话缺 title（必填）：整份备份按损坏处理，而不是静默丢掉该条
        assertNull(BackupCodec.decode("""{"version":1,"sessions":[{"id":1,"createdAt":1,"updatedAt":1}]}"""))
    }

    @Test
    fun rejectsDuplicateSessionIdsAndOrphanMessagesBeforeRestore() {
        val duplicateSessions = BackupPayload(
            sessions = listOf(
                SessionEntity(id = 1, title = "A", createdAt = 1, updatedAt = 1),
                SessionEntity(id = 1, title = "B", createdAt = 2, updatedAt = 2)
            )
        )
        val orphanMessage = BackupPayload(
            sessions = listOf(SessionEntity(id = 1, title = "A", createdAt = 1, updatedAt = 1)),
            messages = listOf(
                MessageEntity(
                    id = 7, sessionId = 99, role = "user", content = "orphan",
                    toolCallsJson = null, toolCallId = null, name = null, model = null,
                    status = STATUS_OK, createdAt = 1
                )
            )
        )

        assertNull(BackupCodec.decode(BackupCodec.encode(duplicateSessions)))
        assertNull(BackupCodec.decode(BackupCodec.encode(orphanMessage)))
    }

    @Test
    fun acceptsMessagesWhoseSessionExists() {
        val valid = payload()
        val decoded = BackupCodec.decode(BackupCodec.encode(valid))

        assertEquals(1, decoded?.messages?.size)
    }

    @Test
    fun rejectsNonObjectJson() {
        assertNull(BackupCodec.decode("[1,2,3]"))
        assertNull(BackupCodec.decode("\"just a string\""))
    }

    @Test
    fun versionBoundaryValuesAreRejected() {
        assertNull(BackupCodec.decode("""{"version":0}"""))
        assertNull(BackupCodec.decode("""{"version":-1}"""))
        assertNull(BackupCodec.decode("""{"version":2}"""))
        assertEquals(BackupCodec.BACKUP_VERSION, BackupCodec.decode("""{"version":1}""")!!.version)
    }

    @Test
    fun roundTripsUnicodeEscapesAndNullFields() {
        val payload = BackupPayload(
            sessions = listOf(
                SessionEntity(id = 7, title = "会话 · emoji 🎉", createdAt = 1, updatedAt = 2, contextSummary = null)
            ),
            messages = listOf(
                MessageEntity(
                    id = 1,
                    sessionId = 7,
                    role = "assistant",
                    content = "line1\n\"quoted\" \\ slash",
                    toolCallsJson = null,
                    toolCallId = null,
                    name = null,
                    model = null,
                    status = STATUS_OK,
                    createdAt = 1,
                    reasoningContent = null
                )
            )
        )

        val decoded = BackupCodec.decode(BackupCodec.encode(payload))!!

        assertEquals("会话 · emoji 🎉", decoded.sessions.first().title)
        assertEquals("line1\n\"quoted\" \\ slash", decoded.messages.first().content)
        assertNull(decoded.messages.first().reasoningContent)
        assertNull(decoded.messages.first().model)
    }

    // ---- token 统计备份 ----

    @Test
    fun tokenStatsRoundTripWhenPresent() {
        val withStats = payload().copy(
            tokenStats = listOf(
                TokenStatEntity(
                    id = 0,
                    createdAt = 1_700_000_000_000,
                    providerId = "openai",
                    providerName = "OpenAI",
                    model = "gpt-4o-mini",
                    promptTokens = 120,
                    completionTokens = 30,
                    cachedTokens = 0,
                    retries = 0,
                    ok = true
                )
            ),
            tokenStatsArchive = listOf(
                TokenStatArchiveEntity(
                    dimension = "day",
                    timeBucket = "1699996800000",
                    groupKey = "",
                    promptTokens = 120,
                    completionTokens = 30,
                    calls = 1,
                    okCount = 1
                )
            )
        )

        val decoded = BackupCodec.decode(BackupCodec.encode(withStats))!!

        assertEquals(1, decoded.tokenStats.size)
        assertEquals("gpt-4o-mini", decoded.tokenStats.first().model)
        assertEquals(120, decoded.tokenStats.first().promptTokens)
        assertEquals(1, decoded.tokenStatsArchive.size)
        assertEquals("day", decoded.tokenStatsArchive.first().dimension)
        assertEquals(120L, decoded.tokenStatsArchive.first().promptTokens)
    }

    @Test
    fun legacyBackupWithoutStatsStillDecodes() {
        // 老备份没有 tokenStats / tokenStatsArchive 字段：反序列化必须按空列表处理，
        // 不能让老备份恢复失败（BackupCodec 的 ignoreUnknownKeys 管未知字段，
        // 缺字段走 data class 默认值）。
        val legacyJson = BackupCodec.encode(payload())
            .replace("\"tokenStats\": [],", "")
            .replace("\"tokenStatsArchive\": [],", "")

        val decoded = BackupCodec.decode(legacyJson)!!

        assertTrue(decoded.tokenStats.isEmpty())
        assertTrue(decoded.tokenStatsArchive.isEmpty())
        assertEquals(1, decoded.sessions.size)
    }

    @Test
    fun tokenStatsRetentionStartIsDaysBeforeNow() {
        val now = 1_700_000_000_000L
        val start = BackupCodec.tokenStatsRetentionStart(now, days = 90)
        assertEquals(now - 90L * 24 * 60 * 60 * 1000, start)
        assertTrue(start < now)
    }

    @Test
    fun tokenStatsRetentionDropsOlderThanWindow() {
        val now = 1_700_000_000_000L
        val start = BackupCodec.tokenStatsRetentionStart(now, days = 90)
        val recent = TokenStatEntity(id = 0, createdAt = now - 1000, providerId = "p", providerName = "P", model = "m")
        val old = TokenStatEntity(id = 0, createdAt = start - 1, providerId = "p", providerName = "P", model = "m")

        val kept = listOf(recent, old).filter { it.createdAt >= start }

        assertEquals(1, kept.size)
        assertEquals(recent.createdAt, kept.first().createdAt)
    }
}
