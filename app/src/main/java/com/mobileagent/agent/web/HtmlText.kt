package com.mobileagent.agent.web

/**
 * 轻量 HTML 正文提取（纯函数，便于单测）。
 *
 * 不引入额外依赖，只做安全清洗：移除脚本/样式/内嵌对象与标签，解码常见实体，
 * 保留段落换行。网页内容一律视为**不可信输入**，这里只做文本化，不做任何指令解释。
 *
 * 实现刻意**不用回溯型正则**：`(?s)<[^>]+>`、`<!--.*?-->`、`<script.*?</script>` 这类写法在
 * 未闭合标签上会退化成 O(n²)（实测 256KB 构造文本分别要 88s / 31s / 4s），攻击者用一个
 * 网页就能把读取线程挂住十几分钟。这里改为单次线性扫描，最坏情况也只过一遍字符。
 */
internal object HtmlText {

    data class Extracted(
        val title: String,
        val text: String,
        /** 正文超过 [WebUrlSafety.MAX_TEXT_CHARS] 被截断：调用方必须把「到末尾」改成「还有更多」。 */
        val truncated: Boolean = false
    )

    /** 整块丢弃的标签（脚本、样式、内嵌对象、头部）。 */
    private val HIDDEN_TAGS = setOf(
        "script", "style", "noscript", "template", "svg", "iframe", "object", "embed", "head", "canvas"
    )

    /** 块级标签：开闭都换成换行，保留段落结构。 */
    private val BREAK_TAGS = setOf(
        "p", "div", "section", "article", "header", "footer", "main", "aside", "nav",
        "h1", "h2", "h3", "h4", "h5", "h6", "tr", "table", "ul", "ol", "dl", "pre",
        "blockquote", "form", "fieldset"
    )

    private val WHITESPACE = Regex("\\s+")
    private val HTML_ENTITY = Regex("&(?:#([xX]?)([0-9A-Fa-f]+)|([A-Za-z][A-Za-z0-9]{1,31}));")
    private val MANY_NEWLINES = Regex("\n{3,}")
    private val TRAILING_SPACES = Regex("[ \\t\\u00A0]+")

    /**
     * 提取标题与正文。
     *
     * @param contentType 已归一化的 content-type；JSON/纯文本不做标签清洗
     */
    fun extract(raw: String, contentType: String): Extracted {
        if (raw.isEmpty()) return Extracted("", "")
        val isHtml = contentType.contains("html") ||
            raw.take(512).contains("<html", ignoreCase = true) ||
            raw.take(512).contains("<!doctype", ignoreCase = true)
        if (!isHtml && !contentType.contains("xml")) {
            val (text, capped) = capText(normalizePlain(raw))
            return Extracted("", text, capped)
        }
        return extractHtml(raw)
    }

    fun extractHtml(raw: String): Extracted {
        val title = extractTitle(raw)
        val (text, capped) = capText(normalizePlain(decodeEntities(stripMarkup(raw))))
        return Extracted(title, text, capped)
    }

    /** 行内片段文本化：剥标签、解码实体、折叠空白（搜索结果标题/摘要用）。 */
    fun inlineText(raw: String): String =
        decodeEntities(stripMarkup(raw)).replace(WHITESPACE, " ").trim()

    /**
     * 行内片段文本化（紧贴版）：剥标签时**不插入空格**。
     *
     * `真实<em>标题</em>` 在 [inlineText] 里会变成「真实 标题」——中文标题被拆开、
     * 关键词高亮处多出空格。搜索结果的标题/摘要只用行内标签，必须原样拼接。
     */
    fun inlineTextTight(raw: String): String =
        decodeEntities(stripInlineMarkup(raw)).replace(WHITESPACE, " ").trim()

    /** 单遍解码常见命名实体与数字实体；拒绝孤立代理码点，未知实体原样保留，避免双重解码。 */
    fun decodeEntities(raw: String): String {
        if ('&' !in raw) return raw
        return HTML_ENTITY.replace(raw) { match ->
            val named = match.groupValues[3]
            if (named.isNotEmpty()) {
                NAMED_ENTITY_MAP[named.lowercase()] ?: match.value
            } else {
                val hex = match.groupValues[1].isNotEmpty()
                val code = match.groupValues[2].toIntOrNull(if (hex) 16 else 10)
                if (code == null || code == 0 || !Character.isValidCodePoint(code) || code in 0xD800..0xDFFF) {
                    match.value
                } else {
                    String(Character.toChars(code))
                }
            }
        }
    }

    // ---------- 线性扫描 ----------

    private class Tag(val name: String, val closing: Boolean, val end: Int)

    /** 取第一个 `<title>` 的文本；取不到返回空串。 */
    private fun extractTitle(raw: String): String {
        var from = 0
        while (true) {
            val lt = indexOfIgnoreCase(raw, "<title", from)
            if (lt < 0) return ""
            val tag = parseTag(raw, lt)
            if (tag != null && tag.name == "title" && !tag.closing) {
                val end = indexOfIgnoreCase(raw, "</title", tag.end)
                if (end < 0) return ""
                return decodeEntities(raw.substring(tag.end, end))
                    .replace(WHITESPACE, " ")
                    .trim()
            }
            from = lt + 1
        }
    }

    /**
     * 只剥标签、不插入任何分隔（[inlineTextTight] 用）。
     *
     * 与 [stripMarkup] 同一套线性扫描规则，区别只有一条：普通标签直接消失，
     * 不补空格、不按块级/隐藏标签特殊处理——输入是单条搜索结果片段，只有行内标签。
     */
    private fun stripInlineMarkup(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        val n = raw.length
        while (i < n) {
            if (raw[i] != '<') {
                out.append(raw[i])
                i++
                continue
            }
            if (raw.startsWith("<!--", i)) {
                val end = raw.indexOf("-->", i + 4)
                i = if (end < 0) n else end + 3
                continue
            }
            var j = i + 1
            var closed = false
            while (j < n) {
                when (raw[j]) {
                    '>' -> {
                        closed = true
                        break
                    }
                    // 遇到下一个 '<' 说明这段不是标签，按文本保留，避免扫到文末退化成 O(n²)
                    '<' -> break
                    else -> j++
                }
            }
            if (!closed) {
                out.append('<')
                i++
                continue
            }
            i = j + 1
        }
        return out.toString()
    }

    /**
     * 一遍扫描完成注释、声明、隐藏块与普通标签处理。
     *
     * 未闭合的 `<script>` / `<style>` 与被注释掉的尾部按浏览器行为丢弃到文末：
     * 既避免把脚本源码当正文，也保证扫描不回头。
     */
    private fun stripMarkup(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        val n = raw.length
        while (i < n) {
            val ch = raw[i]
            if (ch != '<') {
                out.append(ch)
                i++
                continue
            }
            if (raw.startsWith("<!--", i)) {
                val end = raw.indexOf("-->", i + 4)
                out.append(' ')
                i = if (end < 0) n else end + 3
                continue
            }
            if (i + 1 < n && (raw[i + 1] == '!' || raw[i + 1] == '?')) {
                // <!doctype …> / <?xml …?>：整段丢弃；未闭合按文档结束处理
                val gt = raw.indexOf('>', i + 2)
                out.append(' ')
                i = if (gt < 0) n else gt + 1
                continue
            }
            val tag = parseTag(raw, i)
            if (tag == null) {
                // 不是完整标签（如正文里的 "<" 或不带 ">" 的片段）：按文本保留
                out.append('<')
                i++
                continue
            }
            if (tag.name in HIDDEN_TAGS) {
                out.append(' ')
                i = if (tag.closing) tag.end else findHiddenEnd(raw, tag.name, tag.end)
                continue
            }
            when (tag.name) {
                "br" -> out.append('\n')
                "li" -> if (tag.closing) out.append(' ') else out.append("\n- ")
                in BREAK_TAGS -> out.append('\n')
                else -> out.append(' ')
            }
            i = tag.end
        }
        return out.toString()
    }

    /** 从 [at] 处解析一个标签；不是合法标签（没有 `>`）返回 null。 */
    private fun parseTag(s: String, at: Int): Tag? {        if (at >= s.length || s[at] != '<') return null
        var i = at + 1
        var closing = false
        if (i < s.length && s[i] == '/') {
            closing = true
            i++
        }
        val nameStart = i
        while (i < s.length && isTagNameChar(s[i])) i++
        if (i == nameStart) return null
        val name = s.substring(nameStart, i).lowercase()
        // 找标签结束的 '>'：遇到下一个 '<' 说明这段不是标签（如正文里的 "<a <a"）。
        // 必须在下一个 '<' 处放弃，否则每个 '<' 都会扫到文末，退化成 O(n²)。
        while (i < s.length && s[i] != '>' && s[i] != '<') i++
        if (i >= s.length || s[i] != '>') return null
        return Tag(name, closing, i + 1)
    }

    private fun isTagNameChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '-' || c == ':'

    /** 找隐藏块的结束位置；脚本/样式找不到闭合标签时按「隐藏到文末」处理。 */
    private fun findHiddenEnd(s: String, name: String, from: Int): Int {
        val close = findClosingTag(s, name, from)
        if (name != "head") return if (close < 0) s.length else close
        // HTML5 允许省略 </head>：<body> 一开始 head 就结束。按未闭合丢到文末会把整页正文吃掉。
        val body = indexOfIgnoreCase(s, "<body", from)
        return when {
            body < 0 -> if (close < 0) s.length else close
            close < 0 -> body
            else -> minOf(close, body)
        }
    }

    /** 找 `</name …>` 的结束位置；没有返回 -1。 */
    private fun findClosingTag(s: String, name: String, from: Int): Int {
        var i = from
        while (true) {
            val lt = s.indexOf("</", i)
            if (lt < 0) return -1
            val nameStart = lt + 2
            if (nameStart + name.length <= s.length &&
                s.regionMatches(nameStart, name, 0, name.length, ignoreCase = true)
            ) {
                val after = nameStart + name.length
                if (after >= s.length) return s.length
                if (s[after] == '>' || s[after].isWhitespace()) {
                    val gt = s.indexOf('>', after)
                    return if (gt < 0) s.length else gt + 1
                }
            }
            i = lt + 2
        }
    }

    private fun indexOfIgnoreCase(s: String, needle: String, from: Int): Int {
        var i = from.coerceAtLeast(0)
        val last = s.length - needle.length
        while (i <= last) {
            if (s.regionMatches(i, needle, 0, needle.length, ignoreCase = true)) return i
            i++
        }
        return -1
    }

    private fun normalizePlain(raw: String): String {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
            .replace('\u00A0', ' ')
        val lines = text.lineSequence().map { TRAILING_SPACES.replace(it, " ").trimEnd() }
        return MANY_NEWLINES.replace(lines.joinToString("\n"), "\n\n").trim()
    }

    /**
     * 正文上限按完整码点切，并回报是否真的切过。
     *
     * 静默 `take` 会让 `totalChars` 直接等于上限、`hasMore` 变成 false，模型以为读到了末尾，
     * 实际后半篇被丢掉；必须把截断状态传出去，由工具层给出「还有更多」。
     */
    private fun capText(text: String): Pair<String, Boolean> {
        if (text.length <= WebUrlSafety.MAX_TEXT_CHARS) return text to false
        val cut = WebUrlSafety.alignOffset(text, WebUrlSafety.MAX_TEXT_CHARS)
        return text.substring(0, cut) to true
    }

    private val NAMED_ENTITY_MAP = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "nbsp" to " ", "ensp" to " ", "emsp" to " ", "thinsp" to " ",
        "ndash" to "–", "mdash" to "—", "hellip" to "…", "middot" to "·", "bull" to "•",
        "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”",
        "laquo" to "«", "raquo" to "»", "copy" to "©", "reg" to "®", "trade" to "™",
        "times" to "×", "divide" to "÷", "deg" to "°", "plusmn" to "±",
        "euro" to "€", "pound" to "£", "yen" to "¥", "cent" to "¢",
        "sect" to "§", "para" to "¶", "dagger" to "†", "permil" to "‰",
        "larr" to "←", "rarr" to "→", "uarr" to "↑", "darr" to "↓", "harr" to "↔"
    )
}
