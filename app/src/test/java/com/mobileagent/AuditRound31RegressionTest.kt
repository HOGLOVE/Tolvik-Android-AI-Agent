package com.mobileagent

import com.mobileagent.agent.plugin.js.JsRuntime
import com.mobileagent.net.StreamAccumulator
import com.mobileagent.net.StreamDelta
import com.mobileagent.net.StreamFunctionDelta
import com.mobileagent.net.StreamToolCallDelta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 审计第 28 轮（r28 / Round 31）回归测试：
 * - P1-1: JsRuntime.evalBounded 等待信号量超时不得误触发 onTimeout（避免误杀健康在途请求）
 * - P1-2: JsRuntime.evalBounded 先递增 hungCounter 再 CAS evalState(0 -> 2)，避免计数瞬时跌为负数
 * - P1-3: ChatViewModel.regenerate 在 findLastUserMessageBefore 挂起恢复后二次检查 runs.isRunning(sessionId)
 * - P2-1: ExtensionRepository.installPlugin / installBundled / deletePlugin 使用 pluginWriteMutex 串行化
 * - P2-2: StreamAccumulator 限制累计 tool_calls 参数字符数与槽位数上限，防 OOM
 * - P2-3: PluginDetailScreen 预览异步回调使用 rememberUpdatedState(plugin?.manifest?.id) 校验
 * - P2-4: ExtensionsScreen.SkillTab 为列表项包裹 key(skill.id)
 * - P2-5: MemoryScreen.MemoryEditDialog 使用 rememberSaveable(initialContent) / rememberSaveable(initialCategory)
 */
class AuditRound31RegressionTest {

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
    fun jsRuntimeEvalBoundedDoesNotAbortOnScopeSemaphoreContention() {
        val scope = Any()
        val bothRunning = CountDownLatch(2)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val aborted = AtomicBoolean(false)

        try {
            repeat(2) {
                pool.submit {
                    JsRuntime.evalBounded(timeoutMs = 3_000L, scopeKey = scope) {
                        bothRunning.countDown()
                        release.await(3, TimeUnit.SECONDS)
                        "ok"
                    }
                }
            }
            assertTrue("Both holders must acquire scopeGate", bothRunning.await(2, TimeUnit.SECONDS))

            val contended = JsRuntime.evalBounded(
                timeoutMs = 50L,
                scopeKey = scope,
                onTimeout = { aborted.set(true) }
            ) { "never-started" }

            assertTrue("Expected timeout on semaphore contention, got $contended", contended is JsRuntime.EvalResult.Timeout)
            assertFalse("Semaphore contention must NOT invoke onTimeout/abortInFlight", aborted.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun jsRuntimeEvalBoundedIncrementsHungCounterBeforeCas() {
        val src = readSource("agent/plugin/js/JsRuntime.kt")
        val body = src.substringAfter("internal fun <T> evalBounded(").substringBefore("private fun executeInContext")
        val incIdx = body.indexOf("hungCounter.incrementAndGet()")
        val casIdx = body.indexOf("if (!evalState.compareAndSet(0, 2))")
        assertTrue("hungCounter.incrementAndGet() must precede evalState.compareAndSet(0, 2)", incIdx in 0 until casIdx)
        assertFalse("Old CAS-then-increment pattern must be removed", body.contains("hungCounter != null && evalState.compareAndSet(0, 2)"))
    }

    @Test
    fun streamAccumulatorRejectsOversizedArgumentsAndSlotFlood() {
        val acc = StreamAccumulator()
        val chunk = "a".repeat(512 * 1024)
        repeat(4) {
            acc.onDelta(
                StreamDelta(
                    toolCalls = listOf(
                        StreamToolCallDelta(
                            index = 0,
                            id = "call_1",
                            function = StreamFunctionDelta(name = "write_file", arguments = chunk)
                        )
                    )
                )
            )
        }
        try {
            acc.onDelta(
                StreamDelta(
                    toolCalls = listOf(
                        StreamToolCallDelta(
                            index = 0,
                            function = StreamFunctionDelta(arguments = "x")
                        )
                    )
                )
            )
            fail("Expected IOException when cumulative tool arguments exceed MAX_TOOL_ARGS_CHARS")
        } catch (_: IOException) {
            // expected
        }

        acc.reset()
        // After reset, totalArgsChars must be cleared and normal accumulation works again.
        acc.onDelta(
            StreamDelta(
                toolCalls = listOf(
                    StreamToolCallDelta(
                        index = 0,
                        id = "call_ok",
                        function = StreamFunctionDelta(name = "ping", arguments = "{}")
                    )
                )
            )
        )
        assertEquals(1, acc.build().size)

        // Exceeding MAX_TOOL_SLOTS throws IOException.
        val slotAcc = StreamAccumulator()
        for (i in 0 until StreamAccumulator.MAX_TOOL_SLOTS) {
            slotAcc.onDelta(
                StreamDelta(
                    toolCalls = listOf(
                        StreamToolCallDelta(index = i, id = "c_$i", function = StreamFunctionDelta(name = "f"))
                    )
                )
            )
        }
        try {
            slotAcc.onDelta(
                StreamDelta(
                    toolCalls = listOf(
                        StreamToolCallDelta(index = StreamAccumulator.MAX_TOOL_SLOTS, id = "overflow")
                    )
                )
            )
            fail("Expected IOException when slot count exceeds MAX_TOOL_SLOTS")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun chatViewModelRegenerateRechecksIsRunningAfterSuspend() {
        val src = readSource("ui/chat/ChatViewModel.kt")
        val body = src.substringAfter("fun regenerate(message: MessageEntity)").substringBefore("private fun recoverOrphanRunningState")
        val queryIdx = body.indexOf("findLastUserMessageBefore(sessionId, message.id)")
        val recheckIdx = body.indexOf("if (runs.isRunning(sessionId)) return@launch", startIndex = queryIdx)
        val deleteIdx = body.indexOf("deleteMessagesFrom(sessionId, userMessage.id)")
        assertTrue(
            "regenerate must re-check runs.isRunning(sessionId) after findLastUserMessageBefore and before deleteMessagesFrom",
            queryIdx >= 0 && recheckIdx in (queryIdx + 1) until deleteIdx
        )
    }

    @Test
    fun extensionRepositorySerializesPluginMutationsWithPluginWriteMutex() {
        val src = readSource("agent/extension/ExtensionRepository.kt")
        assertTrue(src.contains("private val pluginWriteMutex = Mutex()"))
        val installBody = src.substringAfter("suspend fun installPlugin(uri: Uri)").substringBefore("suspend fun installBundled(")
        val bundledBody = src.substringAfter("suspend fun installBundled(assetId: String)").substringBefore("private fun sourceLabelOf(")
        val deleteBody = src.substringAfter("suspend fun deletePlugin(id: String)").substringBefore("suspend fun revokePluginTrust(")
        assertTrue("installPlugin must lock pluginWriteMutex", installBody.contains("pluginWriteMutex.withLock"))
        assertTrue("installBundled must lock pluginWriteMutex", bundledBody.contains("pluginWriteMutex.withLock"))
        assertTrue("deletePlugin must lock pluginWriteMutex", deleteBody.contains("pluginWriteMutex.withLock"))
    }

    @Test
    fun composeScreensGuardPluginPreviewKeySkillTabAndSaveMemoryEditDialog() {
        val pluginDetailSrc = readSource("ui/settings/screens/PluginDetailScreen.kt")
        assertTrue(pluginDetailSrc.contains("val latestPluginId by rememberUpdatedState(plugin?.manifest?.id)"))
        assertTrue(pluginDetailSrc.contains("if (latestPluginId == targetPluginId && previewTitle == targetPath)"))

        val extSrc = readSource("ui/settings/screens/ExtensionsScreen.kt")
        val skillTab = extSrc.substringAfter("private fun SkillTab(")
        assertTrue("SkillTab must wrap items with key(skill.id)", skillTab.contains("key(skill.id)"))

        val memSrc = readSource("ui/settings/screens/MemoryScreen.kt")
        val editDialog = memSrc.substringAfter("private fun MemoryEditDialog(")
        assertTrue(editDialog.contains("var content by rememberSaveable(initialContent) { mutableStateOf(initialContent) }"))
        assertTrue(editDialog.contains("var category by rememberSaveable(initialCategory) { mutableStateOf(initialCategory) }"))
    }
}
