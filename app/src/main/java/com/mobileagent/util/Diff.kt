package com.mobileagent.util

/**
 * 行级 unified diff（UX Batch 2.2）。
 *
 * 用来在文件编辑工具真正落盘前，给用户一份「会改什么」的预览：
 *  - 只按行比较，不做字符级（手机上屏幕窄，字符级 diff 可读性差且实现重）
 *  - LCS 动态规划，O(n*m)；文件超过 [MAX_LINES] 行时降级为「整体替换」摘要，
 *    避免大文件把内存和 CPU 打满
 */

/** 单个 diff 行。 */
data class DiffLine(
    val kind: Kind,
    val text: String,
    /** 在旧文本中的行号（从 1 开始）；ADD 行为 null。 */
    val oldLine: Int?,
    /** 在新文本中的行号（从 1 开始）；DEL 行为 null。 */
    val newLine: Int?
) {
    enum class Kind { CONTEXT, ADD, DEL }
}

/** 一组连续的增删（unified diff 里的一个 hunk）。 */
data class DiffHunk(
    val lines: List<DiffLine>
)

data class DiffPreview(
    val hunks: List<DiffHunk>,
    val addedLines: Int,
    val deletedLines: Int,
    /** true 表示文件行数超过 [MAX_LINES]，已降级为整文件替换摘要。 */
    val degraded: Boolean
) {
    val isEmpty: Boolean get() = addedLines == 0 && deletedLines == 0
}

/** 超过此行数就降级为「整体替换」，不再做 LCS。 */
const val DIFF_MAX_LINES: Int = 2000

/** 单行超过此长度就截断，避免一行把屏幕撑爆。 */
private const val MAX_LINE_CHARS = 200

/** 剥离公共前后缀后 LCS DP 矩阵单元数上限（100 万 Int ≈ 4MB），防止大差异在低内存设备上 OOM。 */
private const val DIFF_MAX_DP_CELLS = 1_000_000L

/**
 * 生成 [oldText] → [newText] 的行级 diff。
 *
 * 上下文行数取 [context]（默认 3，unified diff 惯例）；
 * 相距不超过 2*[context] 的 hunk 会合并，避免碎片化。
 */
fun lineDiff(
    oldText: String,
    newText: String,
    context: Int = 3
): DiffPreview {
    val oldLines = splitLines(oldText)
    val newLines = splitLines(newText)

    if (oldLines.size > DIFF_MAX_LINES || newLines.size > DIFF_MAX_LINES) {
        return DiffPreview(
            hunks = emptyList(),
            addedLines = newLines.size,
            deletedLines = oldLines.size,
            degraded = true
        )
    }

    if (oldLines == newLines) {
        return DiffPreview(hunks = emptyList(), addedLines = 0, deletedLines = 0, degraded = false)
    }

    val script = lcsScript(oldLines, newLines)
        ?: return DiffPreview(
            hunks = emptyList(),
            addedLines = newLines.size,
            deletedLines = oldLines.size,
            degraded = true
        )
    val raw = mutableListOf<DiffLine>()
    var oldIndex = 0
    var newIndex = 0
    for (op in script) {
        when (op) {
            Op.KEEP -> {
                raw += DiffLine(
                    DiffLine.Kind.CONTEXT,
                    oldLines[oldIndex].clampLine(),
                    oldIndex + 1,
                    newIndex + 1
                )
                oldIndex++
                newIndex++
            }
            Op.DEL -> {
                raw += DiffLine(DiffLine.Kind.DEL, oldLines[oldIndex].clampLine(), oldIndex + 1, null)
                oldIndex++
            }
            Op.ADD -> {
                raw += DiffLine(DiffLine.Kind.ADD, newLines[newIndex].clampLine(), null, newIndex + 1)
                newIndex++
            }
        }
    }

    val hunks = groupHunks(raw, context)
    return DiffPreview(
        hunks = hunks,
        addedLines = raw.count { it.kind == DiffLine.Kind.ADD },
        deletedLines = raw.count { it.kind == DiffLine.Kind.DEL },
        degraded = false
    )
}

/**
 * 把 diff 渲染成 unified diff 文本（带 `--- a` / `+++ b` 头与 `@@` hunk 头）。
 *
 * @param oldPath 旧文件路径，仅用于文件头展示
 * @param newPath 新文件路径，仅用于文件头展示
 * @param maxHunks 最多输出多少个 hunk，超出部分折叠成一行说明（防止确认浮层无限长）
 */
fun renderUnifiedDiff(
    oldText: String,
    newText: String,
    oldPath: String = "a",
    newPath: String = "b",
    maxHunks: Int = 20
): String {
    val preview = lineDiff(oldText, newText)
    if (preview.degraded) {
        return "--- $oldPath\n+++ $newPath\n" +
            "@@ 文件较大（超过 $DIFF_MAX_LINES 行），按整文件替换预览 @@\n" +
            "-${preview.deletedLines} 行 → +${preview.addedLines} 行"
    }
    if (preview.isEmpty) return ""

    val sb = StringBuilder()
    sb.append("--- ").append(oldPath).append('\n')
    sb.append("+++ ").append(newPath).append('\n')
    val shown = preview.hunks.take(maxHunks)
    shown.forEach { hunk ->
        val oldStart = hunk.lines.firstOrNull { it.oldLine != null }?.oldLine ?: 0
        val newStart = hunk.lines.firstOrNull { it.newLine != null }?.newLine ?: 0
        val oldCount = hunk.lines.count { it.kind != DiffLine.Kind.ADD }
        val newCount = hunk.lines.count { it.kind != DiffLine.Kind.DEL }
        sb.append("@@ -").append(oldStart).append(',').append(oldCount)
            .append(" +").append(newStart).append(',').append(newCount).append(" @@\n")
        hunk.lines.forEach { line ->
            val prefix = when (line.kind) {
                DiffLine.Kind.CONTEXT -> ' '
                DiffLine.Kind.ADD -> '+'
                DiffLine.Kind.DEL -> '-'
            }
            sb.append(prefix).append(line.text).append('\n')
        }
    }
    val hidden = preview.hunks.size - shown.size
    if (hidden > 0) {
        sb.append("...（还有 $hidden 处改动未展开）\n")
    }
    return sb.toString().trimEnd()
}

/** 按行切分；末尾换行不产生多余空行。 */
internal fun splitLines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    val lines = normalized.split('\n').toMutableList()
    // 末尾换行会切出一个空串，去掉它，否则每个文件都多一行差异
    if (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
    return lines
}

private fun String.clampLine(): String =
    if (length <= MAX_LINE_CHARS) this else take(MAX_LINE_CHARS) + "…(已截断)"

private enum class Op { KEEP, DEL, ADD }

/**
 * LCS 编辑脚本。返回按旧文本顺序优先（DEL 在 ADD 之前）的操作序列。
 *
 * 矩阵开 O(n*m) 个 Int，2000*2000 = 4M 项 ≈ 16MB，可接受；
 * 超过 [DIFF_MAX_LINES] 的调用方已在 [lineDiff] 里被拦掉。
 */
private fun lcsScript(old: List<String>, new: List<String>): List<Op>? {
    var prefix = 0
    val minLen = minOf(old.size, new.size)
    while (prefix < minLen && old[prefix] == new[prefix]) prefix++
    var suffix = 0
    while (suffix < minLen - prefix &&
        old[old.size - 1 - suffix] == new[new.size - 1 - suffix]
    ) suffix++

    val midOld = old.subList(prefix, old.size - suffix)
    val midNew = new.subList(prefix, new.size - suffix)
    val n = midOld.size
    val m = midNew.size
    if (n.toLong() * m > DIFF_MAX_DP_CELLS) return null

    val ops = ArrayList<Op>(old.size + new.size - prefix - suffix)
    repeat(prefix) { ops += Op.KEEP }

    if (n > 0 || m > 0) {
        // dp[i][j] = midOld[i..] 与 midNew[j..] 的 LCS 长度；剥离公共前后缀后再分配矩阵
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (midOld[i] == midNew[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }
        var i = 0
        var j = 0
        while (i < n && j < m) {
            if (midOld[i] == midNew[j]) {
                ops += Op.KEEP
                i++
                j++
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                // 删旧的优先：同一行的「改」渲染成先 - 后 +，阅读顺序更自然
                ops += Op.DEL
                i++
            } else {
                ops += Op.ADD
                j++
            }
        }
        while (i < n) {
            ops += Op.DEL
            i++
        }
        while (j < m) {
            ops += Op.ADD
            j++
        }
    }

    repeat(suffix) { ops += Op.KEEP }
    return ops
}

/** 把全量 diff 行按 [context] 上下文切成 hunk，并合并相邻过近的 hunk。 */
private fun groupHunks(lines: List<DiffLine>, context: Int): List<DiffHunk> {
    val changed = lines.indices.filter { lines[it].kind != DiffLine.Kind.CONTEXT }
    if (changed.isEmpty()) return emptyList()

    val hunks = mutableListOf<DiffHunk>()
    var start = (changed.first() - context).coerceAtLeast(0)
    var end = (changed.first() + context).coerceAtMost(lines.lastIndex)

    for (k in 1 until changed.size) {
        val idx = changed[k]
        // end 已含前一个改动点之后的 context 行，新改动点前推 context 行若与 end 重叠/相邻则合并
        if (idx - end <= context + 1) {
            end = (idx + context).coerceAtMost(lines.lastIndex)
        } else {
            hunks += DiffHunk(lines.subList(start, end + 1).toList())
            start = (idx - context).coerceAtLeast(0)
            end = (idx + context).coerceAtMost(lines.lastIndex)
        }
    }
    hunks += DiffHunk(lines.subList(start, end + 1).toList())
    return hunks
}
