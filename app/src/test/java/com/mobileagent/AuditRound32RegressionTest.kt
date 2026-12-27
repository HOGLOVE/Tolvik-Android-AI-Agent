package com.mobileagent

import androidx.compose.runtime.saveable.SaverScope
import com.mobileagent.model.QuickPrompt
import com.mobileagent.ui.settings.screens.MAX_SAVEABLE_QUICK_PROMPTS_CHARS
import com.mobileagent.ui.settings.screens.QuickPromptListSaver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 审计第 29 轮（r29 / Round 32）回归测试：
 * - P1-1: TokenStatsScreen 过滤结果分页渲染 + key(record.id) + Pager
 * - P1-2: ChatViewModel.regenerate / editMessage(ROLE_USER) 按会话防重入（destructiveDispatchSessions）
 * - P2-1: ExtensionRepository.trustPlugin / revokePluginTrust / updateDeclarativePlugin / setPlugin 纳入 pluginWriteMutex 且防复活已删插件
 * - P2-2: SettingsViewModel 预设写操作在 presetMutationMutex 内读取 DataStore 最新值而非过期 StateFlow
 * - P2-3: QuickPromptListSaver 超出 Binder 安全预算时返回 null，避免 TransactionTooLargeException
 * - P2-4: ChatScreen / EditMessageDialog 使用 rememberSaveable 保留编辑目标与草稿
 * - P2-5: MessageBubble / AssistantRunBubble 的 timestamp remember 包含 timeFormat key
 */
class AuditRound32RegressionTest {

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
    fun quickPromptListSaverSkipsOversizedPayloadToPreventTransactionTooLarge() {
        val normal = listOf(QuickPrompt(title = "Hello", body = "World"))
        val savedNormal = with(QuickPromptListSaver) { SaverScope { true }.save(normal) }
        assertNotNull("Normal prompt list should be saved", savedNormal)
        assertEquals(normal, QuickPromptListSaver.restore(savedNormal!!))

        val hugeBody = "x".repeat(MAX_SAVEABLE_QUICK_PROMPTS_CHARS + 1024)
        val oversized = listOf(QuickPrompt(title = "Huge", body = hugeBody))
        val savedHuge = with(QuickPromptListSaver) { SaverScope { true }.save(oversized) }
        assertNull("Oversized prompt list must return null to avoid Binder TransactionTooLargeException", savedHuge)
    }

    @Test
    fun tokenStatsScreenPaginatesFilteredRowsAndKeysRecordRows() {
        val src = readSource("ui/settings/screens/TokenStatsScreen.kt")
        assertTrue(src.contains("filteredRows.drop(start).take(TokenStats.PAGE_SIZE)"))
        assertTrue(src.contains("key(record.id)"))
        assertTrue(src.contains("pageIndex = safeFilterPage"))
    }

    @Test
    fun chatViewModelGuardsConcurrentDestructiveDispatchesPerSession() {
        val src = readSource("ui/chat/ChatViewModel.kt")
        assertTrue(src.contains("private val destructiveDispatchSessions ="))
        val regen = src.substringAfter("fun regenerate(message: MessageEntity)").substringBefore("private fun recoverOrphanRunningState")
        val edit = src.substringAfter("fun editMessage(message: MessageEntity, text: String)").substringBefore("fun branchFrom(")
        assertTrue("regenerate must guard with destructiveDispatchSessions", regen.contains("if (!destructiveDispatchSessions.add(sessionId)) return"))
        assertTrue("regenerate must release destructiveDispatchSessions on completion", regen.contains("destructiveDispatchSessions.remove(sessionId)"))
        assertTrue("editMessage must guard with destructiveDispatchSessions", edit.contains("if (!destructiveDispatchSessions.add(sessionId)) return"))
        assertTrue("editMessage must release destructiveDispatchSessions on completion", edit.contains("destructiveDispatchSessions.remove(sessionId)"))
    }

    @Test
    fun extensionRepositorySerializesAllPluginStateMutationsWithMutex() {
        val src = readSource("agent/extension/ExtensionRepository.kt")
        val trustBody = src.substringAfter("suspend fun trustPlugin(plugin: InstalledPlugin)").substringBefore("private suspend fun migrateLegacyPluginToolNames")
        val revokeBody = src.substringAfter("suspend fun revokePluginTrust(id: String)").substringBefore("suspend fun updateDeclarativePlugin")
        val updateBody = src.substringAfter("suspend fun updateDeclarativePlugin(").substringBefore("private suspend fun ensurePluginToolsEnabled")
        val setBody = src.substringAfter("suspend fun setPlugin(plugin: InstalledPlugin)").substringBefore("private fun recordDexIntegrity")

        assertTrue("trustPlugin must hold pluginWriteMutex", trustBody.contains("pluginWriteMutex.withLock"))
        assertTrue("trustPlugin must use replaceIfPresent to avoid resurrecting deleted plugins", trustBody.contains("pluginListHolder.replaceIfPresent"))
        assertTrue("revokePluginTrust must hold pluginWriteMutex", revokeBody.contains("pluginWriteMutex.withLock"))
        assertTrue("updateDeclarativePlugin must hold pluginWriteMutex", updateBody.contains("pluginWriteMutex.withLock"))
        assertTrue("setPlugin must hold pluginWriteMutex", setBody.contains("pluginWriteMutex.withLock"))
        assertTrue("setPlugin must use replaceIfPresent to avoid resurrecting deleted plugins", setBody.contains("pluginListHolder.replaceIfPresent"))
    }

    @Test
    fun settingsViewModelPresetMutationsReadFreshDataStoreInsideMutex() {
        val src = readSource("ui/settings/SettingsViewModel.kt")
        val saveParam = src.substringAfter("fun saveChatParamPreset(preset: ChatParamPreset)").substringBefore("fun deleteChatParamPreset")
        val delParam = src.substringAfter("fun deleteChatParamPreset(id: String)").substringBefore("fun bindChatParamPreset")
        val bindParam = src.substringAfter("fun bindChatParamPreset(personaId: Long, presetId: String?)").substringBefore("fun nextChatParamPresetId")
        val saveRecall = src.substringAfter("fun saveRecallPreset(name: String)").substringBefore("fun activateRecallPreset")
        val delRecall = src.substringAfter("fun deleteRecallPreset(preset: RecallPreset)").substringBefore("fun addMemory")

        assertTrue(saveParam.contains("store.chatParamPresetsRaw.first()"))
        assertTrue(delParam.contains("store.chatParamPresetsRaw.first()") && delParam.contains("store.chatParamBindingsRaw.first()"))
        assertTrue(bindParam.contains("store.chatParamBindingsRaw.first()"))
        assertTrue(saveRecall.contains("store.memoryRecallConfig()") && saveRecall.contains("store.settings.first().recallPresets"))
        assertTrue(delRecall.contains("store.settings.first()"))
    }

    @Test
    fun chatScreenAndBubblesPreserveEditDialogAndKeyTimestampsOnTimeFormat() {
        val chatSrc = readSource("ui/chat/ChatScreen.kt")
        assertTrue(chatSrc.contains("var editingMessageId by rememberSaveable { mutableStateOf<Long?>(null) }"))
        assertTrue(chatSrc.contains("var text by rememberSaveable(original.id) { mutableStateOf(original.content) }"))

        val msgSrc = readSource("ui/chat/components/MessageBubble.kt")
        assertTrue(msgSrc.contains("remember(message.createdAt, timeFormat)"))
        assertFalse(msgSrc.contains("remember(message.createdAt) { timeFormat.format"))

        val runSrc = readSource("ui/chat/components/AssistantRunBubble.kt")
        assertTrue(runSrc.contains("remember(run.anchorId, timeFormat)"))
        assertFalse(runSrc.contains("remember(run.anchorId) { timeFormat.format"))
    }
}
