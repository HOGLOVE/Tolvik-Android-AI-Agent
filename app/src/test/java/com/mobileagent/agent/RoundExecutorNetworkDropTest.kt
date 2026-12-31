package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.STATUS_STREAMING
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.SocketException

/**
 * 回归验证：RoundExecutor 在遭遇后台 Broken pipe 等瞬时断网时，
 * 重试前必须触发连接池清理回调（onTransientNetworkDrop）并能恢复成功；
 * 而普通 HTTP 500 重试不应误清空健康连接池。
 */
class RoundExecutorNetworkDropTest {

    private class FlakyStreamClient(
        private val firstError: Exception
    ) : OpenAiClient(baseUrl = "https://example.test/v1", apiKey = "sk-test") {
        var attempts = 0
            private set

        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            attempts++
            if (attempts == 1) {
                throw firstError
            }
            emit(StreamEvent.Content("recovered"))
            emit(
                StreamEvent.Completed(
                    content = "recovered",
                    toolCalls = emptyList(),
                    finishReason = "stop"
                )
            )
        }
    }

    private suspend fun runOnce(firstError: Exception): Pair<Int, String> {
        val messageDao = FixtureMessageDao()
        val msgId = messageDao.insert(
            MessageEntity(
                sessionId = 1L,
                role = ROLE_ASSISTANT,
                content = "",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = "test-model",
                status = STATUS_STREAMING,
                createdAt = 1L
            )
        )
        var evictCount = 0
        val client = FlakyStreamClient(firstError)
        val executor = RoundExecutor(
            messageDao = messageDao,
            clock = { 1_000L },
            texts = AgentTexts(noContent = { "" }, roundLimit = { "" }, plannerPrompt = { "" }),
            clientFactory = { _, _, _, _ -> client },
            settingsClientFactory = null,
            onTransientNetworkDrop = { evictCount++ }
        )
        val settings = AppSettings(
            providerId = "custom",
            baseUrl = "https://example.test/v1",
            apiKey = "sk-test",
            model = "test-model",
            streamEnabled = true
        )
        val progress = RequestProgress(usedModel = settings.model)
        val outcome = executor.execute(
            assistantMessageId = msgId,
            requestStartedAt = 1_000L,
            settings = settings,
            wireHistory = emptyList(),
            personaPrompt = null,
            memories = emptyList(),
            contextSummary = null,
            carryOverSnapshot = null,
            userText = "hello",
            toolSchemas = emptyList(),
            client = client,
            progress = progress,
            emitDelta = {},
            emitEvent = {}
        )
        assertEquals(2, client.attempts)
        return evictCount to outcome.content
    }

    @Test
    fun `Broken pipe 重试前触发清池回调并成功恢复`() = runTest {
        val (evicts, content) = runOnce(SocketException("Broken pipe"))
        assertEquals(1, evicts)
        assertEquals("recovered", content)
    }

    @Test
    fun `普通 HTTP 500 重试不触发清池回调`() = runTest {
        val (evicts, content) = runOnce(
            ApiHttpException(statusCode = 500, retryAfterMs = null, message = "Internal Server Error")
        )
        assertEquals(0, evicts)
        assertEquals("recovered", content)
    }
}
