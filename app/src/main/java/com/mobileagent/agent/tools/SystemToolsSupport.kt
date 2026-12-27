package com.mobileagent.agent.tools

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 一条通知的内存快照（进程内环形缓冲用，**不落盘**，避免隐私持久化）。
 *
 * 放在本文件而不是 NotificationDigestService 里，是为了让 SystemInfoTools 与单测都能
 * 直接构造它，不必碰 Android 的 NotificationListenerService。
 */
data class NotificationEntry(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val timestampMs: Long
)

/** 一个联系人号码行（同一个人可能有多个号码，各自一行）。 */
data class ContactEntry(val displayName: String, val number: String)

/** 日历查询时间窗：毫秒，左闭右开。 */
data class TimeRange(val startMs: Long, val endMs: Long)

/**
 * 结构化系统工具（日历 / 联系人 / 定位 / 通知）共用的**纯函数**。
 *
 * 这里只允许出现 JDK 类型（java.time / Locale / 字符串），不得 import android.*：
 * JVM 单测（SystemToolsSupportTest）直接调用这些函数，跑在无 Android 运行时的环境里。
 */
object SystemToolsSupport {

    /** calendar_events 的默认查询天数。 */
    const val DEFAULT_CALENDAR_DAYS = 7
    const val MAX_CALENDAR_DAYS = 365

    /** notifications_recent 的默认条数 / 上限（与环形缓冲容量一致）。 */
    const val DEFAULT_NOTIFICATION_LIMIT = 20
    const val MAX_NOTIFICATION_LIMIT = 100

    /** device_location 的默认等待秒数 / 上限。 */
    const val DEFAULT_LOCATION_TIMEOUT_SECONDS = 10
    const val MAX_LOCATION_TIMEOUT_SECONDS = 60

    /** contacts_search 最多返回多少条。 */
    const val MAX_CONTACT_RESULTS = 10

    /** 单条通知正文最多保留多少字符（超出截断加省略号）。 */
    const val NOTIFICATION_TEXT_MAX_CHARS = 120

    /** 单次日历查询最多返回多少条事件（防止一个季度会议灌爆上下文）。 */
    const val MAX_CALENDAR_EVENTS = 50

    private const val DAY_MS = 24L * 60L * 60L * 1000L

    private val DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
    private val DATE_ONLY = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
    private val CLOCK_ONLY = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    /** days 非法（<=0）时退回默认 7 天；过大时截到 365 天。 */
    fun clampDays(days: Int): Int =
        if (days <= 0) DEFAULT_CALENDAR_DAYS else days.coerceAtMost(MAX_CALENDAR_DAYS)

    /** limit 非法（<=0）时退回默认 20；过大时截到 100（= 环形缓冲容量）。 */
    fun clampNotificationLimit(limit: Int): Int =
        if (limit <= 0) DEFAULT_NOTIFICATION_LIMIT else limit.coerceAtMost(MAX_NOTIFICATION_LIMIT)

    /** timeoutSeconds 非法（<=0）时退回默认 10 秒；过大时截到 60 秒。 */
    fun clampLocationTimeoutSeconds(seconds: Int): Int =
        if (seconds <= 0) DEFAULT_LOCATION_TIMEOUT_SECONDS
        else seconds.coerceAtMost(MAX_LOCATION_TIMEOUT_SECONDS)

    /**
     * 日历查询时间窗：从 [nowMs] 起算 [days] 天（days 先经 [clampDays] 归一）。
     * 左闭右开，正好喂给 CalendarContract.Instances 的 BEGIN/END 路径参数。
     */
    fun calendarQueryRange(nowMs: Long, days: Int): TimeRange {
        val safeDays = clampDays(days)
        return TimeRange(nowMs, nowMs + safeDays * DAY_MS)
    }

    /**
     * 通知正文归一化：把换行/连续空白压成单个空格，去首尾空白，超长截断加「…」。
     * null 与空白串都归一成空串（调用方据此决定是否显示「(无正文)」）。
     */
    fun truncateNotificationText(raw: String?, maxChars: Int = NOTIFICATION_TEXT_MAX_CHARS): String {
        if (maxChars <= 0) return ""
        val flat = raw?.replace(WHITESPACE, " ")?.trim().orEmpty()
        if (flat.length <= maxChars) return flat
        val cut = if (maxChars > 1 && Character.isHighSurrogate(flat[maxChars - 1])) maxChars - 1 else maxChars
        return flat.substring(0, cut).trimEnd() + "…"
    }

    /** 号码归一：只留数字与开头的 +，用于去重比对（不做任何改写，原号码照原样返回给模型）。 */
    fun normalizeNumber(number: String): String {
        val trimmed = number.trim()
        val digits = trimmed.filter { it.isDigit() }
        return if (trimmed.startsWith("+")) "+$digits" else digits
    }

    /**
     * 联系人结果去重 + 排序 + 截断。
     *
     * 去重键 = 显示名（忽略大小写）+ 归一号码；同名不同号视为不同行（真实场景常见双卡/座机）。
     * 排序：先按显示名忽略大小写升序，再按归一号码升序，最后按原号码兜底，保证结果稳定可复现。
     * limit <= 0 表示不截断。
     */
    fun dedupeAndSortContacts(
        raw: List<ContactEntry>,
        limit: Int = MAX_CONTACT_RESULTS
    ): List<ContactEntry> {
        val seen = HashSet<String>(raw.size * 2)
        val kept = ArrayList<ContactEntry>(raw.size)
        for (entry in raw) {
            val name = entry.displayName.trim()
            val number = entry.number.trim()
            if (name.isEmpty() && number.isEmpty()) continue
            val key = name.lowercase(Locale.US) + "|" + normalizeNumber(number)
            if (!seen.add(key)) continue
            kept += ContactEntry(name, number)
        }
        kept.sortWith(
            compareBy<ContactEntry> { it.displayName.lowercase(Locale.US) }
                .thenBy { normalizeNumber(it.number) }
                .thenBy { it.number }
        )
        return if (limit > 0) kept.take(limit) else kept
    }

    /** 联系人姓名是否命中关键字（忽略大小写、忽略首尾空白；空关键字视为命中）。 */
    fun matchesContactQuery(displayName: String, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return displayName.contains(q, ignoreCase = true)
    }

    /** 经纬度格式化：固定小数位（默认 6 位，约 0.1 米），非有限值退回 "?"。 */
    fun formatCoordinate(value: Double, decimals: Int = 6): String {
        if (!value.isFinite()) return "?"
        val digits = decimals.coerceIn(0, 10)
        return String.format(Locale.US, "%.${digits}f", value)
    }

    /** 精度格式化：取整数米（Location.accuracy 是半径米），非有限值或负数退回 "?"。 */
    fun formatAccuracy(accuracyMeters: Float): String {
        if (!accuracyMeters.isFinite() || accuracyMeters < 0f) return "?"
        return String.format(Locale.US, "%.0f", accuracyMeters.toDouble())
    }

    /** 毫秒时间戳 → "yyyy-MM-dd HH:mm"（数字格式，与界面语言无关）。 */
    fun formatTimestamp(millis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DATE_TIME.withZone(zone).format(Instant.ofEpochMilli(millis))

    /**
     * 日历事件时间段：同一天显示 "2026-10-27 09:00 ~ 10:30"，
     * 跨天显示 "2026-10-27 23:00 ~ 2026-10-28 01:00"，全天事件显示 "2026-10-27 全天"。
     */
    fun formatEventRange(
        startMs: Long,
        endMs: Long,
        allDay: Boolean,
        zone: ZoneId = ZoneId.systemDefault()
    ): String {
        if (allDay) {
            return DATE_ONLY.withZone(zone).format(Instant.ofEpochMilli(startMs)) + " 全天"
        }
        val startInstant = Instant.ofEpochMilli(startMs)
        val endInstant = Instant.ofEpochMilli(endMs)
        val startDate = DATE_ONLY.withZone(zone).format(startInstant)
        val endDate = DATE_ONLY.withZone(zone).format(endInstant)
        val startClock = CLOCK_ONLY.withZone(zone).format(startInstant)
        val endClock = CLOCK_ONLY.withZone(zone).format(endInstant)
        return if (startDate == endDate) {
            "$startDate $startClock ~ $endClock"
        } else {
            "$startDate $startClock ~ $endDate $endClock"
        }
    }

    private val WHITESPACE = Regex("\\s+")
}
