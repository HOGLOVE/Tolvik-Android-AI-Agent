package com.mobileagent

import com.mobileagent.agent.plugin.js.HostBridge
import com.mobileagent.agent.plugin.js.JsRuntime
import com.mobileagent.agent.plugin.js.UiActionResult
import com.mobileagent.data.linux.readTerminalLineBounded
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.SessionOverride
import com.mobileagent.model.withRunOverrides
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.StringReader

/**
 * 审计第 25 轮（r25 / Round 28）回归测试：
 * - P1-1: SessionOverride.withRunOverrides 切供应商时不泄漏全局自定义 apiPath
 * - P2-1: ToolExecutionEngine / AgentRunner 透传 activeLazyGroups 给 toolSchemas
 * - P2-2: JsRuntime.tools 对稀疏大数组做扫描上限保护，不溢出也不在 Rhino 指令计数外卡死
 * - P2-3: JsRuntime.uiAction 超时返回 UiActionResult.Busy 而非 NoHandler
 * - P2-4: ShizukuShell.ensureBound 绑定失败立刻返回 false，不再白等 5s
 * - P2-5: OpenAiClient.generateImage 忽略空白 b64_json 与空白 url
 * - P2-6: WorkspaceProvider 用 activationMutex 串行化激活状态与持久化
 * - P2-7: readTerminalLineBounded 在无换行 EOF 超长行同样裁剪高代理并补截断后缀
 * - P2-8 / P2-9: ChatViewModel.resumeInterrupted 隔离草稿附件/引用；消除全部 _state.value = _state.value.copy(...)
 * - P2-10: MessageWebView 通过 remember(content) 缓存内容摘要
 * - P2-11 / P2-12 / P2-13: TokenStatsController 单字段镜像、分页加锁、删除分组锁内重读 activeRange
 * - P2-14: ProviderConfigDelegate.testApiKeyIndividually 使用 CoroutineStart.LAZY 先登记再启动
 * - P2-15: LinuxEnvController.refresh 取消旧任务、setCompatMode 互斥串行
 */
class AuditRound28RegressionTest {

    private class NoopBridge : HostBridge {
        override fun log(message: String) = Unit
        override fun kvGet(key: String): String? = null
        override fun kvSet(key: String, value: String) = Unit
        override fun kvDel(key: String) = Unit
        override fun workspaceList(path: String): String = ""
        override fun workspaceRead(path: String): String = ""
        override fun workspaceWrite(path: String, content: String): String = "ok"
        override fun http(method: String, url: String, headers: String, body: String): String = ""
        override fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String = ""
    }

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
    fun withRunOverridesDoesNotLeakGlobalApiPathToOverriddenProvider() {
        val global = AppSettings(
            providerId = "custom_proxy",
            baseUrl = "https://proxy.example.com",
            apiKey = "sk-proxy",
            apiPath = "/v1/custom-gateway/chat",
            model = "proxy-model",
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = "deepseek",
                    baseUrl = "https://api.deepseek.com",
                    apiKey = "sk-deepseek",
                    apiPath = "",
                    model = "deepseek-chat"
                )
            )
        )

        val overridden = global.withRunOverrides(SessionOverride(providerId = "deepseek"))
        assertEquals("deepseek", overridden.providerId)
        assertEquals("https://api.deepseek.com", overridden.baseUrl)
        assertEquals("sk-deepseek", overridden.apiKey)
        assertEquals("", overridden.apiPath)
        assertEquals("deepseek-chat", overridden.model)
    }

    @Test
    fun jsRuntimeToolsCapsSparseNativeArrayScan() {
        val script = """
            function tools() {
                var a = [];
                a[0] = {
                    name: "ok_tool",
                    description: "first tool",
                    parameters: { type: "object", properties: {} },
                    invoke: function() { return "ok"; }
                };
                a[2147483647] = {
                    name: "far_tool",
                    description: "out of cap",
                    invoke: function() { return "far"; }
                };
                return a;
            }
        """.trimIndent()
        val scope = JsRuntime.load(script, NoopBridge(), timeoutMs = 2_000L)
        assertNotNull(scope)
        val startMs = System.currentTimeMillis()
        val tools = JsRuntime.tools(scope!!, timeoutMs = 2_000L)
        val elapsedMs = System.currentTimeMillis() - startMs
        assertEquals(listOf("ok_tool"), tools.map { it.name })
        assertTrue("Sparse array scan took too long: ${elapsedMs}ms", elapsedMs < 1_500L)
    }

    @Test
    fun jsRuntimeUiActionReturnsBusyOnTimeout() {
        val script = """
            function uiAction(action, values) {
                while (true) {}
            }
        """.trimIndent()
        val scope = JsRuntime.load(script, NoopBridge(), timeoutMs = 2_000L)
        assertNotNull(scope)
        val result = JsRuntime.uiAction(scope!!, "tap", "{}", timeoutMs = 120L)
        assertEquals(UiActionResult.Busy, result)
    }

    @Test
    fun readTerminalLineBoundedAppendsSuffixAndTrimsHighSurrogateOnEofWithoutNewline() {
        // 'a' (1 char) + emoji (2 UTF-16 code units: high + low surrogate) + extra char, NO trailing newline
        val line = "a\uD83D\uDE00z"
        val result = readTerminalLineBounded(BufferedReader(StringReader(line)), maxChars = 2)
        assertNotNull(result)
        assertTrue("Expected truncation suffix on EOF line, got: $result", result!!.endsWith("…(行过长已截断)"))
        assertEquals("a…(行过长已截断)", result)
        assertFalse(
            "Result must not contain unpaired high surrogate",
            result.any { Character.isHighSurrogate(it) }
        )
    }

    @Test
    fun toolExecutionEngineAndAgentRunnerPropagateActiveLazyGroups() {
        val engineSrc = readSource("agent/ToolExecutionEngine.kt")
        assertTrue(engineSrc.contains("activeLazyGroups: Set<String> = emptySet()"))
        assertTrue(engineSrc.contains("toolSchemas(settings, activeLazyGroups = activeLazyGroups)"))

        val runnerSrc = readSource("agent/AgentRunner.kt")
        assertTrue(runnerSrc.contains("val activeLazyGroups = prepared.activeLazyGroups"))
        assertTrue(runnerSrc.contains("activeLazyGroups = activeLazyGroups"))
    }

    @Test
    fun shizukuShellReturnsImmediatelyWhenBindFails() {
        val src = readSource("device/ShizukuShell.kt")
        assertTrue(
            "ensureBound must return false immediately when bindUserService fails",
            src.contains("if (!bound) return false")
        )
    }

    @Test
    fun openAiClientGenerateImageIgnoresBlankB64AndBlankUrl() {
        val src = readSource("net/OpenAiClient.kt")
        assertTrue(src.contains("item.b64Json?.takeIf { it.isNotBlank() }"))
        assertTrue(src.contains("item.url?.takeIf { it.isNotBlank() }"))
    }

    @Test
    fun workspaceProviderSerializesActivationWithMutex() {
        val src = readSource("data/workspace/WorkspaceProvider.kt")
        assertTrue(src.contains("private val activationMutex = Mutex()"))
        assertTrue(src.contains("activationMutex.withLock"))
    }

    @Test
    fun chatViewModelUsesAtomicStateUpdatesAndIsolatesResumeDraft() {
        val src = readSource("ui/chat/ChatViewModel.kt")
        assertFalse(
            "ChatViewModel should not contain non-atomic _state.value = _state.value.copy(",
            src.contains("_state.value = _state.value.copy(")
        )
        assertTrue(src.contains("val prevAttachments = _state.value.pendingAttachments"))
        assertTrue(src.contains("val prevQuoted = _state.value.quoted"))
    }

    @Test
    fun messageWebViewMemoizesContentDigest() {
        val src = readSource("ui/common/MessageWebView.kt")
        assertTrue(src.contains("remember(content) { contentDigest(content) }"))
    }

    @Test
    fun tokenStatsAndSettingsViewModelGuardPricesPagingAndGroupDelete() {
        val vmSrc = readSource("ui/settings/SettingsViewModel.kt")
        assertTrue(vmSrc.contains("fun setPricesPerM(input: Double, output: Double)"))
        assertTrue(vmSrc.contains("stats.mirrorInputPrice(value)"))
        assertTrue(vmSrc.contains("stats.mirrorOutputPrice(value)"))

        val routesSrc = readSource("ui/nav/AccountRoutes.kt")
        assertTrue(routesSrc.contains("vm.setPricesPerM(input, output)"))

        val statsSrc = readSource("ui/settings/TokenStatsController.kt")
        assertTrue(statsSrc.contains("fun mirrorInputPrice("))
        assertTrue(statsSrc.contains("fun mirrorOutputPrice("))
        assertTrue(statsSrc.contains("val activeRange = _ui.value.range"))
        val statsPageIdx = statsSrc.indexOf("fun statsPage(index: Int)")
        val statsPageSnippet = statsSrc.substring(statsPageIdx, minOf(statsSrc.length, statsPageIdx + 160))
        assertTrue("statsPage must hold statsMutationMutex", statsPageSnippet.contains("statsMutationMutex.withLock"))
    }

    @Test
    fun providerConfigDelegateStartsApiKeyTestLazilyAfterRegistration() {
        val src = readSource("ui/settings/ProviderConfigDelegate.kt")
        assertTrue(src.contains("CoroutineStart.LAZY"))
        assertTrue(src.contains("job.start()"))
    }

    @Test
    fun linuxEnvControllerCancelsRefreshAndSerializesCompatMode() {
        val src = readSource("ui/settings/LinuxEnvController.kt")
        assertTrue(src.contains("refreshJob?.cancel()"))
        assertTrue(src.contains("compatMutex.withLock"))
    }
}
