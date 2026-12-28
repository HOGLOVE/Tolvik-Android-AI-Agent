package com.mobileagent.agent.tools

import com.mobileagent.agent.currentForRun

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.PathRuleMatcher
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.util.asBooleanOrNull
import com.mobileagent.util.asTextOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import com.mobileagent.model.ToolResult

/** 关键字/正则匹配器（纯逻辑，便于单测）。 */
internal class QueryMatcher(
    private val query: String,
    regex: Boolean,
    private val caseSensitive: Boolean = true
) {
    private val pattern: Regex? = if (regex) {
        if (caseSensitive) Regex(query) else Regex(query, RegexOption.IGNORE_CASE)
    } else {
        null
    }

    fun matches(text: String): Boolean {
        val re = pattern ?: return text.contains(query, ignoreCase = !caseSensitive)
        return try {
            re.containsMatchIn(InterruptibleCharSequence(text, System.nanoTime() + REGEX_LINE_TIMEOUT_NANOS))
        } catch (_: RegexTimeoutException) {
            false
        }
    }

    private class RegexTimeoutException : RuntimeException()

    private class InterruptibleCharSequence(
        private val delegate: CharSequence,
        private val deadlineNanos: Long
    ) : CharSequence {
        private var ops = 0
        override val length: Int get() = delegate.length
        override fun get(index: Int): Char {
            if ((++ops and 0x3FF) == 0) {
                if (Thread.currentThread().isInterrupted || System.nanoTime() > deadlineNanos) {
                    throw RegexTimeoutException()
                }
            }
            return delegate[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            InterruptibleCharSequence(delegate.subSequence(startIndex, endIndex), deadlineNanos)
        override fun toString(): String = delegate.toString()
    }

    private companion object {
        private const val REGEX_LINE_TIMEOUT_NANOS = 200_000_000L // 200ms per line
    }
}

/** 在文件内容里逐行匹配，命中则追加 `路径:行号: 行内容`（纯函数，可选前后上下文行）。 */
internal fun collectLineHits(
    path: String,
    content: String,
    matcher: QueryMatcher,
    hits: MutableList<String>,
    limit: Int,
    contextLines: Int = 0
) {
    if (contextLines <= 0) {
        var lineNo = 0
        for (line in content.lineSequence()) {
            lineNo++
            if (hits.size >= limit) return
            if (matcher.matches(line)) {
                hits += "$path:$lineNo: ${line.trim().take(MAX_HIT_LINE_CHARS)}"
            }
        }
        return
    }
    val lines = content.lines()
    for (idx in lines.indices) {
        if (hits.size >= limit) return
        if (!matcher.matches(lines[idx])) continue
        val start = (idx - contextLines).coerceAtLeast(0)
        val end = (idx + contextLines).coerceAtMost(lines.lastIndex)
        val snippet = buildString {
            append("$path:${idx + 1}: ${lines[idx].trim().take(MAX_HIT_LINE_CHARS)}")
            for (ctxIdx in start..end) {
                if (ctxIdx == idx) continue
                append("\n  ${ctxIdx + 1}| ${lines[ctxIdx].trim().take(MAX_HIT_LINE_CHARS)}")
            }
        }
        hits += snippet
    }
}

private const val MAX_HIT_LINE_CHARS = 200
private const val MAX_OUTPUT_CHARS = 8000

/**
 * 把命中列表拼成给模型看的正文（纯函数）。
 *
 * 关键语义：`hits` 允许比 `limit` 多一条——那是「探一格」的结果。只有第 N+1 条真的存在，
 * 才敢说「可能还有更多」；恰好 N 条时说「可能还有更多」会让模型为不存在的结果换关键词重搜。
 */
internal fun formatSearchResult(
    query: String,
    hits: List<String>,
    limit: Int,
    skippedOversize: Int = 0
): String {
    if (hits.isEmpty()) {
        val suffix = if (skippedOversize > 0) "（跳过 $skippedOversize 个超大文件）" else ""
        return "未找到匹配：$query$suffix"
    }

    val hasMore = hits.size > limit
    val visible = if (hasMore) hits.take(limit) else hits
    val body = visible.joinToString("\n").take(MAX_OUTPUT_CHARS)
    val notes = buildString {
        if (hasMore) append("\n...(已达上限 $limit 条，可能还有更多，可缩小 path 或提高 max_results)")
        if (skippedOversize > 0) append("\n(跳过 $skippedOversize 个超大文件)")
        if (body.length >= MAX_OUTPUT_CHARS) append("\n...(输出已截断)")
    }
    val returned = if (hasMore) "$limit 条（已截断）" else "${visible.size} 条"
    return "共 $returned 命中：\n$body$notes"
}

/**
 * 在工作区内搜索：先匹配文件名，再逐行匹配文本内容，返回「路径:行号: 内容」。
 * 只读工具，可与同轮其他只读工具并行执行。
 */
class SearchTool(private val provider: WorkspaceProvider) : AgentTool {

    override val name = "search"
    override val description =
        "在工作区内搜索文本：先匹配文件名，再逐行匹配文件内容，返回「路径:行号: 内容」。" +
            "支持正则（regex=true）。查代码/找符号/定位文本优先用它，比逐个 read_file 高效。"

    override val isReadOnly = true
    override val requiredArgs = listOf("query")

    /** 命中的是文件正文片段，与 read_file 同源，按不可信处理（1.23.44）。 */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("query") {
            put("type", "string")
            put("description", "要查找的关键字或正则表达式")
        }
        putJsonObject("path") {
            put("type", "string")
            put("description", "搜索起点（相对工作区根目录），留空=根目录")
        }
        putJsonObject("regex") {
            put("type", "boolean")
            put("description", "true 时把 query 当正则；默认 false（纯文本包含）")
        }
        putJsonObject("max_results") {
            put("type", "integer")
            put("description", "最多返回多少条，默认 50，上限 200")
        }
        putJsonObject("glob") {
            put("type", "string")
            put("description", "可选文件路径 glob 过滤（如 *.kt 或 src/**/*.kt）")
        }
        putJsonObject("case_sensitive") {
            put("type", "boolean")
            put("description", "是否区分大小写，默认 true")
        }
        putJsonObject("context_lines") {
            put("type", "integer")
            put("description", "命中行前后附带的上下文行数，默认 0，上限 5")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val query = args.stringArg("query")
        if (query.isBlank()) return@withContext ToolResult.error("query 不能为空")

        val startPath = args.stringArg("path")
        val useRegex = args["regex"].asBooleanOrNull() ?: false
        val limit = (args["max_results"].asTextOrNull()?.toIntOrNull() ?: DEFAULT_RESULTS)
            .coerceIn(1, MAX_RESULTS)
        val glob = args.stringArg("glob").trim()
        val globPatterns = if (glob.isEmpty()) emptyList() else listOf(glob)
        val caseSensitive = args["case_sensitive"].asBooleanOrNull() ?: true
        val contextLines = (args["context_lines"].asTextOrNull()?.toIntOrNull() ?: 0)
            .coerceIn(0, MAX_CONTEXT_LINES)

        val matcher = runCatching { QueryMatcher(query, useRegex, caseSensitive) }
            .getOrElse { return@withContext ToolResult.error("正则非法: ${it.message}") }

        // 多探一条：只有真存在第 N+1 条命中时才敢说「可能还有更多」，
        // 否则模型会为不存在的结果换关键词重搜（正是要治的重复调用）。
        val probeLimit = limit + 1

        val workspace = provider.currentForRun()
        val hits = mutableListOf<String>()
        var visitedFiles = 0
        var visitedDirs = 0
        var skippedOversize = 0

        // 广度优先遍历目录；深度、目录数与访问文件数均设上限，避免跑飞
        val queue = ArrayDeque<Pair<String, Int>>()
        queue += startPath to 0
        while (queue.isNotEmpty() && hits.size < probeLimit && visitedFiles < MAX_VISITED_FILES && visitedDirs < MAX_VISITED_DIRS) {
            val (dir, depth) = queue.removeFirst()
            if (depth > MAX_DEPTH) continue
            visitedDirs++

            val listed = workspace.list(dir)
            if (listed.isFailure) continue
            val entries = listed.getOrNull().orEmpty()
            for (entry in entries) {
                if (hits.size >= probeLimit || visitedFiles >= MAX_VISITED_FILES) break
                if (entry.isDirectory) {
                    queue += entry.path to (depth + 1)
                    continue
                }
                if (globPatterns.isNotEmpty() && !PathRuleMatcher.match(globPatterns, entry.path)) {
                    continue
                }
                visitedFiles++

                if (matcher.matches(entry.name)) {
                    hits += "${entry.path}: (文件名匹配)"
                    continue
                }
                if (entry.size > MAX_FILE_BYTES) {
                    skippedOversize++
                    continue
                }

                val content = workspace.read(entry.path).getOrNull() ?: continue
                if (content.contains('\u0000')) continue
                collectLineHits(entry.path, content, matcher, hits, probeLimit, contextLines)
            }
        }

        ToolResult.ok(formatSearchResult(query, hits, limit, skippedOversize))
    }

    // DEFAULT_RESULTS / MAX_RESULTS 被 readCacheKey（agent 包）复用来对齐缓存键口径，故可见性放到 internal
    internal companion object {
        internal const val DEFAULT_RESULTS = 50
        internal const val MAX_RESULTS = 200
        internal const val MAX_CONTEXT_LINES = 5
        private const val MAX_VISITED_FILES = 500
        private const val MAX_VISITED_DIRS = 500
        private const val MAX_DEPTH = 12
        private const val MAX_FILE_BYTES = 256 * 1024L
    }
}
