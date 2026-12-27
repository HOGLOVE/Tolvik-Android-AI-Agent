package com.mobileagent

import com.mobileagent.agent.DecoratorContext
import com.mobileagent.agent.HistoryItem
import com.mobileagent.agent.InMemoryChatStore
import com.mobileagent.agent.PathRuleDecorator
import com.mobileagent.agent.ToolResultDecorator
import com.mobileagent.agent.decorateSafely
import com.mobileagent.agent.degradeHistoryWatermark
import com.mobileagent.agent.plugin.js.HostBridge
import com.mobileagent.agent.plugin.js.JsRuntime
import com.mobileagent.agent.tools.DeviceTool
import com.mobileagent.agent.tools.buildSkillPackageFromBytesChecked
import com.mobileagent.data.db.DeviceScriptDao
import com.mobileagent.data.linux.TarExtractor
import com.mobileagent.device.DeviceCapability
import com.mobileagent.device.DeviceChannel
import com.mobileagent.device.DeviceController
import com.mobileagent.device.DeviceRecorder
import com.mobileagent.model.DeviceScriptEntity
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillOrigin
import com.mobileagent.model.ToolResult
import com.mobileagent.net.WireMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 审计第 24 轮（r24 / Round 27）回归测试：
 * - P1-1: RoundExecutor 必须在原地修改 wireHistory 之前计算 degradeHistoryWatermark
 * - P1-2: AgentRunner 透传 injectedKeys 给 ToolExecutionEngine，PathRuleDecorator 跨轮去重生效
 * - P1-3 / P2-15: ChatViewModel.regenerate & deleteMessage 使用 cancelSessionRunAndJoin，consumeShare 挂起前捕获 sessionId
 * - P1-4: ProviderConfigDelegate 切换供应商取消在途 testConnectionJob / fetchModelsJob 并递增代次
 * - P1-5: LinuxEnvController 4 个操作具备 _busy 重入守卫与 finally 清理
 * - P1-6: LinuxEnvironment 遍历不跟随目录符号链接（防越界统计与环形软链死循环）
 * - P2-1: DeviceTool 失败时优先透出 DeviceController.lastBlockedReason（敏感应用拦截）
 * - P2-2: buildSkillPackageFromBytesChecked 校验失败不得先清空磁盘已有技能资源
 * - P2-3: InMemoryChatStore 并发读写 sessionDao/messageDao 不抛 ConcurrentModificationException
 * - P2-4: ToolResultDecorator.decorateSafely 不吞 CancellationException
 * - P2-5: JsRuntime.stringify 超限 JSON 附带明确截断提示
 * - P2-13: TarExtractor 写普通文件前先清理同名包内软链，不覆写软链目标文件
 */
class AuditRound27RegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun roundExecutorComputesDegradeWatermarkBeforeMutatingWireHistory() {
        val src = readSource("agent/RoundExecutor.kt")
        val calcIdx = src.indexOf("val watermark = degradeHistoryWatermark(wireHistory, degraded)")
        val mutateIdx = src.indexOf("onHistoryDegraded(degraded)")
        assertTrue("Expected watermark calculation before onHistoryDegraded", calcIdx in 0 until mutateIdx)

        val wireHistory = mutableListOf(
            HistoryItem(WireMessage(role = "user", content = JsonPrimitive("old question"))),
            HistoryItem(WireMessage(role = "assistant", content = JsonPrimitive("old answer"))),
            HistoryItem(WireMessage(role = "user", content = JsonPrimitive("recent question")))
        )
        val degraded = listOf(wireHistory.last())
        val watermark = degradeHistoryWatermark(wireHistory, degraded)
        wireHistory.clear()
        wireHistory.addAll(degraded)
        assertNotNull("Watermark should be non-null when computed before in-place mutation", watermark)
    }

    @Test
    fun agentRunnerWiresInjectedKeysAndPathRuleDecoratorDedupsAcrossRounds() = runBlocking {
        val src = readSource("agent/AgentRunner.kt")
        assertTrue(
            "AgentRunner must pass injectedKeys into executeToolCalls",
            src.contains("injectedKeys = injectedKeys")
        )

        val rule = PathRuleDecorator.PathRule(
            id = "kotlin-style",
            title = "Kotlin Style",
            patterns = listOf("**/*.kt"),
            body = "Use immutable vals."
        )
        val decorator = PathRuleDecorator { listOf(rule) }
        val sharedKeys = mutableSetOf<String>()
        val ctx = DecoratorContext(
            toolName = "read_file",
            argsJson = """{"path":"src/Main.kt"}""",
            sessionId = 1L,
            alreadyInjected = sharedKeys
        )
        val first = decorator.decorate(ctx, ToolResult.ok("file content"))
        val second = decorator.decorate(ctx, ToolResult.ok("file content 2"))
        assertTrue(first.text.contains("Use immutable vals."))
        assertFalse("Second round with shared injectedKeys should not re-inject rule", second.text.contains("Use immutable vals."))
    }

    @Test
    fun decorateSafelyRethrowsCancellationException() = runBlocking {
        var onErrorCalled = false
        val cancelling = object : ToolResultDecorator {
            override val id: String = "cancelling"
            override suspend fun decorate(ctx: DecoratorContext, result: ToolResult): ToolResult {
                throw CancellationException("cancelled by user")
            }
        }
        try {
            listOf(cancelling).decorateSafely(
                ctx = DecoratorContext("read_file", "{}", null, mutableSetOf()),
                result = ToolResult.ok("ok"),
                onError = { _, _ -> onErrorCalled = true }
            )
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }
        assertFalse("onError must not be called for CancellationException", onErrorCalled)
    }

    @Test
    fun deviceToolSurfacesLastBlockedReasonOnSensitiveAppBlock() = runBlocking {
        val blockedMsg = "已拦截：当前前台为敏感应用（支付/银行），禁止自动化操作"
        val fakeController = object : DeviceController {
            override val channel: DeviceChannel = DeviceChannel.ACCESSIBILITY
            override var lastBlockedReason: String? = blockedMsg
            override fun capabilities(): Set<DeviceCapability> = DeviceCapability.entries.toSet()
            override fun isReady(): Boolean = true
            override suspend fun uiTree(maxNodes: Int): String = ""
            override suspend fun tap(x: Int, y: Int): Boolean = false
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean = false
            override suspend fun longPress(x: Int, y: Int, durationMs: Int): Boolean = false
            override suspend fun inputText(text: String): Boolean = false
            override suspend fun pressKey(key: String): Boolean = false
            override suspend fun launchApp(packageName: String): Boolean = false
            override suspend fun screenshot(): String? = null
        }
        val emptyDao = object : DeviceScriptDao {
            override fun observeAll(): Flow<List<DeviceScriptEntity>> = flowOf(emptyList())
            override suspend fun all(): List<DeviceScriptEntity> = emptyList()
            override suspend fun findByName(name: String): DeviceScriptEntity? = null
            override suspend fun insert(script: DeviceScriptEntity): Long = 1L
            override suspend fun insertAll(scripts: List<DeviceScriptEntity>) = Unit
            override suspend fun rename(id: Long, name: String) = Unit
            override suspend fun delete(id: Long) = Unit
            override suspend fun clear() = Unit
        }
        val tool = DeviceTool(
            provider = { fakeController },
            recorder = DeviceRecorder(),
            scriptDao = emptyDao
        )

        val tapRes = tool.invoke(
            buildJsonObject {
                put("action", "tap")
                put("x", 100)
                put("y", 200)
            }
        )
        assertTrue(tapRes.isError)
        assertTrue("Expected blocked reason in tap error: ${tapRes.text}", tapRes.text.contains(blockedMsg))

        val shotRes = tool.invoke(buildJsonObject { put("action", "screenshot") })
        assertTrue(shotRes.isError)
        assertTrue("Expected blocked reason in screenshot error: ${shotRes.text}", shotRes.text.contains(blockedMsg))
    }

    @Test
    fun skillImportValidationFailureDoesNotWipeExistingDiskResources() {
        val filesDir = tempFolder.newFolder("files")
        val existingDir = File(filesDir, "skills/demo-skill").apply { mkdirs() }
        val existingFile = File(existingDir, "scripts/keep.py").apply {
            parentFile?.mkdirs()
            writeText("print('original')")
        }
        val existingSkill = SkillConfig(
            id = "skill-1",
            name = "demo-skill",
            description = "old",
            content = "old body",
            origin = SkillOrigin.IMPORTED,
            resourceDirName = "demo-skill"
        )

        // Raw bytes < 512 KB (passes parseSkillPackage), but invalid UTF-8 (0xFF) expands
        // to 3-byte U+FFFD (> 512 KB UTF-8), so validateSkillResources rejects it.
        val rawBytes = ByteArray(200_000) { 0xFF.toByte() }
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("SKILL.md"))
            zos.write("---\nname: demo-skill\ndescription: updated\n---\nbody".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("scripts/bad.txt"))
            zos.write(rawBytes)
            zos.closeEntry()
        }

        val result = buildSkillPackageFromBytesChecked(
            bytes = baos.toByteArray(),
            fileName = "demo-skill.zip",
            filesDir = filesDir,
            existingSkills = listOf(existingSkill)
        )
        assertTrue("Expected validation failure", result.isFailure)
        assertTrue("Existing skill resource must remain intact on disk", existingFile.isFile)
        assertEquals("print('original')", existingFile.readText())
    }

    @Test
    fun inMemoryChatStoreConcurrentReadsAndWritesDoNotThrow() = runBlocking {
        val store = InMemoryChatStore()
        val sid = store.sessionDao.insert(SessionEntity(title = "root", createdAt = 1L, updatedAt = 1L))
        val pool = Executors.newFixedThreadPool(4)
        val error = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(4)

        repeat(2) { worker ->
            pool.submit {
                try {
                    runBlocking {
                        repeat(150) { i ->
                            store.sessionDao.insert(SessionEntity(title = "s-$worker-$i", createdAt = i.toLong(), updatedAt = i.toLong()))
                            store.sessionDao.touch(sid, System.currentTimeMillis())
                            store.sessionDao.updateSummary(sid, "sum-$i", i.toLong())
                            store.messageDao.insert(
                                MessageEntity(sessionId = sid, role = "user", content = "msg-$worker-$i", toolCallsJson = null, toolCallId = null, name = null, model = null, status = "done", createdAt = i.toLong())
                            )
                        }
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
        }
        repeat(2) {
            pool.submit {
                try {
                    runBlocking {
                        repeat(150) {
                            store.sessionDao.idsOfKind("user")
                            store.sessionDao.countByPersona(1L)
                            store.messageDao.bySessionRecent(sid, 20)
                            store.messageDao.countBySession(sid)
                            store.messageDao.search("msg", 10)
                            store.messageDao.findStaleStreaming(Long.MAX_VALUE)
                        }
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
        }

        latch.await()
        pool.shutdownNow()
        val caught = error.get()
        if (caught != null) throw AssertionError("Concurrent InMemoryChatStore access failed", caught)
    }

    @Test
    fun jsRuntimeStringifyMarksOversizedJsonTruncationExplicitly() {
        val script = """
            function ui() {
                var chunk = "abcdefghij";
                var big = "";
                for (var i = 0; i < 30000; i++) { big += chunk; }
                return { payload: big };
            }
        """.trimIndent()
        val scope = JsRuntime.load(script, bridge = NoopBridge())
        assertNotNull(scope)
        val result = JsRuntime.ui(scope!!, timeoutMs = 10_000L)
        assertNotNull(result)
        assertTrue("Expected explicit truncation marker", result!!.contains("已截断"))
        assertTrue("Result length must stay bounded by safety cap", result.length <= 256 * 1024)
    }

    @Test
    fun tarExtractorReplacesInRootSymlinkInsteadOfOverwritingTargetFile() {
        val destDir = tempFolder.newFolder("tar_dest")
        val tarBytes = buildTar(
            listOf(
                TarEntrySpec(name = "secret.txt", type = '0', data = "ORIGINAL".toByteArray()),
                TarEntrySpec(name = "link.txt", type = '2', linkName = "secret.txt"),
                TarEntrySpec(name = "link.txt", type = '0', data = "OVERWRITTEN".toByteArray())
            )
        )
        TarExtractor.extract(ByteArrayInputStream(tarBytes), destDir)
        assertEquals("ORIGINAL", File(destDir, "secret.txt").readText())
        assertFalse(Files.isSymbolicLink(File(destDir, "link.txt").toPath()))
        assertEquals("OVERWRITTEN", File(destDir, "link.txt").readText())
    }

    @Test
    fun sourceGuardsForUiConcurrencyAndLinuxSymlinkWalk() {
        val chatVm = readSource("ui/chat/ChatViewModel.kt")
        assertTrue(chatVm.contains("cancelSessionRunAndJoin(sessionId)\n            locator.chatRepository.deleteMessagesFrom(sessionId, userMessage.id)"))
        assertTrue(chatVm.contains("val targetSessionId = _state.value.sessionId"))

        val providerDelegate = readSource("ui/settings/ProviderConfigDelegate.kt")
        assertTrue(providerDelegate.contains("resetProviderTransientJobs()"))
        assertTrue(providerDelegate.contains("testConnectionJob?.cancel()"))
        assertTrue(providerDelegate.contains("fetchModelsJob?.cancel()"))

        val linuxCtrl = readSource("ui/settings/LinuxEnvController.kt")
        assertTrue(linuxCtrl.contains("if (_busy.value) return"))
        assertTrue(linuxCtrl.contains("finally {\n                _busy.value = false"))

        val linuxEnv = readSource("data/linux/LinuxEnvironment.kt")
        assertFalse("LinuxEnvironment must not use symlink-following walkTopDown", linuxEnv.contains("walkTopDown()"))
        assertFalse("LinuxEnvironment must not use symlink-following walkBottomUp", linuxEnv.contains("walkBottomUp()"))
        assertTrue(linuxEnv.contains("Files.walkFileTree"))
    }

    private data class TarEntrySpec(
        val name: String,
        val type: Char,
        val data: ByteArray = ByteArray(0),
        val linkName: String = ""
    )

    private fun buildTar(entries: List<TarEntrySpec>): ByteArray {
        val out = ByteArrayOutputStream()
        for (e in entries) {
            val header = ByteArray(512)
            e.name.toByteArray(Charsets.UTF_8).copyInto(header, 0)
            "0000644\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 100)
            "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 108)
            "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 116)
            val sizeOctal = String.format("%011o\u0000", e.data.size)
            sizeOctal.toByteArray(Charsets.US_ASCII).copyInto(header, 124)
            "00000000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 136)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = e.type.code.toByte()
            e.linkName.toByteArray(Charsets.UTF_8).copyInto(header, 157)
            "ustar\u000000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
            val checksum = header.sumOf { it.toInt() and 0xFF }
            String.format("%06o\u0000 ", checksum).toByteArray(Charsets.US_ASCII).copyInto(header, 148)
            out.write(header)
            if (e.data.isNotEmpty()) {
                out.write(e.data)
                val pad = (512 - (e.data.size % 512)) % 512
                if (pad > 0) out.write(ByteArray(pad))
            }
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }
}
