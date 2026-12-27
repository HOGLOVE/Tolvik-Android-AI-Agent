package com.mobileagent.agent.tools

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ReadDocumentToolTest {

    @Test
    fun extractDocxTextReadsParagraphsAndPages() {
        val docXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:r><w:t>First paragraph</w:t></w:r></w:p>
                <w:p><w:r><w:t>Second paragraph</w:t></w:r></w:p>
              </w:body>
            </w:document>
        """.trimIndent()
        val zip = buildZip("word/document.xml" to docXml)

        val page1 = extractDocxText(zip, start = 1, limit = 1).getOrThrow()
        assertTrue(page1.contains("First paragraph"))
        assertTrue(page1.contains("start=2"))

        val page2 = extractDocxText(zip, start = 2, limit = 1).getOrThrow()
        assertTrue(page2.contains("Second paragraph"))
    }

    @Test
    fun extractXlsxTextMapsSharedStringsAndSheetNames() {
        val wb = """
            <?xml version="1.0" encoding="UTF-8"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheets><sheet name="Sales" sheetId="1"/></sheets>
            </workbook>
        """.trimIndent()
        val sst = """
            <?xml version="1.0" encoding="UTF-8"?>
            <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <si><t>Product</t></si>
              <si><t>Revenue</t></si>
            </sst>
        """.trimIndent()
        val sheet1 = """
            <?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="s"><v>0</v></c>
                  <c r="B1" t="s"><v>1</v></c>
                </row>
                <row r="2">
                  <c r="A2" t="inlineStr"><is><t>Widget</t></is></c>
                  <c r="B2"><v>420</v></c>
                </row>
              </sheetData>
            </worksheet>
        """.trimIndent()
        val zip = buildZip(
            "xl/workbook.xml" to wb,
            "xl/sharedStrings.xml" to sst,
            "xl/worksheets/sheet1.xml" to sheet1
        )

        val out = extractXlsxText(zip, sheetSelector = "Sales").getOrThrow()
        assertTrue(out.contains("XLSX [Sales]"))
        assertTrue(out.contains("Product\tRevenue"))
        assertTrue(out.contains("Widget\t420"))
    }

    private fun buildZip(vararg entries: Pair<String, String>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }
}
