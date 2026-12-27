package com.mobileagent

import com.mobileagent.agent.InMemoryChatStore
import com.mobileagent.agent.plugin.js.AndroidHostBridge
import com.mobileagent.data.export.ExportFormat
import com.mobileagent.data.export.ExportOptions
import com.mobileagent.data.export.exportConversationPaged
import com.mobileagent.data.linux.TerminalNotices
import com.mobileagent.data.linux.TerminalSession
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.data.workspace.InternalWorkspace
import com.mobileagent.data.workspace.SnapshotRecorder
import com.mobileagent.data.workspace.WorkspaceSnapshots
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.PluginProviderSpec
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.ToolResult
import com.mobileagent.net.AnthropicClient
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.PluginProviderClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireMessage
import com.mobileagent.net.createProviderClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.StringWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Round 20 (35-item full-codebase audit) regression tests. */
class AuditRound23RegressionTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun pluginProviderClient_extractsObjectErrorInChatAndListModels() {
        val spec = PluginProviderSpec(
            displayName = "TestPlugin",
            defaultModel = "m1",
            requiresApiKey = false
        )
        val client = PluginProviderClient(
            providerId = "plugin:test",
            displayName = "TestPlugin",
            spec = spec,
            callJs = { name, _, _ ->
                when (name) {
                    "providerChat" -> """{"error":{"message":"upstream rate limited","code":429}}"""
                    "providerModels" -> """{"error":{"message":"invalid plugin token"}}"""
                    else -> null
                }
            }
        )

        try {
            client.chat(
                ChatRequest(
                    model = "m1",
                    messages = listOf(WireMessage(role = "user", content = JsonPrimitive("hi")))
                )
            )
            fail("Expected IOException for object-shaped error in chat()")
        } catch (e: IOException) {
            assertTrue("actual=${e.message}", e.message.orEmpty().contains("upstream rate limited"))
        }

        try {
            client.listModels()
            fail("Expected IOException for object-shaped error in listModels()")
        } catch (e: IOException) {
            assertTrue("actual=${e.message}", e.message.orEmpty().contains("invalid plugin token"))
        }
    }

    @Test
    fun pluginProviderClient_streamIgnoresEventsAfterCompleted() = runBlocking {
        val spec = PluginProviderSpec(
            displayName = "TestPlugin",
            defaultModel = "m1",
            requiresApiKey = false
        )
        val client = PluginProviderClient(
            providerId = "plugin:test",
            displayName = "TestPlugin",
            spec = spec,
            callJs = { _, _, _ -> null },
            callJsStreaming = { _, _, _, onEvent ->
                onEvent("""{"type":"content","text":"hello"}""")
                onEvent("""{"type":"response","response":{"choices":[{"index":0,"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}}""")
                // Late duplicate response and late error after completion must be ignored
                onEvent("""{"type":"response","response":{"choices":[{"index":0,"message":{"role":"assistant","content":"dup"},"finish_reason":"stop"}]}}""")
                onEvent("""{"type":"error","message":"late error"}""")
                "{}"
            }
        )

        val events = client.stream(
            ChatRequest(
                model = "m1",
                messages = listOf(WireMessage(role = "user", content = JsonPrimitive("hi")))
            )
        ).toList()

        val completedEvents = events.filterIsInstance<StreamEvent.Completed>()
        assertEquals(1, completedEvents.size)
        assertEquals("hello", completedEvents.single().content)
    }

    @Test
    fun createProviderClient_sanitizesZeroWidthCharsInAnthropicBaseUrl() {
        val client = createProviderClient(
            baseUrl = " \u200Bhttps://api.anthropic.com/v1\uFEFF ",
            apiKey = "sk-ant-test",
            apiPath = "/v1/chat/completions",
            headers = emptyMap()
        )
        assertTrue("Expected AnthropicClient, got ${client::class.simpleName}", client is AnthropicClient)
    }

    @Test
    fun androidHostBridge_utf8ByteLengthMatchesUtf8Encoding() {
        val samples = listOf(
            "",
            "hello world\n",
            "中文测试",
            "café naïve",
            "emoji 😀🚀👩🏽‍💻 end",
            "mixed ASCII + 汉字 + 🎉 + \u07FF + \u0800"
        )
        for (s in samples) {
            assertEquals(
                "Mismatch for: $s",
                s.toByteArray(Charsets.UTF_8).size.toLong(),
                AndroidHostBridge.utf8ByteLength(s)
            )
        }
    }

    @Test
    fun snapshotRecorder_rollbackRejectsSameDisplayNameWithDifferentWorkspaceKey() = runTest {
        val wsDirA = folder.newFolder("wsA")
        val wsDirB = folder.newFolder("wsB")
        val wsA = InternalWorkspace(wsDirA, "工作区")
        val wsB = InternalWorkspace(wsDirB, "工作区")
        val snaps = WorkspaceSnapshots(folder.newFolder("snaps"))
        val recorder = SnapshotRecorder(snaps)

        recorder.recordWrite(wsA, "a.txt", "write_file") {
            wsA.write("a.txt", "hello").getOrThrow()
            ToolResult.ok("ok")
        }
        val entry = snaps.list().single()
        val res = recorder.rollback(wsB, entry)
        assertTrue("Expected rollback to fail on workspaceKey mismatch", res.isFailure)
    }

    @Test
    fun exportConversationPaged_streamsMarkdownAndJsonAndRespectsCancel() = runTest {
        val session = SessionEntity(id = 1, title = "Paged Export", createdAt = 1000, updatedAt = 2000)
        val allMessages = (1L..5L).map { id ->
            MessageEntity(
                id = id,
                sessionId = 1,
                role = if (id % 2 == 1L) "user" else "assistant",
                content = "msg-$id",
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = null,
                status = "ok",
                createdAt = 1000 + id,
                attachmentsJson = null,
                reasoningContent = null
            )
        }
        val fetchPage: suspend (Long, Long, Int) -> List<MessageEntity> = { afterCreatedAt, afterId, limit ->
            allMessages.filter { afterId <= 0L || it.createdAt > afterCreatedAt || (it.createdAt == afterCreatedAt && it.id > afterId) }.take(limit)
        }

        val mdWriter = StringWriter()
        val mdCount = exportConversationPaged(
            session = session,
            writer = mdWriter,
            options = ExportOptions(format = ExportFormat.MARKDOWN),
            pageSize = 2,
            fetchPage = fetchPage
        )
        assertEquals(5, mdCount)
        val md = mdWriter.toString()
        assertTrue(md.contains("# Paged Export"))
        for (i in 1..5) assertTrue(md.contains("msg-$i"))

        val jsonWriter = StringWriter()
        val jsonCount = exportConversationPaged(
            session = session,
            writer = jsonWriter,
            options = ExportOptions(format = ExportFormat.JSON),
            pageSize = 2,
            fetchPage = fetchPage
        )
        assertEquals(5, jsonCount)
        val parsed = Json.parseToJsonElement(jsonWriter.toString()).jsonObject
        assertEquals(5, parsed["messages"]!!.jsonArray.size)

        val cancelledWriter = StringWriter()
        var calls = 0
        val cancelledResult = exportConversationPaged(
            session = session,
            writer = cancelledWriter,
            options = ExportOptions(format = ExportFormat.MARKDOWN),
            pageSize = 2,
            isCancelled = { calls >= 1 },
            fetchPage = { afterCreatedAt, afterId, limit ->
                calls++
                fetchPage(afterCreatedAt, afterId, limit)
            }
        )
        assertNull(cancelledResult)
    }

    @Test
    fun chatRepository_allAttachmentsJsonUsesProjection() = runTest {
        val store = InMemoryChatStore()
        val repo = ChatRepository(
            sessionDao = store.sessionDao,
            messageDao = store.messageDao,
            toolCallDao = store.toolCallDao
        )
        store.messageDao.insert(
            MessageEntity(
                id = 0, sessionId = 1, role = "user", content = "a",
                toolCallsJson = null, toolCallId = null, name = null, model = null,
                status = "ok", createdAt = 1, attachmentsJson = """["/tmp/a.png"]"""
            )
        )
        store.messageDao.insert(
            MessageEntity(
                id = 0, sessionId = 1, role = "assistant", content = "b",
                toolCallsJson = null, toolCallId = null, name = null, model = null,
                status = "ok", createdAt = 2, attachmentsJson = null
            )
        )
        val attachments = repo.allAttachmentsJson()
        assertEquals(listOf("""["/tmp/a.png"]"""), attachments)
    }

    @Test
    fun terminalSession_oldWriterFailureDoesNotMarkRestartedSessionDead() {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        try {
            val writeEntered = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val firstProcess = FakeFailingWriteProcess(writeEntered, releaseWrite)
            val secondProcess = FakeHealthyProcess()
            val spawnedSecond = AtomicBoolean(false)

            val session = TerminalSession(
                id = 1L,
                index = 1,
                notices = TerminalNotices(),
                scope = scope,
                shellFactory = { _ ->
                    if (spawnedSecond.compareAndSet(false, true)) firstProcess else secondProcess
                }
            )
            session.start("/tmp")
            assertTrue(session.state.value.alive)

            val senderThread = Thread { session.send("echo slow") }
            senderThread.start()
            assertTrue(writeEntered.await(2, TimeUnit.SECONDS))

            // Restart session via interrupt() while old writer is blocked
            session.interrupt()
            assertTrue(session.state.value.alive)

            // Let old writer throw IOException
            releaseWrite.countDown()
            senderThread.join(2000)

            assertTrue("Restarted session must remain alive after old writer fails", session.state.value.alive)
            session.close()
        } finally {
            scope.cancel()
        }
    }

    private class FakeFailingWriteProcess(
        private val writeEntered: CountDownLatch,
        private val releaseWrite: CountDownLatch
    ) : Process() {
        private val pipeIn = PipedInputStream()
        private val pipeOut = PipedOutputStream(pipeIn)
        private val errIn = PipedInputStream()
        private val errOut = PipedOutputStream(errIn)

        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                writeEntered.countDown()
                releaseWrite.await(2, TimeUnit.SECONDS)
                throw IOException("stale pipe broken")
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                writeEntered.countDown()
                releaseWrite.await(2, TimeUnit.SECONDS)
                throw IOException("stale pipe broken")
            }
        }

        override fun getInputStream(): InputStream = pipeIn
        override fun getErrorStream(): InputStream = errIn
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() {
            runCatching { pipeOut.close() }
            runCatching { errOut.close() }
        }
    }

    private class FakeHealthyProcess : Process() {
        private val pipeIn = PipedInputStream()
        private val pipeOut = PipedOutputStream(pipeIn)
        private val errIn = PipedInputStream()
        private val errOut = PipedOutputStream(errIn)
        private val outSink = object : OutputStream() {
            override fun write(b: Int) {}
        }

        override fun getOutputStream(): OutputStream = outSink
        override fun getInputStream(): InputStream = pipeIn
        override fun getErrorStream(): InputStream = errIn
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() {
            runCatching { pipeOut.close() }
            runCatching { errOut.close() }
        }
    }
}
