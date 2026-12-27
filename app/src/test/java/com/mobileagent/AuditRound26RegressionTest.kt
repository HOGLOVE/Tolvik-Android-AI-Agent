package com.mobileagent

import com.mobileagent.agent.plugin.PluginIntegrity
import com.mobileagent.agent.plugin.js.HostBridge
import com.mobileagent.agent.plugin.js.JsRuntime
import com.mobileagent.agent.tools.readSafeZipEntries
import com.mobileagent.data.linux.TarExtractor
import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.ApiKeyPoolClient
import com.mobileagent.net.ApiKeyPoolManager
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 审计第 23 轮（r23）回归测试：
 * - ApiKeyPoolClient.chat() / stream() 在短冷却 403/429 下不发生 Key 间乒乓死循环
 * - TarExtractor 非法越界符号链接条目不得先删掉已解压的同名正常文件
 * - PluginIntegrity.readRecord 对超大摘要文件返回 null（防 OOM）
 * - readSafeZipEntries 对大量空目录条目实施总条目上限保护
 * - JsRuntime.hasGlobal 与状态机化 evalBounded 正常工作
 */
class AuditRound26RegressionTest {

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

    @Test
    fun apiKeyPoolClientChatDoesNotPingPongOnShortCooldown403() {
        val now = AtomicLong(1_000L)
        val manager = ApiKeyPoolManager(clock = { now.get() }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(
                        ApiKeyEntry("a", "A", "secret-a", priority = 0),
                        ApiKeyEntry("b", "B", "secret-b", priority = 1)
                    )
                )
            )
        }
        val attempts = AtomicInteger(0)
        val client = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun chat(request: ChatRequest): NonStreamResponse {
                        val n = attempts.incrementAndGet()
                        check(n <= 10) { "ping-pong retry loop detected ($n attempts)" }
                        now.addAndGet(5_000L)
                        throw ApiHttpException(403, null, message = "HTTP 403 for $key")
                    }
                }
            },
            delayMs = {}
        )

        val req = ChatRequest(
            model = "gpt-4o-mini",
            messages = listOf(WireMessage(role = "user", content = JsonPrimitive("hi")))
        )
        try {
            client.chat(req)
            fail("expected ApiHttpException")
        } catch (e: ApiHttpException) {
            assertEquals(403, e.statusCode)
        }
        assertEquals(2, attempts.get())
    }

    @Test
    fun apiKeyPoolClientStreamDoesNotPingPongOnShortRetryAfter429() = runBlocking {
        val now = AtomicLong(1_000L)
        val manager = ApiKeyPoolManager(clock = { now.get() }).apply {
            replacePool(
                ProviderKeyPool(
                    providerId = "openai",
                    entries = listOf(
                        ApiKeyEntry("a", "A", "secret-a", priority = 0),
                        ApiKeyEntry("b", "B", "secret-b", priority = 1)
                    )
                )
            )
        }
        val attempts = AtomicInteger(0)
        val client = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://example.invalid/v1",
            fallbackApiKey = "legacy",
            apiPath = "/chat/completions",
            headers = emptyMap(),
            poolManager = manager,
            delegateFactory = { key ->
                object : OpenAiClient("https://example.invalid/v1", key) {
                    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                        val n = attempts.incrementAndGet()
                        check(n <= 10) { "ping-pong retry loop detected ($n attempts)" }
                        now.addAndGet(3_000L)
                        throw ApiHttpException(429, 1_000L, message = "HTTP 429 for $key")
                    }
                }
            },
            delaySuspendMs = {}
        )

        val req = ChatRequest(
            model = "gpt-4o-mini",
            messages = listOf(WireMessage(role = "user", content = JsonPrimitive("hi")))
        )
        try {
            client.stream(req).collect()
            fail("expected ApiHttpException")
        } catch (e: ApiHttpException) {
            assertEquals(429, e.statusCode)
        }
        assertEquals(2, attempts.get())
    }

    @Test
    fun tarExtractorInvalidSymlinkDoesNotDeleteExistingExtractedFile() {
        val destDir = tempFolder.newFolder("tar_symlink_safe")
        val tarBytes = buildTar(
            TarEntrySpec(name = "keep.txt", type = '0', content = "original-content".toByteArray()),
            TarEntrySpec(name = "keep.txt", type = '2', linkName = "../../../../etc/passwd")
        )

        TarExtractor.extract(ByteArrayInputStream(tarBytes), destDir)

        val keep = File(destDir, "keep.txt")
        assertTrue("existing file must survive rejected symlink", keep.isFile)
        assertEquals("original-content", keep.readText())
    }

    @Test
    fun pluginIntegrityReadRecordRejectsOversizedFile() {
        val oversized = tempFolder.newFile("classes.dex.sha256")
        oversized.writeText("a".repeat(2048))
        assertNull(PluginIntegrity.readRecord(oversized))

        val normal = tempFolder.newFile("classes.dex.sha256.ok")
        normal.writeText("0123456789abcdef\n")
        assertEquals("0123456789abcdef", PluginIntegrity.readRecord(normal))
    }

    @Test
    fun readSafeZipEntriesRejectsExcessiveDirectoryEntries() {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for (i in 1..40) {
                zos.putNextEntry(ZipEntry("dir_$i/"))
                zos.closeEntry()
            }
        }
        val result = readSafeZipEntries(bos.toByteArray(), maxFiles = 2)
        assertTrue("expected failure on excessive directory entries", result.isFailure)
    }

    @Test
    fun jsRuntimeLoadAndHasGlobalWorkWithStateMachine() {
        val scope = JsRuntime.load(
            """
            function fast() { return "ok"; }
            """.trimIndent(),
            bridge = NoopBridge()
        )
        assertNotNull(scope)
        assertTrue(JsRuntime.hasGlobal(scope!!, "fast", timeoutMs = 500L))
    }

    private data class TarEntrySpec(
        val name: String,
        val type: Char,
        val content: ByteArray = ByteArray(0),
        val linkName: String = ""
    )

    private fun buildTar(vararg entries: TarEntrySpec): ByteArray {
        val out = ByteArrayOutputStream()
        for (entry in entries) {
            val header = ByteArray(512)
            writeAscii(header, 0, entry.name, 100)
            writeAscii(header, 100, "0000644\u0000", 8)
            val octalSize = entry.content.size.toString(8).padStart(11, '0') + "\u0000"
            writeAscii(header, 124, octalSize, 12)
            header[156] = entry.type.code.toByte()
            if (entry.linkName.isNotEmpty()) {
                writeAscii(header, 157, entry.linkName, 100)
            }
            writeAscii(header, 257, "ustar\u0000", 6)
            out.write(header)
            if (entry.content.isNotEmpty()) {
                out.write(entry.content)
                val pad = (512 - (entry.content.size % 512)) % 512
                if (pad > 0) out.write(ByteArray(pad))
            }
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun writeAscii(buf: ByteArray, offset: Int, text: String, maxLen: Int) {
        val bytes = text.toByteArray(Charsets.US_ASCII)
        val len = minOf(bytes.size, maxLen)
        System.arraycopy(bytes, 0, buf, offset, len)
    }
}
