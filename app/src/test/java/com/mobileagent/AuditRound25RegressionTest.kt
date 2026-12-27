package com.mobileagent

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.mobileagent.data.linux.TarExtractor
import com.mobileagent.data.prefs.applyPrefValue
import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.ApiKeyPoolClient
import com.mobileagent.net.ApiKeyPoolManager
import com.mobileagent.net.OpenAiClient
import com.mobileagent.util.AppLog
import com.mobileagent.util.LogLevel
import com.mobileagent.util.readLogBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

/**
 * 审计第 22 轮（r22）回归测试：
 * - ApiKeyPoolClient 旁路调用在多 Key 全部 401/429 时不进入死循环
 * - PrefCodec 布尔解码损坏值时保留原值而不静默变 false
 * - TarExtractor 拒绝 `.` 普通文件 / 符号链接条目而不破坏 destDir
 * - readLogBytes 损坏 .gz 正常抛错且不泄漏；AppLog.dump 多文件有界尾读
 */
class AuditRound25RegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun apiKeyPoolClientAuxiliaryCallDoesNotInfiniteLoopWhenAllKeysFail401() {
        val manager = ApiKeyPoolManager(clock = { 1_000L }).apply {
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
                    override fun listModels(): List<String> {
                        val n = attempts.incrementAndGet()
                        check(n <= 10) { "infinite retry loop detected ($n attempts)" }
                        throw ApiHttpException(401, null, message = "HTTP 401 for $key")
                    }
                }
            },
            delayMs = {}
        )

        try {
            client.listModels()
            fail("expected ApiHttpException")
        } catch (e: ApiHttpException) {
            assertEquals(401, e.statusCode)
        }
        assertEquals(2, attempts.get())
    }

    @Test
    fun apiKeyPoolClientAuxiliaryCallDoesNotInfiniteLoopWhenAllKeysFail429() {
        val manager = ApiKeyPoolManager(clock = { 1_000L }).apply {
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
                    override fun listModels(): List<String> {
                        val n = attempts.incrementAndGet()
                        check(n <= 10) { "infinite retry loop detected ($n attempts)" }
                        throw ApiHttpException(429, 5_000L, message = "HTTP 429 for $key")
                    }
                }
            },
            delayMs = {}
        )

        try {
            client.listModels()
            fail("expected ApiHttpException")
        } catch (e: ApiHttpException) {
            assertEquals(429, e.statusCode)
        }
        assertEquals(2, attempts.get())
    }

    @Test
    fun prefCodecBooleanIgnoresCorruptValueAndPreservesExisting() {
        val key = booleanPreferencesKey("feature_flag")
        val prefs = mutablePreferencesOf(key to true)

        applyPrefValue(prefs, "feature_flag", "b:corrupt")
        assertEquals(true, prefs[key])

        applyPrefValue(prefs, "feature_flag", "b:1")
        assertEquals(true, prefs[key])

        applyPrefValue(prefs, "feature_flag", "b:false")
        assertEquals(false, prefs[key])

        applyPrefValue(prefs, "feature_flag", "b:true")
        assertEquals(true, prefs[key])
    }

    @Test
    fun tarExtractorSkipsDotRegularFileAndDotSymlinkWithoutBreakingDestDir() {
        val destDir = tempFolder.newFolder("tar_dest")
        val tarBytes = buildTar(
            TarEntrySpec(name = ".", type = '0', content = "bad-root-file".toByteArray()),
            TarEntrySpec(name = "./", type = '2', linkName = "ok.txt"),
            TarEntrySpec(name = "ok.txt", type = '0', content = "hello-tar".toByteArray())
        )

        TarExtractor.extract(ByteArrayInputStream(tarBytes), destDir)

        assertTrue(destDir.isDirectory)
        val okFile = File(destDir, "ok.txt")
        assertTrue(okFile.isFile)
        assertEquals("hello-tar", okFile.readText())
    }

    @Test
    fun logPathsReadLogBytesValidAndCorruptGz() {
        val validGz = tempFolder.newFile("valid.log.gz")
        GZIPOutputStream(validGz.outputStream()).use { it.write("line-ok\n".toByteArray()) }
        assertEquals("line-ok\n", readLogBytes(validGz).decodeToString())

        val corruptGz = tempFolder.newFile("corrupt.log.gz")
        corruptGz.writeBytes(byteArrayOf(0x1f, 0x00, 0x01, 0x02, 0x03))
        try {
            readLogBytes(corruptGz)
            fail("expected IOException on corrupt gzip")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun appLogDumpReadsNewestBoundedTailAcrossFiles() {
        val logDir = tempFolder.newFolder("logs_tail")
        val infoDir = File(logDir, "info").apply { mkdirs() }
        val older = File(infoDir, "system-2026-01-01.log")
        val newer = File(infoDir, "system-2026-01-02.log")
        older.writeText("OLD-PAYLOAD-".repeat(200) + "\n")
        newer.writeText("NEW-MARKER-END\n")

        AppLog.setRootForTest(logDir)
        val dumped = AppLog.dump(level = LogLevel.INFO, date = null, limitChars = 100)
        assertTrue(dumped.contains("NEW-MARKER-END"))
        assertFalse(dumped.contains("OLD-PAYLOAD-"))
        assertTrue(dumped.length <= 100)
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
