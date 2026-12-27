package com.mobileagent.agent

/**
 * 提示词前缀缓存体检：找出提示词里会让 LLM 前缀缓存失效的「易变内容」。
 *
 * 供应商的 prompt 缓存按前缀匹配命中：提示词里只要混入每轮都会变的日期、时间、
 * UUID、请求 ID，或 `{{date}}` / `{{time}}` 模板变量（ChatViewModel.expandPromptVars
 * 每轮会替换成当前日期/时间），整段前缀就会作废。
 *
 * 本类只做检测、不改写文本；纯 Kotlin、无 Android 依赖，可在 JVM 单测里直接跑。
 */
internal object PromptCacheLint {

    enum class IssueKind { DATE, TIME, DATETIME, UUID, REQUEST_ID, VARIABLE }

    data class Issue(val line: Int, val kind: IssueKind, val snippet: String)

    /** snippet 最长字符数（含省略号）。 */
    private const val MAX_SNIPPET_LENGTH = 40

    /** 日期+时间连写，先于 DATE / TIME 判定。 */
    private val DATETIME_REGEX = Regex("""\d{4}-\d{2}-\d{2}[ T]\d{1,2}:\d{2}(?::\d{2})?""")
    private val DATE_REGEX = Regex("""\d{4}-\d{2}-\d{2}""")
    private val TIME_REGEX = Regex("""\d{1,2}:\d{2}(?::\d{2})?""")
    private val UUID_REGEX =
        Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
    private val REQUEST_ID_REGEX = Regex("""(?i)(?:req[-_][0-9a-z]{4,}|request[_-]?id)""")

    /** 只有每轮会变的 date / time 算易变；{{model}}、{{assistant_name}} 会话内固定，不报。 */
    private val VARIABLE_REGEX = Regex("""\{\{(?:date|time)\}\}""")

    /**
     * 检测提示词里的易变内容；行号 1 起。无命中返回空列表。
     *
     * 每行独立匹配；同一行同类只记一条（取该行第一次出现的片段）。
     */
    fun detect(text: String): List<Issue> {
        if (text.isEmpty()) return emptyList()
        val issues = mutableListOf<Issue>()
        text.lines().forEachIndexed { index, line ->
            if (line.isNotEmpty()) detectLine(index + 1, line, issues)
        }
        return issues
    }

    private fun detectLine(lineNumber: Int, line: String, out: MutableList<Issue>) {
        // DATETIME 先判并占住整段，避免同一段日期+时间又被 DATE / TIME 各报一次。
        val consumed = BooleanArray(line.length)
        DATETIME_REGEX.find(line)?.let { match ->
            markConsumed(consumed, match.range)
            out += Issue(lineNumber, IssueKind.DATETIME, snippet(match.value))
        }
        firstUncovered(DATE_REGEX, line, consumed)?.let { match ->
            out += Issue(lineNumber, IssueKind.DATE, snippet(match.value))
        }
        firstUncovered(TIME_REGEX, line, consumed)?.let { match ->
            out += Issue(lineNumber, IssueKind.TIME, snippet(match.value))
        }
        UUID_REGEX.find(line)?.let { match ->
            out += Issue(lineNumber, IssueKind.UUID, snippet(match.value))
        }
        REQUEST_ID_REGEX.find(line)?.let { match ->
            out += Issue(lineNumber, IssueKind.REQUEST_ID, snippet(match.value))
        }
        VARIABLE_REGEX.find(line)?.let { match ->
            out += Issue(lineNumber, IssueKind.VARIABLE, snippet(match.value))
        }
    }

    private fun firstUncovered(regex: Regex, line: String, consumed: BooleanArray): MatchResult? =
        regex.findAll(line).firstOrNull { match -> match.range.none { consumed[it] } }

    private fun markConsumed(consumed: BooleanArray, range: IntRange) {
        for (i in range) consumed[i] = true
    }

    private fun snippet(raw: String): String =
        if (raw.length <= MAX_SNIPPET_LENGTH) {
            raw
        } else {
            raw.take(MAX_SNIPPET_LENGTH - 1) + "…"
        }
}
