package com.mobileagent.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate

class LogEntryDeleteTest {

    private lateinit var root: File

    @Before fun setUp() {
        root = Files.createTempDirectory("applog-test").toFile()
        AppLog.setRootForTest(root)
    }

    @After fun tearDown() {
        AppLog.clear()
        root.deleteRecursively()
    }

    private fun messages(entries: List<LogEntry>): List<String> =
        entries.map { it.message.lineSequence().first() }

    @Test fun `error and info land in separate level dirs with module prefix`() {
        AppLog.error("agent", "boom")
        AppLog.info("runner", "ok")
        AppLog.error("agent", "boom2", IllegalStateException("bad"))

        // entries() 会先排空写队列；先读再查文件，避免与异步入队抢跑
        val all = AppLog.entries()
        val today = LocalDate.now().toString()
        val tree = root.walkTopDown().drop(1).joinToString { it.path.removePrefix(root.path) }
        assertTrue("error missing: $tree", File(root, "error/agent-$today.log").isFile)
        assertTrue("info missing: $tree", File(root, "info/system-$today.log").isFile)
        assertEquals(3, all.size)
        val errors = AppLog.entries(level = LogLevel.ERROR)
        assertEquals(2, errors.size)
        assertTrue(errors.all { it.level == "ERROR" && it.module == "agent" })
        assertTrue(errors.any { it.message.contains("IllegalStateException: bad") })
        assertTrue(errors.any { it.message.contains("\tat ") })
    }

    @Test fun `trace is separated and never mixed into default entries`() {
        AppLog.error("agent", "boom")
        AppLog.trace("trace", "req-1")

        val default = AppLog.entries()
        assertEquals(1, default.size)
        assertEquals("boom", default[0].message)

        val traces = AppLog.entries(level = LogLevel.TRACE)
        assertEquals(1, traces.size)
        assertEquals("req-1", traces[0].message)
        assertEquals("trace", traces[0].module)
    }

    @Test fun `deleteEntry removes only the selected entry and shifts nothing else`() {
        AppLog.error("agent", "first")
        AppLog.error("agent", "second")
        AppLog.error("agent", "third")

        val before = AppLog.entries(level = LogLevel.ERROR)
        assertEquals(3, before.size)
        val target = before.first { it.message == "second" }
        assertTrue(AppLog.deleteEntry(target))

        val after = AppLog.entries(level = LogLevel.ERROR)
        assertEquals(listOf("third", "first"), messages(after))
        val file = File(root, "error/agent-${LocalDate.now()}.log")
        assertEquals(2, file.readLines().size)
        // 被删条目之后的偏移已变化：旧条目对象不能再被用来删第二条
        val stale = before.first { it.message == "third" }
        assertFalse(AppLog.deleteEntry(stale))
    }

    @Test fun `deleteEntry refuses when content at offset changed`() {
        AppLog.error("agent", "only")
        val entry = AppLog.entries(level = LogLevel.ERROR).single()
        val file = entry.file

        assertFalse(AppLog.deleteEntry(entry.copy(level = "INFO")))
        assertFalse(AppLog.deleteEntry(entry.copy(tag = "other")))
        assertFalse(AppLog.deleteEntry(entry.copy(start = entry.start + 1)))
        assertTrue(file.readText().contains("only"))

        assertTrue(AppLog.deleteEntry(entry))
        assertEquals("", file.readText())
    }

    @Test fun `clear removes every level dir file`() {
        AppLog.error("agent", "boom")
        AppLog.info("runner", "ok")
        AppLog.trace("trace", "req-1")
        assertTrue(AppLog.entries(level = LogLevel.TRACE).isNotEmpty())

        AppLog.clear()
        assertTrue(AppLog.entries().isEmpty())
        assertTrue(AppLog.entries(level = LogLevel.TRACE).isEmpty())
        assertEquals("", AppLog.read())
    }

    @Test fun `read returns today tail including migrated legacy content`() {
        val legacy = File(root, LogPaths.LEGACY_FILE)
        legacy.writeText("03-02 10:00:01 [ERROR] old: legacy line\n")
        LogPaths.migrateLegacy(root, LocalDate.now())
        AppLog.info("runner", "today line")

        val text = AppLog.read()
        // legacy 文件名日期 = 迁移当天，所以会出现在今天的 read 里
        assertTrue(text.contains("legacy line"))
        assertTrue(text.contains("today line"))
    }

    @Test fun `entries and read decompress gz archives and deleteEntry rejects them`() {
        val today = LocalDate.now()
        val gzDir = File(root, LogLevel.ERROR.dir).apply { mkdirs() }
        val gz = File(gzDir, "agent-$today.log.gz")
        val content = "03-02 10:00:00 [ERROR] agent: archived boom\n"
        java.util.zip.GZIPOutputStream(gz.outputStream()).use { it.write(content.toByteArray()) }

        val entries = AppLog.entries(level = LogLevel.ERROR)
        assertEquals(1, entries.size)
        assertEquals("archived boom", entries[0].message)
        assertTrue(AppLog.read().contains("archived boom"))
        assertFalse(AppLog.deleteEntry(entries[0]))
        assertTrue(gz.isFile)
        assertEquals(content, readLogBytes(gz).decodeToString())
    }

    @Test fun `prune gzips old logs only when gzipArchiveEnabled is on`() {
        // 日期用「昨天」：仍在 ERROR 7 天保留期内，只由 mtime 触发归档
        val old = LogPaths.file(root, LogLevel.ERROR, LogModule.AGENT, LocalDate.now().minusDays(1))
        old.writeText("03-02 10:00:00 [ERROR] agent: old\n")
        old.setLastModified(System.currentTimeMillis() - 48L * 3600_000L)

        AppLog.gzipArchiveEnabled = false
        AppLog.prune()
        assertTrue(old.isFile)

        AppLog.gzipArchiveEnabled = true
        try {
            AppLog.prune()
            assertFalse(old.isFile)
            assertTrue(File(old.parentFile, old.name + ".gz").isFile)
        } finally {
            AppLog.gzipArchiveEnabled = false
        }
    }

    @Test fun `errorBlocking writes synchronously`() {
        AppLog.errorBlocking("crash", "Authorization: Bearer abc.def-123")

        val file = File(root, "error/system-${LocalDate.now()}.log")
        assertNotNull(file.takeIf { it.isFile })
        val text = file.readText()
        assertTrue(text.contains("Bearer ***"))
        assertFalse(text.contains("abc.def-123"))
    }
}
