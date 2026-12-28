package com.mobileagent.agent.tools

import com.mobileagent.agent.currentForRun

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolOutputClipMode
import com.mobileagent.agent.ToolOutputPolicy
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.data.workspace.WorkspaceReadLimit
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 纯 Kotlin 的 DOCX / XLSX 文档读取工具：
 * - 复用 [readSafeZipEntries] 防 zip-slip 与 zip-bomb；
 * - 使用禁用 DOCTYPE / 外部实体的 [DocumentBuilderFactory] 防 XXE；
 * - 支持按段落 / 工作表行范围分页，输出标记为 [ToolTrust.UNTRUSTED]。
 * - PDF 文字层提取需要 pdfbox-android 或 OCR/MCP 插件，暂返回明确指引。
 */
class ReadDocumentTool(private val provider: WorkspaceProvider) : AgentTool {

    override val name = "read_document"
    override val description =
        "读取工作区内的 DOCX / XLSX 办公文档纯文本与表格（支持 sheet 与 start/limit 分页；PDF 请用 OCR 或外部插件）"

    override val isReadOnly = true
    override val requiredArgs = listOf("path")
    override val trust: ToolTrust = ToolTrust.UNTRUSTED
    override val outputPolicy = ToolOutputPolicy(
        maxInlineChars = 8_000,
        deliveryMaxInlineChars = ToolOutputPolicy.DEFAULT_DELIVERY_INLINE_CHARS,
        clipMode = ToolOutputClipMode.PREFIX,
        continuationHint = "使用 read_document 的 start/limit 或 sheet 参数分段续读"
    )

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "相对于工作区根目录的文档路径（.docx / .xlsx）")
        }
        putJsonObject("sheet") {
            put("type", "string")
            put("description", "仅 XLSX：工作表序号（从 1 开始）或名称，默认 1")
        }
        putJsonObject("start") {
            put("type", "integer")
            put("description", "起始段落/行号（从 1 开始，默认 1）")
        }
        putJsonObject("limit") {
            put("type", "integer")
            put("description", "最多返回多少段/行（默认 100，上限 300）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val rawPath = args.stringArg("path").trim().trim('/')
        if (rawPath.isBlank()) return@withContext ToolResult.error("read_document 需要 path")
        val ext = rawPath.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        val start = ((args["start"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: 1).coerceAtLeast(1)
        val limit = ((args["limit"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val sheet = args.stringArg("sheet").trim()

        if (ext == "pdf") {
            return@withContext ToolResult.error(
                "暂不支持直接提取 PDF 文字层（Android 原生 PdfRenderer 仅支持渲染位图）。请通过 OCR 插件或外部 MCP 文档服务读取：$rawPath"
            )
        }
        if (ext != "docx" && ext != "xlsx") {
            return@withContext ToolResult.error("不支持的文档格式 .$ext（目前支持 .docx / .xlsx）")
        }

        val workspace = provider.currentForRun()
        workspace.localPath(rawPath)?.let { lp ->
            val f = java.io.File(lp)
            if (f.isFile && f.length() > MAX_DOC_BYTES) {
                return@withContext ToolResult.error("文档超过读取上限（${MAX_DOC_BYTES / 1024 / 1024} MB）")
            }
        }
        val bytes = workspace.readBytesCapped(rawPath, MAX_DOC_BYTES).getOrElse {
            return@withContext ToolResult.error("读取文档失败：${it.message}")
        }
        if (bytes.size.toLong() > MAX_DOC_BYTES) {
            return@withContext ToolResult.error("文档超过读取上限（${MAX_DOC_BYTES / 1024 / 1024} MB）")
        }

        val result = when (ext) {
            "docx" -> extractDocxText(bytes, start, limit)
            else -> extractXlsxText(bytes, sheet, start, limit)
        }
        result.fold(
            onSuccess = { ToolResult.ok(it) },
            onFailure = { ToolResult.error("解析 .$ext 失败：${it.message}") }
        )
    }

    private companion object {
        const val DEFAULT_LIMIT = 100
        const val MAX_LIMIT = 300
        const val MAX_DOC_BYTES = WorkspaceReadLimit.MAX_BINARY_BYTES
    }
}

private fun safeXmlFactory(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
    isNamespaceAware = true
    runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
    runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
    runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    runCatching { isXIncludeAware = false }
    runCatching { isExpandEntityReferences = false }
}

private fun parseXmlBytes(bytes: ByteArray) =
    safeXmlFactory().newDocumentBuilder().parse(ByteArrayInputStream(bytes))

/** 从 DOCX 字节流提取段落文本并分页（纯函数，便于单测）。 */
internal fun extractDocxText(bytes: ByteArray, start: Int = 1, limit: Int = 100): Result<String> {
    val entries = readSafeZipEntries(bytes) { it == "word/document.xml" }.getOrElse { return Result.failure(it) }.toMap()
    val docXml = entries["word/document.xml"]
        ?: return Result.failure(IllegalArgumentException("缺少 word/document.xml"))
    return runCatching {
        val doc = parseXmlBytes(docXml)
        val pNodes = doc.getElementsByTagNameNS("*", "p")
        val paragraphs = mutableListOf<String>()
        for (i in 0 until pNodes.length) {
            val pElem = pNodes.item(i) as? Element ?: continue
            val tNodes = pElem.getElementsByTagNameNS("*", "t")
            val sb = StringBuilder()
            for (j in 0 until tNodes.length) {
                sb.append(tNodes.item(j).textContent.orEmpty())
            }
            val line = sb.toString().trim()
            if (line.isNotEmpty()) paragraphs += line
        }
        formatPagedLines("DOCX 段落", paragraphs, start, limit)
    }
}

/** 从 XLSX 字节流提取指定工作表并分页（正确映射 sharedStrings，纯函数便于单测）。 */
internal fun extractXlsxText(
    bytes: ByteArray,
    sheetSelector: String = "",
    start: Int = 1,
    limit: Int = 100
): Result<String> {
    val allXmlEntries = readSafeZipEntries(bytes) {
        it == "xl/sharedStrings.xml" ||
            it == "xl/workbook.xml" ||
            it == "xl/_rels/workbook.xml.rels" ||
            (it.startsWith("xl/worksheets/") && it.endsWith(".xml"))
    }.getOrElse { return Result.failure(it) }.toMap()
    return runCatching {
        val sharedStrings = allXmlEntries["xl/sharedStrings.xml"]?.let(::parseSharedStrings).orEmpty()
        val sheetEntries = allXmlEntries["xl/workbook.xml"]?.let(::parseWorkbookSheets).orEmpty()
        val sheetNames = sheetEntries.map { it.first }
        val sheetIndex = resolveSheetIndex(sheetSelector, sheetNames)
        val relsMap = allXmlEntries["xl/_rels/workbook.xml.rels"]?.let(::parseWorkbookRels).orEmpty()
        val relId = sheetEntries.getOrNull(sheetIndex - 1)?.second
        val resolvedTarget = relId?.let { relsMap[it] }?.let { raw ->
            val trimmed = raw.trimStart('/')
            if (trimmed.startsWith("xl/")) trimmed else "xl/$trimmed"
        }
        val fallbackPath = "xl/worksheets/sheet$sheetIndex.xml"
        val sheetPath = resolvedTarget ?: fallbackPath
        val sheetXml = allXmlEntries[sheetPath] ?: allXmlEntries[fallbackPath]
            ?: throw IllegalArgumentException("未找到工作表 $sheetPath（共 ${sheetNames.size.coerceAtLeast(1)} 个）")

        val doc = parseXmlBytes(sheetXml)
        val rowNodes = doc.getElementsByTagNameNS("*", "row")
        val rows = mutableListOf<String>()
        for (i in 0 until rowNodes.length) {
            val rowElem = rowNodes.item(i) as? Element ?: continue
            val cells = rowElem.getElementsByTagNameNS("*", "c")
            val values = mutableListOf<String>()
            for (j in 0 until cells.length) {
                val cell = cells.item(j) as? Element ?: continue
                values += extractCellText(cell, sharedStrings)
            }
            if (values.any { it.isNotEmpty() }) {
                rows += values.joinToString("\t")
            }
        }
        val label = sheetNames.getOrNull(sheetIndex - 1)?.let { "XLSX [$it]" } ?: "XLSX [sheet$sheetIndex]"
        formatPagedLines(label, rows, start, limit)
    }
}

private fun parseSharedStrings(xml: ByteArray): List<String> {
    val doc = parseXmlBytes(xml)
    val siNodes = doc.getElementsByTagNameNS("*", "si")
    val out = ArrayList<String>(siNodes.length)
    for (i in 0 until siNodes.length) {
        val si = siNodes.item(i) as? Element ?: continue
        val tNodes = si.getElementsByTagNameNS("*", "t")
        val sb = StringBuilder()
        for (j in 0 until tNodes.length) {
            sb.append(tNodes.item(j).textContent.orEmpty())
        }
        out += sb.toString()
    }
    return out
}

private fun parseWorkbookSheets(xml: ByteArray): List<Pair<String, String?>> {
    val doc = parseXmlBytes(xml)
    val nodes = doc.getElementsByTagNameNS("*", "sheet")
    val out = ArrayList<Pair<String, String?>>(nodes.length)
    for (i in 0 until nodes.length) {
        val elem = nodes.item(i) as? Element ?: continue
        val name = elem.getAttribute("name").orEmpty()
        if (name.isNotEmpty()) {
            val rId = elem.getAttributeNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
                .ifBlank { elem.getAttribute("r:id") }
                .ifBlank { null }
            out += name to rId
        }
    }
    return out
}

private fun parseWorkbookRels(xml: ByteArray): Map<String, String> {
    val doc = parseXmlBytes(xml)
    val nodes = doc.getElementsByTagNameNS("*", "Relationship")
    val out = LinkedHashMap<String, String>(nodes.length)
    for (i in 0 until nodes.length) {
        val elem = nodes.item(i) as? Element ?: continue
        val id = elem.getAttribute("Id").orEmpty()
        val target = elem.getAttribute("Target").orEmpty()
        if (id.isNotEmpty() && target.isNotEmpty()) out[id] = target
    }
    return out
}

private fun resolveSheetIndex(selector: String, names: List<String>): Int {
    if (selector.isBlank()) return 1
    selector.toIntOrNull()?.let { if (it >= 1) return it }
    val idx = names.indexOfFirst { it.equals(selector, ignoreCase = true) }
    if (idx >= 0) return idx + 1
    val available = if (names.isEmpty()) "sheet1" else names.joinToString(", ")
    throw IllegalArgumentException("未找到名为「$selector」的工作表（可用工作表：$available）")
}

private fun extractCellText(cell: Element, sharedStrings: List<String>): String {
    val type = cell.getAttribute("t")
    return when (type) {
        "s" -> {
            val idx = firstChildText(cell, "v")?.trim()?.toIntOrNull()
            if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
        }
        "inlineStr" -> {
            val tNodes = cell.getElementsByTagNameNS("*", "t")
            buildString {
                for (k in 0 until tNodes.length) append(tNodes.item(k).textContent.orEmpty())
            }
        }
        else -> firstChildText(cell, "v").orEmpty()
    }
}

private fun firstChildText(parent: Element, localName: String): String? {
    val children = parent.childNodes
    for (i in 0 until children.length) {
        val node = children.item(i)
        if (node.nodeType == Node.ELEMENT_NODE && (node.localName == localName || node.nodeName == localName)) {
            return node.textContent
        }
    }
    return null
}

private fun formatPagedLines(label: String, lines: List<String>, start: Int, limit: Int): String {
    if (lines.isEmpty()) return "$label：(空文档)"
    val from = (start - 1).coerceIn(0, lines.size)
    if (from >= lines.size) return "$label：起始位置 $start 超出总条数 ${lines.size}"
    val to = (from + limit).coerceAtMost(lines.size)
    val body = (from until to).joinToString("\n") { idx -> "${idx + 1}: ${lines[idx]}" }
    val tail = if (to < lines.size) "\n...(共 ${lines.size} 条，可设 start=${to + 1} 续读)" else ""
    return "$label（第 ${from + 1}–$to / ${lines.size} 条）：\n$body$tail"
}
