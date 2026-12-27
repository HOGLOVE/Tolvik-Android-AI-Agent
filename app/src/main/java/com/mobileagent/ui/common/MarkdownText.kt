package com.mobileagent.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.R
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import androidx.compose.material3.LocalContentColor

private val KEYWORDS = setOf(
    "fun", "val", "var", "if", "else", "for", "while", "return", "class", "object",
    "interface", "when", "is", "in", "as", "true", "false", "null", "import", "package",
    "public", "private", "internal", "suspend", "override", "companion", "data",
    "const", "vararg", "lateinit", "by", "this", "super", "try", "catch", "finally",
    "throw", "do", "break", "continue", "typealias", "enum", "sealed"
)

private val NUMBERED_LINE = Regex("^\\d+\\.\\s")

private val TYPES = setOf(
    "String", "Int", "Long", "Double", "Float", "Boolean", "Char", "Byte", "Short",
    "Unit", "Any", "List", "Map", "Set", "Array", "MutableList", "MutableMap",
    "Flow", "Result", "Pair", "Triple"
)

private data class SyntaxColors(
    val keyword: Color,
    val type: Color,
    val string: Color,
    val number: Color,
    val comment: Color,
    val plain: Color
)

@Composable
private fun syntaxColors(): SyntaxColors {
    // 用 MaterialTheme 的实际亮度判断，覆盖设置里强制深色的情况
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return if (dark) {
        SyntaxColors(
            keyword = Color(0xFFCC7832),
            type = Color(0xFFA9B7C6),
            string = Color(0xFF6A8759),
            number = Color(0xFF6897BB),
            comment = Color(0xFF808080),
            plain = MaterialTheme.colorScheme.onSurface
        )
    } else {
        SyntaxColors(
            keyword = Color(0xFFB06A00),
            type = Color(0xFF1F5FA8),
            string = Color(0xFF1E7B34),
            number = Color(0xFF0B6BA8),
            comment = Color(0xFF7A7A7A),
            plain = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
    /** 末尾渐显的字符数（平滑输出用）；只作用于最后一个文字块，0 = 不渐显。 */
    fadeTail: Int = 0
) {
    if (monospace) {
        Text(
            text = markdown,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            modifier = modifier
        )
        return
    }

    // 流式期间只重解析尾部块，前缀结果复用（见 MarkdownBlockCache）
    val blocks = remember { MarkdownBlockCache() }.blocks(markdown)

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        blocks.forEachIndexed { blockIndex, block ->
            androidx.compose.runtime.key(blockIndex, block::class) {
            val tail = if (blockIndex == blocks.lastIndex) fadeTail else 0
            when (block) {
                is Block.Heading -> Text(
                    text = block.text,
                    style = when (block.level) {
                        1 -> MaterialTheme.typography.titleLarge
                        2 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    },
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = Spacing.xs)
                )
                is Block.Code -> CodeBlock(block.language, block.content)
                is Block.Table -> TableBlock(block.rows)
                is Block.Bullet -> Row(modifier = Modifier.fillMaxWidth()) {
                    Text("• ", style = MaterialTheme.typography.bodyMedium)
                    InlineText(
                        text = block.text,
                        modifier = Modifier.weight(1f),
                        fadeTail = tail
                    )
                }
                is Block.Numbered -> Row(modifier = Modifier.fillMaxWidth()) {
                    Text("${block.number}. ", style = MaterialTheme.typography.bodyMedium)
                    InlineText(
                        text = block.text,
                        modifier = Modifier.weight(1f),
                        fadeTail = tail
                    )
                }
                is Block.Quote -> Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.primary)
                    )
                    InlineText(
                        text = block.text,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 8.dp),
                        fadeTail = tail
                    )
                }
                is Block.Paragraph -> InlineText(text = block.text, fadeTail = tail)
            }
            }
        }
    }
}

@Composable
private fun TableBlock(rows: List<List<String>>) {
    if (rows.isEmpty()) return
    val header = rows.first()
    val body = rows.drop(1)
    val columnCount = rows.maxOf { it.size }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        shape = RoundedCornerShape(Radius.sm),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 4.dp)
        ) {
            TableRow(
                cells = header,
                columnCount = columnCount,
                header = true
            )
            HorizontalDivider()
            body.forEach { row ->
                TableRow(cells = row, columnCount = columnCount, header = false)
            }
        }
    }
}

@Composable
private fun TableRow(cells: List<String>, columnCount: Int, header: Boolean) {
    val codeBg = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    val codeColor = MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier
            .background(
                if (header) {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                } else {
                    Color.Transparent
                }
            )
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(columnCount) { index ->
            val cell = cells.getOrNull(index).orEmpty()
            Text(
                text = remember(cell, codeBg, codeColor) { buildInline(cell, codeBg, codeColor) },
                style = if (header) {
                    MaterialTheme.typography.labelLarge
                } else {
                    MaterialTheme.typography.bodySmall
                },
                fontWeight = if (header) FontWeight.Bold else null,
                modifier = Modifier
                    .width(120.dp)
                    .padding(horizontal = 10.dp)
            )
        }
    }
}

@Composable
private fun CodeBlock(language: String, code: String) {
    val clipboard = LocalClipboardManager.current
    val colors = syntaxColors()
    val lines = remember(code) { code.lines() }
    var expanded by remember { mutableStateOf(false) }
    val collapsible = lines.size > COLLAPSE_LINE_THRESHOLD
    val visibleCode = remember(code, expanded) {
        if (collapsible && !expanded) {
            lines.take(COLLAPSE_LINE_THRESHOLD).joinToString("\n")
        } else {
            code
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(Radius.md),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = language.ifBlank { "code" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = { runCatching { clipboard.setText(AnnotatedString(code)) } }
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = stringResource(R.string.md_copy_code),
                        modifier = Modifier.padding(6.dp)
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    text = remember(visibleCode, colors) { highlight(visibleCode, colors) },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            }

            if (collapsible) {
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (expanded) {
                            stringResource(R.string.md_collapse)
                        } else {
                            stringResource(R.string.md_expand_all, lines.size)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun InlineText(text: String, modifier: Modifier = Modifier, fadeTail: Int = 0) {
    // 方向 B：正文无容器后，inline code 用 primary 12% 染底 + primary 字色，与黑底拉开
    val codeBg = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    val codeColor = MaterialTheme.colorScheme.primary
    val annotated = remember(text, codeBg, codeColor) { buildInline(text, codeBg, codeColor) }
    Text(
        text = if (fadeTail > 0) TailFade.apply(annotated, LocalContentColor.current, fadeTail) else annotated,
        style = MaterialTheme.typography.bodyMedium,
        modifier = modifier
    )
}

private fun buildInline(text: String, codeBg: Color, codeColor: Color): AnnotatedString = buildAnnotatedString {
    var i = 0
    var noMoreBold = false
    var noMoreCode = false
    var noMoreStrike = false
    var noMoreItalic = false
    while (i < text.length) {
        when {
            !noMoreBold && text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > 0) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(text.substring(i + 2, end)) }
                    i = end + 2
                } else {
                    noMoreBold = true
                    append(text[i]); i++
                }
            }
            !noMoreCode && text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > 0) {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = codeBg,
                            color = codeColor,
                            fontSize = 12.sp
                        )
                    ) { append(text.substring(i + 1, end)) }
                    i = end + 1
                } else {
                    noMoreCode = true
                    append(text[i]); i++
                }
            }
            !noMoreStrike && text.startsWith("~~", i) -> {
                val end = text.indexOf("~~", i + 2)
                if (end > 0) {
                    withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                        append(text.substring(i + 2, end))
                    }
                    i = end + 2
                } else {
                    noMoreStrike = true
                    append(text[i]); i++
                }
            }
            !noMoreItalic && text[i] == '*' && i + 1 < text.length && text[i + 1] != '*' -> {
                val end = text.indexOf('*', i + 1)
                if (end > 0) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(text.substring(i + 1, end)) }
                    i = end + 1
                } else {
                    noMoreItalic = true
                    append(text[i]); i++
                }
            }
            else -> {
                append(text[i]); i++
            }
        }
    }
}

private fun highlight(code: String, colors: SyntaxColors): AnnotatedString = buildAnnotatedString {
    var i = 0
    var buffer = StringBuilder()

    fun flush() {
        if (buffer.isNotEmpty()) {
            append(buffer.toString())
            buffer = StringBuilder()
        }
    }

    while (i < code.length) {
        val c = code[i]
        when {
            c == '"' -> {
                flush()
                var end = i + 1
                while (end < code.length && code[end] != '"') {
                    if (code[end] == '\\' && end + 1 < code.length) end++
                    end++
                }
                if (end < code.length) end++
                val clampedEnd = end.coerceAtMost(code.length)
                withStyle(SpanStyle(color = colors.string)) { append(code.substring(i, clampedEnd)) }
                end = clampedEnd
                i = end
            }
            c == '/' && i + 1 < code.length && code[i + 1] == '/' -> {
                flush()
                var end = code.indexOf('\n', i)
                if (end < 0) end = code.length
                withStyle(SpanStyle(color = colors.comment)) { append(code.substring(i, end)) }
                i = end
            }
            c.isLetter() || c == '_' -> {
                var end = i
                while (end < code.length && (code[end].isLetterOrDigit() || code[end] == '_')) end++
                val word = code.substring(i, end)
                buffer.append(word)
                flush()
                when {
                    word in KEYWORDS -> withStyle(
                        SpanStyle(color = colors.keyword, fontWeight = FontWeight.Bold)
                    ) { append(word) }
                    word in TYPES -> withStyle(SpanStyle(color = colors.type)) { append(word) }
                    word.first().isUpperCase() -> withStyle(SpanStyle(color = colors.type)) { append(word) }
                    else -> append(word)
                }
                i = end
            }
            c.isDigit() -> {
                flush()
                var end = i
                while (end < code.length && (code[end].isDigit() || code[end] == '.')) end++
                withStyle(SpanStyle(color = colors.number)) { append(code.substring(i, end)) }
                i = end
            }
            else -> {
                buffer.append(c)
                i++
            }
        }
    }
    flush()
}

internal sealed interface Block {
    data class Heading(val level: Int, val text: String) : Block
    data class Code(val language: String, val content: String) : Block
    data class Table(val rows: List<List<String>>) : Block
    data class Bullet(val text: String) : Block
    data class Numbered(val number: Int, val text: String) : Block
    data class Quote(val text: String) : Block
    data class Paragraph(val text: String) : Block
}

internal const val COLLAPSE_LINE_THRESHOLD = 12

/**
 * 稳定前缀的行数：从开头数到「最后一个位于代码块之外的空行」为止。
 * 前缀一定落在完整的块边界上，因此它的解析结果可以跨帧复用；只有尾部需要重解析。
 */
internal fun stablePrefixLength(lines: List<String>): Int {
    var inFence = false
    var boundary = 0
    lines.forEachIndexed { index, line ->
        if (line.startsWith("```")) {
            inFence = !inFence
            return@forEachIndexed
        }
        if (!inFence && line.isBlank()) boundary = index + 1
    }
    return boundary
}

/**
 * Markdown 块解析缓存：流式输出时每个 delta 都会带一份更长的全文，
 * 逐次全量重解析是 O(n²)。这里只重解析「未定型的尾部」，前缀结果按内容比对复用。
 */
/** 字符偏移版稳定前缀扫描：不分配全量 lines 列表或拼接整段前缀字符串。 */
private fun stablePrefixCharOffset(markdown: String): Int {
    var inFence = false
    var boundary = 0
    var pos = 0
    val len = markdown.length
    while (pos < len) {
        val nl = markdown.indexOf('\n', pos)
        val lineEnd = if (nl < 0) len else nl
        val contentEnd = if (lineEnd > pos && markdown[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
        if (contentEnd - pos >= 3 &&
            markdown[pos] == '`' &&
            markdown[pos + 1] == '`' &&
            markdown[pos + 2] == '`'
        ) {
            inFence = !inFence
        } else if (!inFence) {
            var blank = true
            for (k in pos until contentEnd) {
                if (!markdown[k].isWhitespace()) {
                    blank = false
                    break
                }
            }
            if (blank) {
                boundary = if (nl < 0) len else nl + 1
            }
        }
        if (nl < 0) break
        pos = nl + 1
    }
    return boundary
}

internal class MarkdownBlockCache {
    private var cachedMarkdown: String? = null
    private var cachedFullBlocks: List<Block> = emptyList()
    private var cachedPrefix: String? = null
    private var cachedBlocks: List<Block> = emptyList()

    fun blocks(markdown: String): List<Block> {
        if (markdown == cachedMarkdown) return cachedFullBlocks
        val splitOffset = stablePrefixCharOffset(markdown)
        val prev = cachedPrefix
        val head = if (prev != null && prev.length == splitOffset && markdown.regionMatches(0, prev, 0, splitOffset)) {
            cachedBlocks
        } else {
            val prefix = if (splitOffset == 0) "" else markdown.substring(0, splitOffset)
            (if (prefix.isEmpty()) emptyList() else parseBlocks(prefix)).also {
                cachedPrefix = prefix
                cachedBlocks = it
            }
        }
        val full = if (splitOffset >= markdown.length) head else head + parseBlocks(markdown.substring(splitOffset))
        cachedMarkdown = markdown
        cachedFullBlocks = full
        return full
    }
}

internal fun parseBlocks(markdown: String): List<Block> {
    val blocks = mutableListOf<Block>()
    val lines = markdown.lines()
    var i = 0

    while (i < lines.size) {
        val line = lines[i]

        if (line.startsWith("```")) {
            val language = line.removePrefix("```").trim()
            val content = StringBuilder()
            i++
            while (i < lines.size && !lines[i].startsWith("```")) {
                content.appendLine(lines[i])
                i++
            }
            if (i < lines.size) i++
            blocks.add(Block.Code(language, content.toString().trimEnd()))
            continue
        }

        when {
            line.isBlank() -> { i++ }
            line.startsWith("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1]) -> {
                val rows = mutableListOf<List<String>>()
                rows.add(splitTableRow(line))
                i += 2
                while (i < lines.size && lines[i].startsWith("|")) {
                    rows.add(splitTableRow(lines[i]))
                    i++
                }
                blocks.add(Block.Table(rows))
            }
            line.startsWith("# ") -> { blocks.add(Block.Heading(1, line.removePrefix("# ").trim())); i++ }
            line.startsWith("## ") -> { blocks.add(Block.Heading(2, line.removePrefix("## ").trim())); i++ }
            line.startsWith("### ") -> { blocks.add(Block.Heading(3, line.removePrefix("### ").trim())); i++ }
            line.startsWith("> ") -> { blocks.add(Block.Quote(line.removePrefix("> ").trim())); i++ }
            line.startsWith("- ") || line.startsWith("* ") -> {
                blocks.add(Block.Bullet(line.drop(2).trim())); i++
            }
            NUMBERED_LINE.containsMatchIn(line) -> {
                val number = line.takeWhile { it.isDigit() }.toIntOrNull() ?: 1
                val text = line.substringAfter(". ").trim()
                blocks.add(Block.Numbered(number, text)); i++
            }
            else -> {
                val paragraph = StringBuilder(line)
                i++
                while (i < lines.size && lines[i].isNotBlank() &&
                    !lines[i].startsWith("```") && !lines[i].startsWith("#") &&
                    !lines[i].startsWith("> ") && !lines[i].startsWith("- ") &&
                    !lines[i].startsWith("* ") && !NUMBERED_LINE.containsMatchIn(lines[i]) &&
                    !(lines[i].startsWith("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1]))
                ) {
                    paragraph.append(' ').append(lines[i].trim())
                    i++
                }
                blocks.add(Block.Paragraph(paragraph.toString().trim()))
            }
        }
    }
    return blocks
}

private fun isTableSeparator(line: String): Boolean {
    val cells = splitTableRow(line)
    return cells.isNotEmpty() && cells.all { cell ->
        cell.isNotEmpty() && cell.all { it == '-' || it == ':' || it == ' ' }
    }
}

private fun splitTableRow(line: String): List<String> =
    line.trim().trim('|').split('|').map { it.trim() }
