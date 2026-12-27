package com.mobileagent.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream

class BackupInputLimitTest {
    @Test
    fun acceptsInputAtLimit() {
        val bytes = "{\"ok\":true}".toByteArray()
        assertEquals(bytes.toString(Charsets.UTF_8), readBackupUtf8Bounded(ByteArrayInputStream(bytes), bytes.size.toLong()))
    }

    @Test
    fun rejectsInputOverLimitWhileStreaming() {
        val bytes = ByteArray(1024) { 65 }
        assertThrows(IllegalArgumentException::class.java) {
            readBackupUtf8Bounded(ByteArrayInputStream(bytes), 100)
        }
    }

    @Test
    fun rejectsNegativeLimit() {
        assertThrows(IllegalArgumentException::class.java) {
            readBackupUtf8Bounded(ByteArrayInputStream(byteArrayOf()), -1)
        }
    }
}
