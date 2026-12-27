package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

class ZipWriterTest {

    @Test
    fun packsEntriesWithNestedNames() {
        val bytes = ZipWriter.build(
            listOf(
                "plugin.json" to """{"id":"x"}""".toByteArray(),
                "packages/main.js" to "var a = 1;".toByteArray()
            )
        )

        val read = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                read[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }

        assertEquals(2, read.size)
        assertEquals("""{"id":"x"}""", read["plugin.json"])
        assertEquals("var a = 1;", read["packages/main.js"])
    }

    @Test
    fun emptyInputStillProducesValidZip() {
        val bytes = ZipWriter.build(emptyList())

        assertTrue(bytes.isNotEmpty())
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            assertNull(zip.nextEntry)
        }
    }
}
