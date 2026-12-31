package com.mobileagent.data.backup

import com.mobileagent.model.SessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyBackupImportContractTest {

    @Test
    fun minimalLegacyV1BackupMissingNewerFieldsDecodesWithSafeDefaults() {
        val legacyJson = """
            {
              "version": 1,
              "exportedAt": 1700000000000,
              "preferences": {
                "provider_id": "openai",
                "model": "gpt-4.1-mini"
              },
              "sessions": [
                {
                  "id": 1,
                  "title": "Old Session",
                  "createdAt": 1700000000000,
                  "updatedAt": 1700000001000
                }
              ]
            }
        """.trimIndent()

        val decoded = BackupCodec.decode(legacyJson)
        assertNotNull("Legacy v1 backup must decode cleanly", decoded)
        assertEquals(1, decoded!!.sessions.size)
        assertEquals("Old Session", decoded.sessions.first().title)
        assertTrue(decoded.scheduledRuns.isEmpty())
        assertTrue(decoded.tokenStats.isEmpty())
        assertTrue(decoded.tokenStatsArchive.isEmpty())
        assertTrue(decoded.extensions.isEmpty())
        assertTrue(BackupCodec.isStructurallyValid(decoded))
    }

    @Test
    fun futureBackupWithUnknownKeysIsIgnoredCleanlyWithoutFailingImport() {
        val futureJson = """
            {
              "version": 1,
              "exportedAt": 1800000000000,
              "futureExperimentalFlag": true,
              "futureNestedObject": {"a": 1, "b": ["x", "y"]},
              "preferences": {"model": "gemini-2.5-pro"},
              "sessions": [
                {
                  "id": 7,
                  "title": "Future Session",
                  "createdAt": 1800000000000,
                  "updatedAt": 1800000000500,
                  "unknownSessionField": "ignored"
                }
              ]
            }
        """.trimIndent()

        val decoded = BackupCodec.decode(futureJson)
        assertNotNull("Future backup with unknown fields must still decode", decoded)
        assertEquals("Future Session", decoded!!.sessions.first().title)
        assertEquals("gemini-2.5-pro", decoded.preferences["model"])
    }

    @Test
    fun structurallyInvalidBackupWithDuplicateSessionIdsIsRejected() {
        val dup = BackupPayload(
            version = BackupCodec.BACKUP_VERSION,
            exportedAt = 1700000000000L,
            sessions = listOf(
                SessionEntity(id = 42L, title = "A", createdAt = 1L, updatedAt = 1L),
                SessionEntity(id = 42L, title = "B", createdAt = 2L, updatedAt = 2L)
            )
        )
        assertFalse("Duplicate session IDs must fail structural validation", BackupCodec.isStructurallyValid(dup))
    }

    @Test
    fun encryptedBackupRejectsWrongPassphraseTamperedByteAndTruncatedCiphertext() {
        val plaintext = """{"version":1,"preferences":{"model":"gpt-4.1"}}""".toByteArray(Charsets.UTF_8)
        val encrypted = BackupCrypto.encrypt(plaintext, "correct-horse-battery".toCharArray())
        assertTrue(BackupCrypto.isEncrypted(encrypted))

        val ok = BackupCrypto.decrypt(encrypted, "correct-horse-battery".toCharArray())
        assertNotNull(ok)
        assertEquals(String(plaintext, Charsets.UTF_8), String(ok!!, Charsets.UTF_8))

        // Wrong passphrase -> null
        assertNull(BackupCrypto.decrypt(encrypted, "wrong-passphrase".toCharArray()))

        // 1-byte tampered ciphertext -> null (GCM auth tag failure)
        val tampered = encrypted.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertNull(BackupCrypto.decrypt(tampered, "correct-horse-battery".toCharArray()))

        // Truncated payload -> null
        val truncated = encrypted.copyOf(encrypted.size / 2)
        assertNull(BackupCrypto.decrypt(truncated, "correct-horse-battery".toCharArray()))
    }
}
