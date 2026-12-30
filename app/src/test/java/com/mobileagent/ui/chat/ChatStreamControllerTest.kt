package com.mobileagent.ui.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatStreamControllerTest {

    @Test
    fun snapshotRestoresLiveRoundToolAndThinkingForBackgroundSession() {
        var now = 1_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = ChatUiState(sessionId = 99L)
        val progressCalls = mutableListOf<Triple<Int, Int, String?>>()
        val controller = ChatStreamController(
            scope = scope,
            updateFor = { sid, reducer -> if (state.sessionId == sid) state = reducer(state) },
            currentState = { state },
            onProgress = { _, r, m, tool -> progressCalls += Triple(r, m, tool) },
            wallClock = { now }
        )

        try {
            controller.onRound(sessionId = 1L, index = 2, max = 10)
            controller.onReasoningDelta(sessionId = 1L, text = "先检查配置文件")
            val whileThinking = controller.snapshotFor(1L)
            assertEquals(2, whileThinking.currentRound)
            assertEquals(10, whileThinking.maxRounds)
            assertNull(whileThinking.runningTool)
            assertEquals("先检查配置文件", whileThinking.thinkingDraft)
            assertTrue(whileThinking.thinkingStreaming)

            now += 500L
            controller.onToolStart(sessionId = 1L, name = "read_file", argsJson = """{"path":"a.kt"}""")
            val whileTool = controller.snapshotFor(1L)
            assertEquals("read_file: a.kt", whileTool.runningTool)
            assertFalse(whileTool.thinkingStreaming)

            // 进入新一轮（即使前一轮未触发 onToolEnd），旧工具名必须被清空，不泄漏到新轮次通知与快照
            controller.onRound(sessionId = 1L, index = 3, max = 10)
            val nextRound = controller.snapshotFor(1L)
            assertEquals(3, nextRound.currentRound)
            assertNull(nextRound.runningTool)
            assertEquals("", nextRound.thinkingDraft)
            assertNull(progressCalls.last().third)

            // 停止/清理会话后快照立即归零
            controller.clearSession(1L)
            assertEquals(SessionStreamSnapshot(), controller.snapshotFor(1L))
        } finally {
            scope.cancel()
        }
    }
}
