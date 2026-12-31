package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.stats.StatsSummary
import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class AgentBudgetGateStageTest {

    private class RecordingMessageDao : MessageDao by unusedMessageDao() {
        val inserted = mutableListOf<MessageEntity>()
        private var nextId = 100L

        override suspend fun insert(message: MessageEntity): Long {
            val id = nextId++
            inserted += message.copy(id = id)
            return id
        }

        companion object {
            private fun unusedMessageDao(): MessageDao = Proxy.newProxyInstance(
                MessageDao::class.java.classLoader,
                arrayOf(MessageDao::class.java)
            ) { _, method, _ ->
                throw UnsupportedOperationException("Unexpected MessageDao call: ${method.name}")
            } as MessageDao
        }
    }

    private fun testPlan(settings: AppSettings) = ContextBudgetManager.plan(
        settings = settings,
        systemPromptChars = 100,
        toolSchemaChars = 100,
        nativeTraceChars = 0,
        historyUsedChars = 0
    )

    @Test
    fun enterPersistsWarningAndSubTaskStopNoticeAndInvokesCallback() = runBlocking {
        val dao = RecordingMessageDao()
        var now = 1_000L
        val stage = AgentBudgetGateStage(dao, clock = { now++ })
        val warned = mutableSetOf<Long>()
        val gate = RoundBudgetGate(
            warnedSessions = warned,
            ledger = BudgetLedger(texts = AgentTexts.Default, gate = null, memberOutputBudget = 0),
            stopSignal = { "子任务 token 预算已用尽" },
            todayUsage = {
                StatsSummary(
                    promptTokens = 500L,
                    completionTokens = 350L,
                    cachedTokens = 0L,
                    requests = 2,
                    retries = 0,
                    okCount = 2,
                    failedCount = 0
                )
            },
            sessionUsage = { 100L }
        )
        var callbackNotice: String? = null
        val settings = AppSettings(model = "test-model", dailyTokenLimit = 1_000L)

        val outcome = stage.enter(
            roundBudgetGate = gate,
            settings = settings,
            sessionId = 7L,
            wireHistory = emptyList(),
            systemPromptChars = 100,
            toolSchemaCharsForBudget = 100,
            budgetPlan = testPlan(settings),
            runOutputTokens = 0,
            wrapUpStage = WrapUpStage(
                wrapUpAfterMs = null,
                wrapUpSignal = null,
                runLimits = null,
                clock = { now },
                runStartedAt = 0L,
                stallNudgeRounds = 3
            ),
            runUsedTokens = 850,
            runLimits = RunLimits(onBudgetStop = { callbackNotice = it })
        )

        assertNotNull("Stop notice must be persisted and return its message id", outcome.stopNoticeId)
        assertEquals(2, dao.inserted.size)
        assertEquals(outcome.stopNoticeId, dao.inserted.last().id)
        assertEquals("子任务 token 预算已用尽", callbackNotice)
        assertTrue(7L in warned)
    }

    @Test
    fun enterPassesThroughWithoutInsertingMessagesWhenWithinBudget() = runBlocking {
        val dao = RecordingMessageDao()
        val stage = AgentBudgetGateStage(dao, clock = { 2_000L })
        val settings = AppSettings(model = "test-model")
        val gate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = BudgetLedger(texts = AgentTexts.Default, gate = null, memberOutputBudget = 0),
            stopSignal = null,
            todayUsage = {
                StatsSummary(
                    promptTokens = 0L,
                    completionTokens = 0L,
                    cachedTokens = 0L,
                    requests = 0,
                    retries = 0,
                    okCount = 0,
                    failedCount = 0
                )
            },
            sessionUsage = { 0L }
        )

        val outcome = stage.enter(
            roundBudgetGate = gate,
            settings = settings,
            sessionId = 9L,
            wireHistory = emptyList(),
            systemPromptChars = 100,
            toolSchemaCharsForBudget = 100,
            budgetPlan = testPlan(settings),
            runOutputTokens = 0,
            wrapUpStage = WrapUpStage(
                wrapUpAfterMs = null,
                wrapUpSignal = null,
                runLimits = null,
                clock = { 2_000L },
                runStartedAt = 0L,
                stallNudgeRounds = 3
            ),
            runUsedTokens = 0,
            runLimits = null
        )

        assertNull(outcome.stopNoticeId)
        assertTrue(dao.inserted.isEmpty())
    }
}
