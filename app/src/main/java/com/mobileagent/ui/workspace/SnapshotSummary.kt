package com.mobileagent.ui.workspace

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 快照列表的摘要格式化（纯 JVM，无 Android API）。
 *
 * 抽成纯函数的原因：这一层最容易出「边界算错」——1 字节显示成 0 KB、时间戳差 8 小时、
 * 路径太长把列表撑破。放这里就能在 JVM 单测里直接盯，不必起模拟器。
 *
 * 语言显式传入（[SummaryLang]）而不是取 `Resources`：纯函数拿不到 Context，
 * 而界面文案又必须跟随系统语言，所以只能把语言当参数。
 */
enum class SummaryLang { ZH, EN }

/** 一次改动相对「改动前」的性质。 */
enum class ChangeKind { CREATED, DELETED, MODIFIED, UNCHANGED }

/** 截断后的若干行 + 被省略的条数（详情展开时显示「还有 N 项」）。 */
data class DetailLines(val lines: List<String>, val hiddenCount: Int)

object SnapshotSummary {

    /** 详情里最多显示多少个文件。 */
    const val DETAIL_FILE_LIMIT = 20

    /** 详情里最多显示多少行 diff。 */
    const val DETAIL_DIFF_LIMIT = 12

    /** 单行（路径 / diff 行）最多保留多少字符。 */
    const val DETAIL_LINE_MAX_CHARS = 96

    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR
    private const val WEEK = 7 * DAY

    /** 默认的绝对时间格式：同一年内足够用，又不会把列表挤满。 */
    const val TIME_PATTERN = "MM-dd HH:mm"

    /**
     * 绝对时间。测试里显式传 [zone] 才能不受机器时区影响。
     */
    fun formatTime(
        millis: Long,
        pattern: String = TIME_PATTERN,
        zone: TimeZone = TimeZone.getDefault()
    ): String = SimpleDateFormat(pattern, Locale.US)
        .apply { timeZone = zone }
        .format(Date(millis))

    /**
     * 相对时间：刚刚 / N 分钟前 / N 小时前 / N 天前，超过一周退回绝对时间。
     *
     * 未来时间（时钟回拨、快照时间戳比 now 还新）直接走绝对时间，不显示「-3 分钟前」。
     */
    fun formatRelativeTime(
        millis: Long,
        nowMillis: Long,
        lang: SummaryLang,
        zone: TimeZone = TimeZone.getDefault()
    ): String {
        val diff = nowMillis - millis
        return when {
            diff < 0L -> formatTime(millis, zone = zone)
            diff < MINUTE -> if (lang == SummaryLang.ZH) "刚刚" else "just now"
            diff < HOUR -> relative(diff / MINUTE, lang, "分钟前", " min ago")
            diff < DAY -> relative(diff / HOUR, lang, "小时前", " h ago")
            diff < WEEK -> relative(diff / DAY, lang, "天前", " d ago")
            else -> formatTime(millis, zone = zone)
        }
    }

    private fun relative(value: Long, lang: SummaryLang, zhSuffix: String, enSuffix: String): String =
        if (lang == SummaryLang.ZH) "$value$zhSuffix" else "$value$enSuffix"

    /**
     * 字节数 → 人类可读。
     *
     * 小数固定一位、用 `Locale.US`：某些地区用逗号做小数点，`String.format` 不指定 Locale
     * 会跟着系统走，列表里就会出现「1,5 KB」这种与代码里断言不一致的字符串。
     * 负数按「未知」显示破折号，避免界面出现 `-1 B`。
     */
    fun formatSize(bytes: Long): String {
        if (bytes < 0) return "—"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble() / 1024
        var index = 0
        while (value >= 1024 && index < units.lastIndex) {
            value /= 1024
            index++
        }
        return String.format(Locale.US, "%.1f %s", value, units[index])
    }

    /** 「N 个文件」。计数为负按 0 处理（防御脏数据，不让界面出现「-1 个文件」）。 */
    fun fileCountSummary(count: Int, lang: SummaryLang): String {
        val safe = count.coerceAtLeast(0)
        return if (lang == SummaryLang.ZH) {
            "$safe 个文件"
        } else if (safe == 1) {
            "1 file"
        } else {
            "$safe files"
        }
    }

    /** 文本的 UTF-8 字节数；null 视为 0。 */
    fun contentBytes(text: String?): Long =
        text?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L

    /**
     * 列表里显示的「大小」：优先取改动后的内容（用户看到的是文件现在的样子），
     * 删除类记录没有 after，退回 before。
     */
    fun sizeBytes(before: String?, after: String?): Long = contentBytes(after ?: before)

    fun changeKind(before: String?, after: String?): ChangeKind = when {
        before == null && after == null -> ChangeKind.UNCHANGED
        before == null -> ChangeKind.CREATED
        after == null -> ChangeKind.DELETED
        before == after -> ChangeKind.UNCHANGED
        else -> ChangeKind.MODIFIED
    }

    fun changeKindLabel(kind: ChangeKind, lang: SummaryLang): String {
        val zh = lang == SummaryLang.ZH
        return when (kind) {
            ChangeKind.CREATED -> if (zh) "新建" else "created"
            ChangeKind.DELETED -> if (zh) "删除" else "deleted"
            ChangeKind.MODIFIED -> if (zh) "修改" else "modified"
            ChangeKind.UNCHANGED -> if (zh) "未变" else "unchanged"
        }
    }

    /** 一行摘要：「write_file · 修改 docs/a.md」。工具名缺失时用 `?` 占位，不显示空串。 */
    fun summaryLine(
        toolName: String,
        path: String,
        before: String?,
        after: String?,
        lang: SummaryLang
    ): String {
        val tool = toolName.ifBlank { "?" }
        val kind = changeKindLabel(changeKind(before, after), lang)
        return "$tool · $kind $path"
    }

    /**
     * 单行截断：把换行压成空格（diff 行里有换行会撑坏行高），超长补省略号。
     * [maxChars] ≤ 1 时只返回省略号，避免 `take(-1)` 抛异常。
     */
    fun truncateDetailLine(line: String, maxChars: Int = DETAIL_LINE_MAX_CHARS): String {
        // 先吃 CRLF 再单独处理换行/回车：否则 "a\r\nb" 会变成两个空格
        val cleaned = line.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').trim()
        if (maxChars <= 1) return "…"
        if (cleaned.length <= maxChars) return cleaned
        return cleaned.take(maxChars - 1).trimEnd() + "…"
    }

    /** 文件清单截断：最多 [limit] 条，其余只报数量。 */
    fun detailLines(items: List<String>, limit: Int = DETAIL_FILE_LIMIT): DetailLines {
        if (limit <= 0) return DetailLines(emptyList(), items.size)
        if (items.size <= limit) return DetailLines(items, 0)
        return DetailLines(items.take(limit), items.size - limit)
    }

    /** diff 预览截断：去掉末尾空行，最多 [maxLines] 行，每行再过一次 [truncateDetailLine]。 */
    fun diffPreview(diff: String, maxLines: Int = DETAIL_DIFF_LIMIT): DetailLines {
        val all = diff.lines().dropLastWhile { it.isEmpty() }
        if (all.isEmpty()) return DetailLines(emptyList(), 0)
        if (maxLines <= 0) return DetailLines(emptyList(), all.size)
        val shown = all.take(maxLines).map { truncateDetailLine(it) }
        return DetailLines(shown, (all.size - maxLines).coerceAtLeast(0))
    }
}
