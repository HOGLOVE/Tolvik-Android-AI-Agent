package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * SystemToolsSupport 的纯函数单测：不碰 Android API（无 Robolectric），
 * 所有与时区相关的断言都显式传 ZoneId，避免受运行机器默认时区影响。
 */
class SystemToolsSupportTest {

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun millisAt(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(shanghai).toInstant().toEpochMilli()

    // --- 参数归一 ---

    @Test
    fun `clampDays falls back to 7 for non-positive and caps at 365`() {
        assertEquals(7, SystemToolsSupport.clampDays(0))
        assertEquals(7, SystemToolsSupport.clampDays(-3))
        assertEquals(7, SystemToolsSupport.clampDays(7))
        assertEquals(1, SystemToolsSupport.clampDays(1))
        assertEquals(365, SystemToolsSupport.clampDays(366))
        assertEquals(365, SystemToolsSupport.clampDays(Int.MAX_VALUE))
    }

    @Test
    fun `clampNotificationLimit falls back to 20 and caps at 100`() {
        assertEquals(20, SystemToolsSupport.clampNotificationLimit(0))
        assertEquals(20, SystemToolsSupport.clampNotificationLimit(-1))
        assertEquals(5, SystemToolsSupport.clampNotificationLimit(5))
        assertEquals(100, SystemToolsSupport.clampNotificationLimit(100))
        assertEquals(100, SystemToolsSupport.clampNotificationLimit(101))
    }

    @Test
    fun `clampLocationTimeoutSeconds falls back to 10 and caps at 60`() {
        assertEquals(10, SystemToolsSupport.clampLocationTimeoutSeconds(0))
        assertEquals(10, SystemToolsSupport.clampLocationTimeoutSeconds(-5))
        assertEquals(3, SystemToolsSupport.clampLocationTimeoutSeconds(3))
        assertEquals(60, SystemToolsSupport.clampLocationTimeoutSeconds(61))
    }

    // --- 日历时间窗 ---

    @Test
    fun `calendarQueryRange starts at now and spans whole days`() {
        val now = millisAt(2026, 10, 27, 14, 30)
        val range = SystemToolsSupport.calendarQueryRange(now, 7)
        assertEquals(now, range.startMs)
        assertEquals(now + 7L * 24 * 60 * 60 * 1000, range.endMs)
    }

    @Test
    fun `calendarQueryRange uses default days for invalid input`() {
        val now = 1_000L
        val range = SystemToolsSupport.calendarQueryRange(now, 0)
        assertEquals(now, range.startMs)
        assertEquals(now + 7L * 24 * 60 * 60 * 1000, range.endMs)
    }

    // --- 通知文本 ---

    @Test
    fun `truncateNotificationText collapses whitespace and trims`() {
        assertEquals(
            "第一行 第二行 第三行",
            SystemToolsSupport.truncateNotificationText("  第一行\n\n  第二行 \t 第三行 ")
        )
    }

    @Test
    fun `truncateNotificationText maps null and blank to empty string`() {
        assertEquals("", SystemToolsSupport.truncateNotificationText(null))
        assertEquals("", SystemToolsSupport.truncateNotificationText("   \n "))
        assertEquals("", SystemToolsSupport.truncateNotificationText("abc", maxChars = 0))
    }

    @Test
    fun `truncateNotificationText appends ellipsis only when over the cap`() {
        assertEquals("abcde…", SystemToolsSupport.truncateNotificationText("abcdefgh", maxChars = 5))
        assertEquals("abcde", SystemToolsSupport.truncateNotificationText("abcde", maxChars = 5))
    }

    // --- 联系人 ---

    @Test
    fun `dedupeAndSortContacts drops duplicates and sorts by name`() {
        val raw = listOf(
            ContactEntry("张三", "138-0013-8000"),
            ContactEntry("张三", "13800138000"), // 归一后同号 → 与上一条重复
            ContactEntry("李四", "010-12345678"),
            ContactEntry(" ", "  "), // 全空丢弃
            ContactEntry("alice", "111"),
            ContactEntry("Alice", "222") // 名字忽略大小写相同、号码不同 → 保留两行
        )
        val hits = SystemToolsSupport.dedupeAndSortContacts(raw)
        assertEquals(4, hits.size)
        // 名字按 lowercase 的 UTF-16 码点序（不依赖 Collator）：latin 在前，中文按码点（张 0x5F20 < 李 0x674E）。
        // alice / Alice 的 lowercase 相同，故按号码升序：111 在 222 前。
        assertEquals("alice", hits[0].displayName)
        assertEquals("111", hits[0].number)
        assertEquals("Alice", hits[1].displayName)
        assertEquals("222", hits[1].number)
        assertEquals("张三", hits[2].displayName)
        assertEquals("138-0013-8000", hits[2].number)
        assertEquals("李四", hits[3].displayName)
    }

    @Test
    fun `dedupeAndSortContacts defaults to 10 rows and honours limit`() {
        val raw = (1..15).map { ContactEntry("name%02d".format(it), "1$it") }
        assertEquals(
            SystemToolsSupport.MAX_CONTACT_RESULTS,
            SystemToolsSupport.dedupeAndSortContacts(raw).size
        )
        assertEquals(3, SystemToolsSupport.dedupeAndSortContacts(raw, limit = 3).size)
        assertEquals(15, SystemToolsSupport.dedupeAndSortContacts(raw, limit = 0).size)
    }

    @Test
    fun `normalizeNumber keeps digits and a leading plus only`() {
        assertEquals("13800138000", SystemToolsSupport.normalizeNumber("138 0013-8000"))
        assertEquals("+8613800138000", SystemToolsSupport.normalizeNumber("+86 (138) 0013-8000"))
        assertEquals("", SystemToolsSupport.normalizeNumber("--"))
    }

    @Test
    fun `matchesContactQuery ignores case and surrounding blanks`() {
        assertTrue(SystemToolsSupport.matchesContactQuery("张三", "张"))
        assertTrue(SystemToolsSupport.matchesContactQuery("Alice", "ali"))
        assertTrue(SystemToolsSupport.matchesContactQuery("Alice", "  "))
        assertFalse(SystemToolsSupport.matchesContactQuery("Alice", "bob"))
    }

    // --- 定位格式化 ---

    @Test
    fun `formatCoordinate fixes decimals and maps non-finite to question mark`() {
        assertEquals("39.904200", SystemToolsSupport.formatCoordinate(39.9042))
        assertEquals("116.407", SystemToolsSupport.formatCoordinate(116.4074, decimals = 3))
        assertEquals("-0.5", SystemToolsSupport.formatCoordinate(-0.5, decimals = 1))
        assertEquals("?", SystemToolsSupport.formatCoordinate(Double.NaN))
        assertEquals("?", SystemToolsSupport.formatCoordinate(Double.POSITIVE_INFINITY))
    }

    @Test
    fun `formatAccuracy rounds to whole metres and rejects invalid input`() {
        assertEquals("20", SystemToolsSupport.formatAccuracy(20.4f))
        assertEquals("0", SystemToolsSupport.formatAccuracy(0f))
        assertEquals("?", SystemToolsSupport.formatAccuracy(Float.NaN))
        assertEquals("?", SystemToolsSupport.formatAccuracy(-1f))
    }

    @Test
    fun `formatTimestamp renders in the given zone`() {
        val t = millisAt(2026, 10, 27, 9, 5)
        assertEquals("2026-10-27 09:05", SystemToolsSupport.formatTimestamp(t, shanghai))
        // 同一毫秒在 UTC 下是当天 01:05
        assertEquals("2026-10-27 01:05", SystemToolsSupport.formatTimestamp(t, ZoneId.of("UTC")))
    }

    // --- 日历事件时间段 ---

    @Test
    fun `formatEventRange prints the date once for same-day events`() {
        val start = millisAt(2026, 10, 27, 9, 0)
        val end = millisAt(2026, 10, 27, 10, 30)
        assertEquals(
            "2026-10-27 09:00 ~ 10:30",
            SystemToolsSupport.formatEventRange(start, end, false, shanghai)
        )
    }

    @Test
    fun `formatEventRange prints both dates for cross-day events`() {
        val start = millisAt(2026, 10, 27, 23, 0)
        val end = millisAt(2026, 10, 28, 1, 0)
        assertEquals(
            "2026-10-27 23:00 ~ 2026-10-28 01:00",
            SystemToolsSupport.formatEventRange(start, end, false, shanghai)
        )
    }

    @Test
    fun `formatEventRange prints date only for all-day events`() {
        val start = millisAt(2026, 10, 27, 0, 0)
        val end = millisAt(2026, 10, 28, 0, 0)
        assertEquals(
            "2026-10-27 全天",
            SystemToolsSupport.formatEventRange(start, end, true, shanghai)
        )
    }
}
