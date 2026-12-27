package com.mobileagent.audit

import com.mobileagent.data.linux.TarExtractor
import com.mobileagent.data.linux.readTerminalLineBounded
import com.mobileagent.device.readStreamBounded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.nio.file.Files

class AuditRound3RegressionTest {

    @Test
    fun rootShellReadStreamBoundedTruncatesOverflowWithoutOom() {
        val raw = "a".repeat(200)
        val out = readStreamBounded(ByteArrayInputStream(raw.toByteArray()), maxChars = 64)
        assertTrue(out.startsWith("a".repeat(64)))
        assertTrue(out.contains("已截断"))

        val exact = readStreamBounded(ByteArrayInputStream("hello".toByteArray()), maxChars = 64)
        assertEquals("hello", exact)
    }

    @Test
    fun tarExtractorRejectsExcessiveEmptyEntries() {
        // Build a synthetic ustar stream with 10 zero-byte file entries and enforce maxEntries = 5.
        val tarBytes = ByteArrayOutputStream()
        repeat(10) { idx ->
            val header = ByteArray(512)
            val name = "empty_$idx.txt".toByteArray()
            System.arraycopy(name, 0, header, 0, name.size)
            val size = "00000000000".toByteArray()
            System.arraycopy(size, 0, header, 124, size.size)
            header[156] = '0'.code.toByte()
            tarBytes.write(header)
        }
        tarBytes.write(ByteArray(1024))

        val dir = Files.createTempDirectory("tar-limit-test").toFile()
        try {
            var threw = false
            try {
                TarExtractor.extract(ByteArrayInputStream(tarBytes.toByteArray()), dir, maxEntries = 5)
            } catch (e: IOException) {
                threw = e.message?.contains("条目数超过上限") == true
            }
            assertTrue("TarExtractor must reject archives exceeding maxEntries", threw)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun terminalLineReaderCapsLongLinesAndHandlesEof() {
        val reader = BufferedReader(StringReader("short\n" + "x".repeat(100) + "\nlast"))
        assertEquals("short", readTerminalLineBounded(reader, maxChars = 16))
        val second = readTerminalLineBounded(reader, maxChars = 16)!!
        assertTrue(second.startsWith("x".repeat(16)))
        assertTrue(second.contains("已截断"))
        assertEquals("last", readTerminalLineBounded(reader, maxChars = 16))
        assertNull(readTerminalLineBounded(reader, maxChars = 16))
    }
}
