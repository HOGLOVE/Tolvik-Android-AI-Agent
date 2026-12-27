package com.mobileagent

import com.mobileagent.agent.plugin.js.atomicWriteBytes
import com.mobileagent.agent.plugin.js.atomicWriteText
import com.mobileagent.agent.tools.extractXlsxText
import com.mobileagent.browser.BrowserSecurity
import com.mobileagent.data.linux.TarExtractor
import com.mobileagent.data.workspace.WorkspaceSnapshots
import com.mobileagent.ui.chat.sanitizeAttachmentFileName
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.mobileagent.agent.imageDataUri
import com.mobileagent.model.Attachment
import com.mobileagent.util.readLogBytes
import java.util.zip.GZIPOutputStream
import com.mobileagent.agent.TeamBudgetLedger
import com.mobileagent.agent.tools.substituteUrlTemplate
import com.mobileagent.data.backup.BackupSecrets
import com.mobileagent.net.AnthropicStreamAccumulator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class AuditRound8RegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `sanitizeAttachmentFileName strips path separators and dotdot`() {
        assertEquals("secret.txt", sanitizeAttachmentFileName("../../etc/secret.txt"))
        assertEquals("note.md", sanitizeAttachmentFileName("C:\\Users\\a\\note.md"))
        assertEquals("a_b.txt", sanitizeAttachmentFileName("a..b.txt"))
        assertEquals("attachment", sanitizeAttachmentFileName("   /   "))
    }

    @Test
    fun `WorkspaceSnapshots evicts oldest entries when total char budget exceeded`() = runBlocking {
        val snapshots = WorkspaceSnapshots(tmp.newFolder("snapshots"))
        val big = "x".repeat(3 * 1024 * 1024) // 3M chars per before/after = 6M chars per entry
        snapshots.record("ws", "a.txt", null, big, "write_file")
        snapshots.record("ws", "b.txt", null, big, "write_file")
        snapshots.record("ws", "c.txt", null, big, "write_file")
        val remaining = snapshots.list()
        assertTrue("Expected oldest entries evicted to stay within char budget, got ${remaining.size}", remaining.size <= 2)
        assertEquals("c.txt", remaining.last().path)
    }

    @Test
    fun `BrowserSecurity blocks non-public IPv4 and IPv6 ranges aligned with proxy policy`() {
        assertTrue(BrowserSecurity.isPrivateAddress(InetAddress.getByName("198.18.0.1")))
        assertTrue(BrowserSecurity.isPrivateAddress(InetAddress.getByName("192.0.0.1")))
        assertTrue(BrowserSecurity.isPrivateAddress(InetAddress.getByName("240.0.0.1")))
        assertTrue(BrowserSecurity.isPrivateAddress(InetAddress.getByName("2001:db8::1")))
        assertFalse(BrowserSecurity.isPrivateAddress(InetAddress.getByName("93.184.216.34")))
    }

    @Test
    fun `TarExtractor skips payload on directory entry with non-zero size`() {
        val tar = ByteArrayOutputStream()
        // Directory entry with 10-byte payload (512-byte padded block)
        tar.write(tarHeader("dir1/", '5', 10))
        val pad = ByteArray(512)
        "0123456789".toByteArray().copyInto(pad)
        tar.write(pad)
        // Regular file entry following the directory
        val body = "hello-tar".toByteArray()
        tar.write(tarHeader("dir1/file.txt", '0', body.size.toLong()))
        val fileBlock = ByteArray(512)
        body.copyInto(fileBlock)
        tar.write(fileBlock)
        // Two 512-byte EOF zero blocks
        tar.write(ByteArray(1024))

        val dest = tmp.newFolder("tar_out")
        TarExtractor.extract(ByteArrayInputStream(tar.toByteArray()), dest)
        val extracted = File(dest, "dir1/file.txt")
        assertTrue("Regular file after non-zero-size directory entry must extract cleanly", extracted.isFile)
        assertEquals("hello-tar", extracted.readText())
    }

    @Test
    fun `atomicWriteText and atomicWriteBytes leave no leftover tmp files`() {
        val dir = tmp.newFolder("kv_dir")
        val textTarget = File(dir, "kv.json")
        atomicWriteText(textTarget, """{"a":"b"}""")
        assertEquals("""{"a":"b"}""", textTarget.readText())

        val binTarget = File(dir, "kv.secure")
        atomicWriteBytes(binTarget, byteArrayOf(1, 2, 3, 4))
        assertEquals(4, binTarget.readBytes().size)

        val leftovers = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("No temp files should remain: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun `extractXlsxText fails on nonexistent sheet name instead of silently falling back`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("xl/workbook.xml"))
            zos.write("""<workbook><sheets><sheet name="Sales" sheetId="1"/></sheets></workbook>""".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zos.write("""<worksheet><sheetData><row><c t="inlineStr"><is><t>ok</t></is></c></row></sheetData></worksheet>""".toByteArray())
            zos.closeEntry()
        }
        val bytes = baos.toByteArray()
        assertTrue(extractXlsxText(bytes, "Sales").isSuccess)
        val missing = extractXlsxText(bytes, "DoesNotExist")
        assertTrue("Nonexistent sheet selector must return failure", missing.isFailure)
        assertTrue(missing.exceptionOrNull()?.message.orEmpty().contains("Sales"))
    }


    @Test
    fun `imageDataUri returns null for oversized image files`() {
        val huge = tmp.newFile("huge.png")
        java.io.RandomAccessFile(huge, "rw").use { it.setLength(17L * 1024L * 1024L) }
        val att = Attachment(path = huge.absolutePath, name = "huge.png", mime = "image/png", kind = Attachment.KIND_IMAGE)
        assertEquals(null, imageDataUri(att))
    }

    @Test
    fun `readLogBytes caps decompressed gzip output to maxBytes`() {
        val gz = tmp.newFile("bomb.log.gz")
        GZIPOutputStream(gz.outputStream()).use { out ->
            val chunk = ByteArray(1024) { 'a'.code.toByte() }
            repeat(64) { out.write(chunk) } // 64 KB uncompressed
        }
        val capped = readLogBytes(gz, maxBytes = 4096)
        assertEquals(4096, capped.size)
    }


    @Test
    fun `BackupSecrets redacts and unredacts nested plugin manifest tool headers`() {
        val raw = "s:" + """[{"dir":"/p","manifest":{"id":"p1","tools":[{"name":"t1","headers":"Authorization: Bearer secret-xyz"}]}}]"""
        val redacted = BackupSecrets.redactExtensions(mapOf("plugins" to raw))
        val encoded = redacted["plugins"]!!
        assertFalse("Plugin tool auth header must not leak in backup", encoded.contains("secret-xyz"))
        assertTrue("Plugin tool auth header must be masked", encoded.contains(BackupSecrets.MASK))
        val restored = BackupSecrets.unredactExtensions(redacted)["plugins"]!!
        assertFalse("Unredacted backup must clear mask", restored.contains(BackupSecrets.MASK))
    }

    @Test
    fun `AnthropicStreamAccumulator preserves streamed tool_use input in rawContentBlocks`() {
        val acc = AnthropicStreamAccumulator(Json { ignoreUnknownKeys = true })
        acc.accept("message_start", """{"type":"message_start","message":{"usage":{"input_tokens":10}}}""")
        acc.accept("content_block_start", """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"read_file","input":{}}}""")
        acc.accept("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"path\":\"a.txt\"}"}}""")
        acc.accept("content_block_stop", """{"type":"content_block_stop","index":0}""")
        acc.accept("message_delta", """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}""")
        acc.accept("message_stop", """{"type":"message_stop"}""")
        val completed = acc.complete()
        val block = completed.rawContentBlocks.first().jsonObject
        val input = block["input"]!!.jsonObject
        assertEquals("a.txt", input["path"]!!.jsonPrimitive.content)
    }

    @Test
    fun `substituteUrlTemplate ignores non-primitive JSON args without throwing`() {
        val args = JsonObject(
            mapOf(
                "q" to JsonPrimitive("hello world"),
                "nested" to JsonObject(mapOf("a" to JsonPrimitive(1))),
                "arr" to JsonArray(listOf(JsonPrimitive("x")))
            )
        )
        assertEquals("https://example.com/?q=hello%20world", substituteUrlTemplate("https://example.com/?q={q}", args))
    }

    private fun tarHeader(name: String, type: Char, size: Long): ByteArray {
        val header = ByteArray(512)
        name.toByteArray().copyInto(header, 0)
        "0000755\u0000".toByteArray().copyInto(header, 100)
        "0000000\u0000".toByteArray().copyInto(header, 108)
        "0000000\u0000".toByteArray().copyInto(header, 116)
        String.format("%011o\u0000", size).toByteArray().copyInto(header, 124)
        "00000000000\u0000".toByteArray().copyInto(header, 136)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = type.code.toByte()
        "ustar\u0000".toByteArray().copyInto(header, 257)
        "00".toByteArray().copyInto(header, 263)
        val checksum = header.sumOf { it.toInt() and 0xff }
        String.format("%06o\u0000 ", checksum).toByteArray().copyInto(header, 148)
        return header
    }
}
