package com.mobileagent

import com.mobileagent.agent.LoopDetector
import com.mobileagent.agent.WrapUpStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 审计第 27 轮（r27 / Round 30）回归测试：
 * - P2-1: TerminalSession.send 进入 writeLock 后先核对 writer === out 再置 running = true
 * - P2-2: WrapUpStage 记录已注入的内存引导消息，AgentRunner 轮中热压缩重建 wireHistory 后重新附回
 * - P2-3: OpenAiClient.generateImage / extractVideoBytesOrUrl 容错损坏的 b64_json，不抛未受检 IllegalArgumentException
 * - P2-4: SettingsViewModel.saveRecallPreset 纳入 presetMutationMutex 串行化
 * - P2-5: QuickPromptManageSheet 使用 rememberSaveable(stateSaver = QuickPromptListSaver) 保存 draft
 */
class AuditRound30RegressionTest {

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$relativePath"),
            File("app/src/main/java/com/mobileagent/$relativePath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Cannot locate source file: $relativePath (cwd=${File(".").absolutePath})")
        return file.readText()
    }

    @Test
    fun wrapUpStageRetainsEmittedNoticesForMidRunCompactionReplay() {
        var now = 1_000L
        val stage = WrapUpStage(
            wrapUpAfterMs = 10_000L,
            wrapUpSignal = { true },
            runLimits = null,
            clock = { now },
            runStartedAt = 1_000L,
            stallNudgeRounds = 3
        )
        assertTrue(stage.emittedNotices().isEmpty())

        val soft = stage.softWrapUps(round = 2, runOutputTokens = 0)
        assertEquals(1, soft.size)
        val guard = stage.loopGuard(pendingToolCalls = 1, stall = 3, signal = LoopDetector.Signal.NUDGE)
        assertTrue(guard is WrapUpStage.LoopGuard.Nudge)
        assertEquals(2, stage.emittedNotices().size)

        val runnerSrc = readSource("agent/AgentRunner.kt")
        assertTrue(
            "AgentRunner must re-append wrapUpStage.emittedNotices() after mid-run compaction",
            runnerSrc.contains("wireHistory.addAll(wrapUpStage.emittedNotices())")
        )
    }

    @Test
    fun terminalSessionSendChecksCurrentWriterBeforeSettingRunningTrue() {
        val src = readSource("data/linux/TerminalSession.kt")
        val sendBody = src.substringAfter("fun send(command: String)").substringBefore("fun interrupt(")
        val checkIdx = sendBody.indexOf("val stillCurrent = synchronized(lifecycleLock) { writer === out }")
        val runningIdx = sendBody.indexOf("_state.update { it.copy(running = true) }")
        assertTrue("send() must verify writer === out before setting running = true", checkIdx in 0 until runningIdx)
    }

    @Test
    fun openAiClientGuardsMalformedBase64DecodeForImagesAndVideos() {
        val src = readSource("net/OpenAiClient.kt")
        assertTrue(src.contains("val decoded = runCatching { Base64.getMimeDecoder().decode(it) }.getOrNull()"))
        assertTrue(src.contains("val decoded = runCatching { Base64.getMimeDecoder().decode(b64) }.getOrNull()"))
    }

    @Test
    fun settingsViewModelSaveRecallPresetUsesPresetMutationMutex() {
        val src = readSource("ui/settings/SettingsViewModel.kt")
        val saveBody = src.substringAfter("fun saveRecallPreset(name: String)").substringBefore("fun activateRecallPreset(")
        assertTrue("saveRecallPreset must acquire presetMutationMutex", saveBody.contains("presetMutationMutex.withLock"))
    }

    @Test
    fun quickPromptManageSheetUsesRememberSaveableWithQuickPromptListSaver() {
        val src = readSource("ui/panels/QuickPromptManageSheet.kt")
        assertTrue(src.contains("var draft by rememberSaveable(stateSaver = QuickPromptListSaver) { mutableStateOf(prompts) }"))
        assertFalse(src.contains("var draft by remember { mutableStateOf(prompts) }"))
    }
}
