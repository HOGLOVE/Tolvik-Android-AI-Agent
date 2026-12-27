package com.mobileagent.ui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * [SnapshotSummary] 的纯函数测试：时间 / 大小 / 文件数 / 截断。
 *
 * 全部走 JVM，不碰 Android API——时区显式传入，断言不随构建机时区变化。
 */
class SnapshotSummaryTest {

    private val shanghai = TimeZone.getTimeZone("Asia/Shanghai")

    // ---- 时间 ----

    @Test
    fun `formatTime 按指定时区格式化`() {
        // 0L = 1970-01-01T00:00:00Z = 东八区 08:00
        assertEquals("01-01 08:00", SnapshotSummary.formatTime(0L, zone = shanghai))
        // -60s = UTC 1969-12-31 23:59 = 东八区 1970-01-01 07:59
        assertEquals("01-01 07:59", SnapshotSummary.formatTime(-60_000L, zone = shanghai))
    }

    @Test
    fun `formatRelativeTime 覆盖各时间档`() {
        val now = 10_000_000L
        assertEquals("刚刚", SnapshotSummary.formatRelativeTime(now - 30_000L, now, SummaryLang.ZH))
        assertEquals("just now", SnapshotSummary.formatRelativeTime(now - 30_000L, now, SummaryLang.EN))
        assertEquals("3分钟前", SnapshotSummary.formatRelativeTime(now - 3 * 60_000L, now, SummaryLang.ZH))
        assertEquals("3 min ago", SnapshotSummary.formatRelativeTime(now - 3 * 60_000L, now, SummaryLang.EN))
        assertEquals("2小时前", SnapshotSummary.formatRelativeTime(now - 2 * 3_600_000L, now, SummaryLang.ZH))
        assertEquals("5 d ago", SnapshotSummary.formatRelativeTime(now - 5 * 86_400_000L, now, SummaryLang.EN))
    }

    @Test
    fun `formatRelativeTime 超过一周退回绝对时间`() {
        val now = 30L * 86_400_000L
        val millis = 0L
        // 8 天前 → 绝对时间（东八区 1970-01-01 08:00）
        assertEquals("01-01 08:00", SnapshotSummary.formatRelativeTime(millis, now, SummaryLang.ZH, shanghai))
    }

    @Test
    fun `formatRelativeTime 未来时间不显示负数`() {
        val now = 1_000L
        val future = now + 5 * 60_000L
        val text = SnapshotSummary.formatRelativeTime(future, now, SummaryLang.ZH, shanghai)
        assertTrue("未来时间应退回绝对格式，实际=$text", text == SnapshotSummary.formatTime(future, zone = shanghai))
    }

    // ---- 大小 ----

    @Test
    fun `formatSize 边界与单位换算`() {
        assertEquals("—", SnapshotSummary.formatSize(-1L))
        assertEquals("0 B", SnapshotSummary.formatSize(0L))
        assertEquals("1023 B", SnapshotSummary.formatSize(1023L))
        assertEquals("1.0 KB", SnapshotSummary.formatSize(1024L))
        assertEquals("1.5 KB", SnapshotSummary.formatSize(1536L))
        assertEquals("1.0 MB", SnapshotSummary.formatSize(1024L * 1024))
        assertEquals("1.0 GB", SnapshotSummary.formatSize(1024L * 1024 * 1024))
        assertEquals("1.0 TB", SnapshotSummary.formatSize(1024L * 1024 * 1024 * 1024))
    }

    @Test
    fun `formatSize 小数点是点号不受系统语言影响`() {
        assertTrue(SnapshotSummary.formatSize(1536L).contains("1.5"))
    }

    @Test
    fun `contentBytes 与 sizeBytes 按 UTF-8 计字节`() {
        assertEquals(0L, SnapshotSummary.contentBytes(null))
        assertEquals(0L, SnapshotSummary.contentBytes(""))
        assertEquals(3L, SnapshotSummary.contentBytes("中"))
        assertEquals(4L, SnapshotSummary.contentBytes("中a"))
        // 优先取改动后；删除类记录（after 为 null）退回 before
        assertEquals(3L, SnapshotSummary.sizeBytes("旧内容", "中"))
        // "旧内容abc" = 3 个汉字 ×3 字节 + 3 个 ASCII = 12
        assertEquals(12L, SnapshotSummary.sizeBytes("旧内容abc", null))
        assertEquals(0L, SnapshotSummary.sizeBytes(null, null))
    }

    // ---- 文件数 / 变更类型 ----

    @Test
    fun `fileCountSummary 中英文与边界`() {
        assertEquals("0 个文件", SnapshotSummary.fileCountSummary(0, SummaryLang.ZH))
        assertEquals("1 个文件", SnapshotSummary.fileCountSummary(1, SummaryLang.ZH))
        assertEquals("3 个文件", SnapshotSummary.fileCountSummary(3, SummaryLang.ZH))
        assertEquals("0 files", SnapshotSummary.fileCountSummary(0, SummaryLang.EN))
        assertEquals("1 file", SnapshotSummary.fileCountSummary(1, SummaryLang.EN))
        assertEquals("3 files", SnapshotSummary.fileCountSummary(3, SummaryLang.EN))
        // 负数是脏数据，按 0 处理
        assertEquals("0 个文件", SnapshotSummary.fileCountSummary(-5, SummaryLang.ZH))
    }

    @Test
    fun `changeKind 四种分支`() {
        assertEquals(ChangeKind.CREATED, SnapshotSummary.changeKind(null, "x"))
        assertEquals(ChangeKind.DELETED, SnapshotSummary.changeKind("x", null))
        assertEquals(ChangeKind.MODIFIED, SnapshotSummary.changeKind("x", "y"))
        assertEquals(ChangeKind.UNCHANGED, SnapshotSummary.changeKind("x", "x"))
        assertEquals(ChangeKind.UNCHANGED, SnapshotSummary.changeKind(null, null))
    }

    @Test
    fun `summaryLine 拼接工具与变更类型`() {
        assertEquals(
            "write_file · 修改 a.md",
            SnapshotSummary.summaryLine("write_file", "a.md", "旧", "新", SummaryLang.ZH)
        )
        assertEquals(
            "edit_file · created a.md",
            SnapshotSummary.summaryLine("edit_file", "a.md", null, "新", SummaryLang.EN)
        )
        // 工具名缺失用 ? 占位，不出现「 · 修改」
        assertEquals(
            "? · 删除 a.md",
            SnapshotSummary.summaryLine("  ", "a.md", "旧", null, SummaryLang.ZH)
        )
    }

    // ---- 截断 ----

    @Test
    fun `truncateDetailLine 短行原样返回`() {
        assertEquals("docs/a.md", SnapshotSummary.truncateDetailLine("docs/a.md"))
        assertEquals("docs/a.md", SnapshotSummary.truncateDetailLine("  docs/a.md  "))
    }

    @Test
    fun `truncateDetailLine 恰好等于上限不截断`() {
        val line = "a".repeat(10)
        assertEquals(line, SnapshotSummary.truncateDetailLine(line, maxChars = 10))
    }

    @Test
    fun `truncateDetailLine 超长补省略号且总长不超上限`() {
        val line = "a".repeat(200)
        val result = SnapshotSummary.truncateDetailLine(line, maxChars = 20)
        assertEquals(20, result.length)
        assertTrue(result.endsWith("…"))
    }

    @Test
    fun `truncateDetailLine 换行压成空格`() {
        assertEquals("a b", SnapshotSummary.truncateDetailLine("a\nb"))
        assertEquals("a b", SnapshotSummary.truncateDetailLine("a\r\nb"))
    }

    @Test
    fun `truncateDetailLine 上限过小只给省略号`() {
        assertEquals("…", SnapshotSummary.truncateDetailLine("abcdef", maxChars = 1))
        assertEquals("…", SnapshotSummary.truncateDetailLine("abcdef", maxChars = 0))
    }

    @Test
    fun `detailLines 不超过上限时全部显示`() {
        val items = listOf("a", "b")
        val result = SnapshotSummary.detailLines(items)
        assertEquals(listOf("a", "b"), result.lines)
        assertEquals(0, result.hiddenCount)
    }

    @Test
    fun `detailLines 超过上限时截断并报剩余数量`() {
        val items = (1..25).map { "f$it.md" }
        val result = SnapshotSummary.detailLines(items, limit = 20)
        assertEquals(20, result.lines.size)
        assertEquals("f20.md", result.lines.last())
        assertEquals(5, result.hiddenCount)
    }

    @Test
    fun `detailLines 上限为零时全部隐藏`() {
        val result = SnapshotSummary.detailLines(listOf("a", "b"), limit = 0)
        assertEquals(emptyList<String>(), result.lines)
        assertEquals(2, result.hiddenCount)
    }

    @Test
    fun `diffPreview 去掉末尾空行并截断行数`() {
        val diff = (1..20).joinToString("\n") { "+line$it" } + "\n"
        val result = SnapshotSummary.diffPreview(diff, maxLines = 12)
        assertEquals(12, result.lines.size)
        assertEquals("+line1", result.lines.first())
        assertEquals(8, result.hiddenCount)
    }

    @Test
    fun `diffPreview 空 diff 返回空`() {
        assertEquals(DetailLines(emptyList(), 0), SnapshotSummary.diffPreview(""))
        assertEquals(DetailLines(emptyList(), 0), SnapshotSummary.diffPreview("\n\n"))
    }
}
