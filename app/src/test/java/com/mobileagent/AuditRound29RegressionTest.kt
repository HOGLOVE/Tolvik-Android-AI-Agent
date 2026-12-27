package com.mobileagent

import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.KeyPoolStrategy
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.net.ApiKeyPoolClient
import com.mobileagent.net.ApiKeyPoolManager
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 审计第 26 轮（r26 / Round 29）回归测试：
 * - P1-1: ChatViewModel.retryLowerThinking / regenerate / editMessage 删历史前先校验配置与并发容量
 * - P1-2: ChatViewModel.launchDispatch 仅在 runs.reserve(targetSession) 成功后才出队 queueItem
 * - P1-3: ShizukuShell.ensureBound 按代次退出等待与复位 bound，release 在锁内执行 unbindUserService
 * - P1-4: WorkspaceProvider.activateBindingNow / activateNow / activateLocalNow 先 await initReady
 * - P1-5: ProviderConfigDelegate 通过 providerConfigMutex 串行化供应商列表读-改-写
 * - P2-1: ApiKeyPoolClient.stream 下游 collect 异常不得误报为 API Key 上游失败并触发冷却
 * - P2-2: TerminalSession.send 在 flush 前置 running=true，reader 退出在 lifecycleLock 内检查
 * - P2-3: ChatViewModel.transcribeVoice 用在途计数维护 voiceBusy，重叠转写不提前清零
 * - P2-4: ChatViewModel.launchDispatch catch 块同步清理 lastEventAtMs 与 runPersonaIds
 * - P2-5: SettingsViewModel 预设与 setMaxOutputTokens 读-改-写通过 presetMutationMutex 串行化
 * - P2-6: ApiKeyPoolTab 保存成功仅清除与已保存快照一致的条目明文，不覆盖并发草稿编辑
 * - P2-7: BranchDiffScreen 使用 LazyColumn + 稳定 key 渲染分支差异消息
 */
class AuditRound29RegressionTest {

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
    fun apiKeyPoolClientStreamDoesNotPenalizeKeyOnDownstreamCollectorException() = runBlocking {
        var nowMs = 10_000L
        val poolManager = ApiKeyPoolManager(clock = { nowMs })
        poolManager.replacePool(
            ProviderKeyPool(
                providerId = "openai",
                strategy = KeyPoolStrategy.ROUND_ROBIN,
                entries = listOf(
                    ApiKeyEntry(id = "k1", label = "primary", secret = "sk-test-1", enabled = true)
                )
            )
        )
        val fakeDelegate = object : OpenAiClient(baseUrl = "https://api.openai.com", apiKey = "sk-test-1") {
            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                emit(StreamEvent.Content("hello"))
            }
        }
        val client = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://api.openai.com",
            fallbackApiKey = "sk-test-1",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = poolManager,
            delegateFactory = { fakeDelegate }
        )

        val request = ChatRequest(
            model = "gpt-4o-mini",
            messages = listOf(WireMessage(role = "user", content = JsonPrimitive("hi")))
        )
        var caught: IllegalStateException? = null
        try {
            client.stream(request).collect {
                throw IllegalStateException("downstream Room write failed")
            }
        } catch (e: IllegalStateException) {
            caught = e
        }

        assertEquals("downstream Room write failed", caught?.message)
        val health = poolManager.healthSnapshot()["openai"]?.get("k1")
        assertTrue(
            "Downstream collector error must not increment consecutiveFailures or trigger cooldown",
            health == null || (health.consecutiveFailures == 0 && health.cooldownUntilEpochMs == 0L)
        )
        assertEquals("Key lease must be released and still available", 1, poolManager.availableCountExcluding("openai", ""))
    }

    @Test
    fun chatViewModelPrechecksBeforeDestructiveDeleteAndDropsQueueAfterReserve() {
        val src = readSource("ui/chat/ChatViewModel.kt")
        assertTrue(src.contains("private fun canStartDestructiveDispatch("))
        assertEquals(
            "All 3 destructive dispatch paths must call canStartDestructiveDispatch",
            3,
            Regex("if \\(!canStartDestructiveDispatch\\(").findAll(src).count()
        )

        val launchBody = src.substringAfter("private fun launchDispatch(").substringBefore("private fun enqueuePayload(")
        val reserveIdx = launchBody.indexOf("if (!runs.reserve(targetSession)) return")
        val dropIdx = launchBody.indexOf("ChatQueue.dropItem(st.queuedMessages, queueItem)")
        assertTrue("runs.reserve must appear before ChatQueue.dropItem", reserveIdx in 0 until dropIdx)

        assertTrue(launchBody.contains("lastEventAtMs.remove(targetSession)"))
        assertTrue(launchBody.contains("runPersonaIds.remove(targetSession)"))
    }

    @Test
    fun chatViewModelTranscribeVoiceUsesInFlightCounter() {
        val src = readSource("ui/chat/ChatViewModel.kt")
        assertTrue(src.contains("activeVoiceTranscriptions.incrementAndGet()"))
        assertTrue(src.contains("activeVoiceTranscriptions.decrementAndGet()"))
        assertTrue(src.contains("voiceBusy = remaining > 0"))
    }

    @Test
    fun shizukuShellGuardsWaitLoopAndResetWithGenerationAndUnbindsUnderLock() {
        val src = readSource("device/ShizukuShell.kt")
        assertTrue(src.contains("if (!bound) return false"))
        assertTrue(src.contains("while (remote == null && bindGeneration.get() == myGen)"))
        assertTrue(src.contains("if (!connected && activeBindGeneration == myGen && bindGeneration.get() == myGen)"))
        val releaseBody = src.substringAfter("fun release()")
        assertFalse(
            "release() should not unbind outside synchronized(lock)",
            releaseBody.contains("if (shouldUnbind)")
        )
    }

    @Test
    fun workspaceProviderAwaitsInitReadyBeforeActivation() {
        val src = readSource("data/workspace/WorkspaceProvider.kt")
        for (fn in listOf("activateBindingNow(", "activateNow(", "activateLocalNow(")) {
            val snippet = src.substringAfter("fun $fn").take(120)
            assertTrue("$fn must await initReady before activationMutex", snippet.contains("initReady.await()"))
        }
    }

    @Test
    fun providerConfigDelegateSerializesMutationsWithMutex() {
        val src = readSource("ui/settings/ProviderConfigDelegate.kt")
        assertTrue(src.contains("private val providerConfigMutex = Mutex()"))
        assertTrue(
            "Expected all provider config mutations guarded by providerConfigMutex",
            Regex("providerConfigMutex\\.withLock").findAll(src).count() >= 9
        )
    }

    @Test
    fun terminalSessionSetsRunningBeforeFlushAndChecksReaderUnderLock() {
        val src = readSource("data/linux/TerminalSession.kt")
        val sendBody = src.substringAfter("fun send(command: String)").substringBefore("fun interrupt(")
        val runningIdx = sendBody.indexOf("_state.update { it.copy(running = true) }")
        val flushIdx = sendBody.indexOf("out.flush()")
        assertTrue("running=true must be set before out.flush()", runningIdx in 0 until flushIdx)
        assertTrue(src.contains("val isCurrentReader = synchronized(lifecycleLock)"))
    }

    @Test
    fun settingsViewModelSerializesPresetAndMaxOutputMutations() {
        val src = readSource("ui/settings/SettingsViewModel.kt")
        assertTrue(src.contains("private val presetMutationMutex = kotlinx.coroutines.sync.Mutex()"))
        assertTrue(
            "Expected preset and maxOutput mutations guarded by presetMutationMutex",
            Regex("presetMutationMutex\\.withLock").findAll(src).count() >= 5
        )
    }

    @Test
    fun apiKeyPoolTabPreservesConcurrentDraftEditsOnSaveSuccess() {
        val src = readSource("ui/settings/screens/ApiKeyPoolTab.kt")
        assertTrue(src.contains("val savedSecrets = normalized.associate { it.id to it.secret }"))
        assertFalse(src.contains("entries = normalized.map { it.copy(secret = \"\") }"))
    }

    @Test
    fun branchDiffScreenUsesLazyColumnWithStableKeys() {
        val src = readSource("ui/chat/BranchDiffScreen.kt")
        assertTrue(src.contains("LazyColumn("))
        assertTrue(src.contains("key = { \"branch_\${it.id}\" }"))
        assertTrue(src.contains("key = { \"base_\${it.id}\" }"))
        assertFalse(src.contains("verticalScroll(rememberScrollState())"))
    }
}
