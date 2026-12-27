package com.mobileagent

import com.mobileagent.agent.tools.extractXlsxText
import com.mobileagent.data.backup.BackupCodec
import com.mobileagent.data.backup.BackupPayload
import com.mobileagent.data.backup.BackupSecrets
import com.mobileagent.model.MemoryEntity
import com.mobileagent.ui.chat.ChatProgressNotifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 第 7 轮深度审查回归测试。 */
class AuditRound10RegressionTest {

    @Test
    fun `BackupSecrets redacts and unredacts per-provider extraHeaders`() {
        val raw = mapOf(
            "provider_configs" to """s:[{"providerId":"custom","apiKey":"sk-secret","extraHeaders":"X-Api-Key: topsecret\nCookie: sid=1"}]"""
        )
        val redacted = BackupSecrets.redactPreferences(raw)
        val redactedVal = redacted["provider_configs"].orEmpty()
        assertFalse(redactedVal.contains("topsecret"))
        assertFalse(redactedVal.contains("sid=1"))
        assertTrue(redactedVal.contains(BackupSecrets.MASK))

        val unredacted = BackupSecrets.unredactPreferences(redacted)
        val unredactedVal = unredacted["provider_configs"].orEmpty()
        assertFalse(unredactedVal.contains(BackupSecrets.MASK))
        assertFalse(unredactedVal.contains("topsecret"))
        assertFalse(unredactedVal.contains("sid=1"))
    }

    @Test
    fun `BackupSecrets sanitizeRestoredPreferences strips high-risk security keys and cleartext hosts`() {
        val raw = mapOf(
            "shell_allowlist" to "s:rm -rf",
            "confirm_high_risk" to "b:false",
            "browser_js_eval" to "b:true",
            "model" to "s:gpt-4o",
            "provider_configs" to """s:[{"providerId":"p1","allowCleartextHosts":["10.0.0.1"]}]"""
        )
        val sanitized = BackupSecrets.sanitizeRestoredPreferences(raw)
        assertFalse(sanitized.containsKey("shell_allowlist"))
        assertFalse(sanitized.containsKey("confirm_high_risk"))
        assertFalse(sanitized.containsKey("browser_js_eval"))
        assertEquals("s:gpt-4o", sanitized["model"])
        assertFalse(sanitized["provider_configs"].orEmpty().contains("10.0.0.1"))
    }

    @Test
    fun `BackupCodec isStructurallyValid rejects duplicate memory IDs`() {
        val m1 = MemoryEntity(id = 7L, content = "a", normalized = "a", category = "other", createdAt = 1L, updatedAt = 1L)
        val m2 = MemoryEntity(id = 7L, content = "b", normalized = "b", category = "other", createdAt = 1L, updatedAt = 1L)
        assertFalse(BackupCodec.isStructurallyValid(BackupPayload(memories = listOf(m1, m2))))
    }

    @Test
    fun `extractXlsxText resolves worksheet via workbook rels rId`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun put(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            put(
                "xl/workbook.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets>
                    <sheet name="Summary" sheetId="3" r:id="rId9"/>
                  </sheets>
                </workbook>"""
            )
            put(
                "xl/_rels/workbook.xml.rels",
                """<?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId9" Target="worksheets/sheet3.xml"/>
                </Relationships>"""
            )
            put(
                "xl/worksheets/sheet3.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1"><c r="A1" t="inlineStr"><is><t>RELS_MAPPED_OK</t></is></c></row>
                  </sheetData>
                </worksheet>"""
            )
        }
        val text = extractXlsxText(baos.toByteArray(), sheetSelector = "Summary").getOrThrow()
        assertTrue(text.contains("RELS_MAPPED_OK"))
    }

    @Test
    fun `ChatProgressNotifier showKey distinguishes toolName within same round`() {
        val k1 = ChatProgressNotifier.showKey(round = 1, steps = emptyList(), status = "running", toolName = "read_file")
        val k2 = ChatProgressNotifier.showKey(round = 1, steps = emptyList(), status = "running", toolName = "web_search")
        assertNotEquals(k1, k2)
    }
}
