package com.mobileagent.data.backup

import com.mobileagent.model.DeviceScriptEntity
import com.mobileagent.model.FavoriteEntity
import com.mobileagent.model.MEMORY_SOURCE_TOOL
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.ScheduledTaskEntity
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.TokenStatArchiveEntity
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.TodoEntity
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.model.TOOL_DECISION_USER_ALLOW
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * WP-0.7 JVM 段：备份 → 恢复的「Room 当前版本字段往返」深断言。
 *
 * 与 BackupCodecTest.roundTripsAllFields 的浅断言互补：这里构造一张
 * **每张表每个字段都填非零值**的 payload，encode → decode 后逐字段 assertEquals，
 * 确保新增字段（尤其 v30/v32 的会话级覆盖、消息 token 计量、记忆向量、
 * tool_calls 的 decision/toolCallId）不会在备份往返中静默丢失。
 *
 * 纯 JVM，不依赖 Android Context / Room 运行时：备份格式的往返正确性属于 BackupCodec，
 * Room 侧「清表 + 单事务回写」的顺序正确性由 RestorePipelineTest 覆盖。
 */
class BackupRoundTripDeepTest {

    /** 每个字段都给非默认值；可空字段给非空串，布尔给 true/false 混合以区分。 */
    private fun fullyPopulated(): BackupPayload = BackupPayload(
        version = BackupCodec.BACKUP_VERSION,
        exportedAt = 1_700_000_000_123L,
        preferences = mapOf(
            "api_key" to "s:sk-deep",
            "auto_compress" to "b:true",
            "thinking_level" to "s:high"
        ),
        sessions = listOf(
            SessionEntity(
                id = 11L,
                title = "深往返会话",
                createdAt = 100L,
                updatedAt = 200L,
                contextSummary = "摘要",
                summaryUpToId = 9L,
                branchFromId = 3L,
                personaId = 7L,
                memoryCursorId = 42L,
                providerOverride = "prov-x",
                modelOverride = "model-y",
                thinkingOverride = "medium",
                perfOverride = "fast"
            )
        ),
        messages = listOf(
            MessageEntity(
                id = 21L,
                sessionId = 11L,
                role = "assistant",
                content = "正文",
                toolCallsJson = "[{\"id\":\"c1\"}]",
                toolCallId = "call_abc",
                name = "bot",
                model = "model-y",
                status = STATUS_OK,
                createdAt = 300L,
                attachmentsJson = "[{\"path\":\"/p\",\"name\":\"n\",\"mime\":\"text/plain\",\"kind\":\"text\"}]",
                reasoningContent = "思考",
                promptTokens = 111,
                completionTokens = 222,
                cachedTokens = 33,
                durationMs = 4444L,
                firstTokenMs = 55L,
                reasoningMs = 66L,
                serverToolCallsJson = "[{\"s\":1}]",
                annotationsJson = "[{\"a\":1}]"
            )
        ),
        personas = listOf(
            PersonaEntity(
                id = 7L,
                name = "助手",
                systemPrompt = "你是助手",
                createdAt = 400L,
                updatedAt = 500L,
                avatarPath = "/avatar.png",
                workspaceUri = "content://ws",
                model = "model-y",
                temperature = 0.7,
                streamEnabled = true,
                maxToolRounds = 12,
                thinkingLevel = "high",
                enabledToolsJson = "[\"shell\"]",
                subAgentModel = "sub-model",
                subAgentToolsJson = "[\"web\"]",
                subAgentMaxRounds = 5
            )
        ),
        memories = listOf(
            MemoryEntity(
                id = 31L,
                content = " 记忆 内容 ",
                normalized = "记忆内容",
                category = "fact",
                pinned = true,
                enabled = false,
                personaId = 7L,
                createdAt = 600L,
                updatedAt = 700L,
                source = MEMORY_SOURCE_TOOL,
                confidence = 88,
                useCount = 3,
                lastUsedAt = 800L,
                keywords = "k1,k2",
                expiresAt = 900L,
                supersededBy = 32L,
                conflictWith = 33L,
                embedding = "0.1,0.2,0.3",
                embeddingDim = 3,
                embeddingModel = "embed-v2"
            )
        ),
        scheduledTasks = listOf(
            ScheduledTaskEntity(
                id = 41L,
                title = "每日任务",
                type = "ai",
                payload = "do something",
                personaId = 7L,
                scheduleType = "daily",
                hour = 9,
                minute = 30,
                intervalMinutes = 45,
                weekday = 3,
                skillId = "skill-x",
                enabled = true,
                lastRunAt = 1000L,
                lastResult = "ok",
                createdAt = 1100L,
                updatedAt = 1200L
            )
        ),
        favorites = listOf(
            FavoriteEntity(id = 51L, content = "收藏内容", role = "user", model = "model-y", createdAt = 1300L)
        ),
        todos = listOf(
            TodoEntity(id = 61L, text = "待办", done = true, createdAt = 1400L)
        ),
        deviceScripts = listOf(
            DeviceScriptEntity(id = 71L, name = "脚本", stepsJson = "[{\"op\":\"click\"}]", createdAt = 1500L)
        ),
        toolCalls = listOf(
            ToolCallEntity(
                id = 81L,
                messageId = 21L,
                name = "shell",
                argsJson = "{\"cmd\":\"ls\"}",
                resultText = "file1\nfile2",
                ok = true,
                elapsedMs = 1600L,
                createdAt = 1700L,
                decision = TOOL_DECISION_USER_ALLOW,
                toolCallId = "call_abc"
            )
        ),
        tokenStats = listOf(
            TokenStatEntity(
                id = 91L,
                createdAt = 1800L,
                providerId = "prov-x",
                providerName = "供应商X",
                model = "model-y",
                promptTokens = 10,
                completionTokens = 20,
                cachedTokens = 5,
                retries = 2,
                ok = true
            )
        ),
        tokenStatsArchive = listOf(
            TokenStatArchiveEntity(
                dimension = TokenStatArchiveEntity.DIM_DAY,
                timeBucket = "1700000000000",
                groupKey = "",
                promptTokens = 100L,
                completionTokens = 200L,
                cachedTokens = 50L,
                calls = 7,
                retries = 1,
                okCount = 6
            )
        ),
        extensions = mapOf(
            "mcp_servers" to "[{\"id\":\"m1\",\"headers\":\"h\"}]",
            "plugins" to "[{\"id\":\"p1\"}]"
        )
    )

    @Test
    fun `所有表所有当前版本字段经备份往返逐值相等`() {
        val original = fullyPopulated()
        val raw = BackupCodec.encode(original)
        val decoded = BackupCodec.decode(raw)
        assertNotNull("全字段 payload 必须能被同版解码", decoded)
        val d = decoded!!

        assertEquals(original.version, d.version)
        assertEquals(original.exportedAt, d.exportedAt)
        assertEquals(original.preferences, d.preferences)
        assertEquals(original.extensions, d.extensions)

        // sessions：含 v30 的 personaId/memoryCursorId 与会话级覆盖字段
        assertEquals(1, d.sessions.size)
        val s = original.sessions[0]; val ds = d.sessions[0]
        assertEquals(s.id, ds.id); assertEquals(s.title, ds.title)
        assertEquals(s.createdAt, ds.createdAt); assertEquals(s.updatedAt, ds.updatedAt)
        assertEquals(s.contextSummary, ds.contextSummary); assertEquals(s.summaryUpToId, ds.summaryUpToId)
        assertEquals(s.branchFromId, ds.branchFromId); assertEquals(s.personaId, ds.personaId)
        assertEquals(s.memoryCursorId, ds.memoryCursorId)
        assertEquals(s.providerOverride, ds.providerOverride); assertEquals(s.modelOverride, ds.modelOverride)
        assertEquals(s.thinkingOverride, ds.thinkingOverride); assertEquals(s.perfOverride, ds.perfOverride)

        // messages：含 token 计量、附件、思考、供应商 trace 字段
        assertEquals(1, d.messages.size)
        val m = original.messages[0]; val dm = d.messages[0]
        assertEquals(m.id, dm.id); assertEquals(m.sessionId, dm.sessionId)
        assertEquals(m.role, dm.role); assertEquals(m.content, dm.content)
        assertEquals(m.toolCallsJson, dm.toolCallsJson); assertEquals(m.toolCallId, dm.toolCallId)
        assertEquals(m.name, dm.name); assertEquals(m.model, dm.model); assertEquals(m.status, dm.status)
        assertEquals(m.createdAt, dm.createdAt); assertEquals(m.attachmentsJson, dm.attachmentsJson)
        assertEquals(m.reasoningContent, dm.reasoningContent)
        assertEquals(m.promptTokens, dm.promptTokens); assertEquals(m.completionTokens, dm.completionTokens)
        assertEquals(m.cachedTokens, dm.cachedTokens); assertEquals(m.durationMs, dm.durationMs)
        assertEquals(m.firstTokenMs, dm.firstTokenMs); assertEquals(m.reasoningMs, dm.reasoningMs)
        assertEquals(m.serverToolCallsJson, dm.serverToolCallsJson); assertEquals(m.annotationsJson, dm.annotationsJson)

        // personas：含子代理覆盖字段
        assertEquals(1, d.personas.size)
        val p = original.personas[0]; val dp = d.personas[0]
        assertEquals(p, dp)

        // memories：含 normalized 影子列、向量字段、来源/置信度
        assertEquals(1, d.memories.size)
        val mem = original.memories[0]; val dmem = d.memories[0]
        assertEquals(mem, dmem)

        // 其余各表逐值相等（data class equals 覆盖全部字段）
        assertEquals(original.scheduledTasks, d.scheduledTasks)
        assertEquals(original.favorites, d.favorites)
        assertEquals(original.todos, d.todos)
        assertEquals(original.deviceScripts, d.deviceScripts)
        assertEquals(original.toolCalls, d.toolCalls)
        assertEquals(original.tokenStats, d.tokenStats)
        assertEquals(original.tokenStatsArchive, d.tokenStatsArchive)
    }
}
