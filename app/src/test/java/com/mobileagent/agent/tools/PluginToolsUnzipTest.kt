package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginToolsUnzipTest {

    @Test
    fun sanitizeZipEntryPathRejectsTraversal() {
        assertEquals("src/Main.kt", sanitizeZipEntryPath("src/Main.kt"))
        assertEquals("a/b.txt", sanitizeZipEntryPath("a/./b.txt"))
        assertNull(sanitizeZipEntryPath("../evil.txt"))
        assertNull(sanitizeZipEntryPath("src/../../evil.txt"))
        assertNull(sanitizeZipEntryPath("/etc/passwd"))
        assertNull(sanitizeZipEntryPath("C:/windows/win.ini"))
    }

    @Test
    fun readSafeZipEntriesExtractsValidArchive() {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry("hello.txt"))
            zos.write("world".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val res = readSafeZipEntries(bos.toByteArray())
        assertTrue(res.isSuccess)
        val entries = res.getOrThrow()
        assertEquals(1, entries.size)
        assertEquals("hello.txt", entries[0].first)
        assertEquals("world", String(entries[0].second, Charsets.UTF_8))
    }

    @Test
    fun readSafeZipEntriesBlocksZipSlipAndSizeLimit() {
        val evil = ByteArrayOutputStream()
        ZipOutputStream(evil).use { zos ->
            zos.putNextEntry(ZipEntry("../escape.txt"))
            zos.write("bad".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        assertTrue(readSafeZipEntries(evil.toByteArray()).isFailure)

        val large = ByteArrayOutputStream()
        ZipOutputStream(large).use { zos ->
            zos.putNextEntry(ZipEntry("big.txt"))
            zos.write("1234567890".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        assertTrue(readSafeZipEntries(large.toByteArray(), maxTotalBytes = 5).isFailure)
    }

    @Test
    fun openUriAllowsOnlyHttpAndHttps() {
        assertTrue(isAllowedOpenUri("https://example.com"))
        assertTrue(isAllowedOpenUri("http://example.com/path"))
        assertFalse(isAllowedOpenUri("javascript:alert(1)"))
        assertFalse(isAllowedOpenUri("file:///data/data/com.mobileagent/"))
        assertFalse(isAllowedOpenUri("content://com.mobileagent.fileprovider/files/a"))
    }
}
