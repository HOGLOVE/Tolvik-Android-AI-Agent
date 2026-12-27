package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate

class LogPathsTest {

    private fun tempRoot(): File = Files.createTempDirectory("logpaths-test").toFile()

    @Test fun `migrateLegacy moves old app log into error legacy file without losing content`() {
        val root = tempRoot()
        try {
            val old = File(root, LogPaths.LEGACY_FILE)
            old.writeText("03-01 09:00:00 [ERROR] old: boom\n")

            val target = LogPaths.migrateLegacy(root, LocalDate.of(2026, 3, 2))

            assertEquals(File(root, "error/system-legacy-2026-03-02.log"), target)
            assertFalse(old.exists())
            assertEquals("03-01 09:00:00 [ERROR] old: boom\n", target!!.readText())
            val meta = LogPaths.files(root, LogLevel.ERROR).single()
            assertTrue(meta.legacy)
            assertEquals("2026-03-02", meta.date)
            assertEquals(LogModule.SYSTEM, meta.module)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `migrateLegacy drops empty file and appends on collision`() {
        val root = tempRoot()
        try {
            File(root, LogPaths.LEGACY_FILE).writeText("")
            assertNull(LogPaths.migrateLegacy(root, LocalDate.of(2026, 3, 2)))
            assertFalse(File(root, LogPaths.LEGACY_FILE).exists())

            val target = LogPaths.file(root, LogLevel.ERROR, LogModule.SYSTEM, LocalDate.of(2026, 3, 2), legacy = true)
            target.writeText("a\n")
            File(root, LogPaths.LEGACY_FILE).writeText("b\n")
            LogPaths.migrateLegacy(root, LocalDate.of(2026, 3, 2))
            assertEquals("a\nb\n", target.readText())
            assertFalse(File(root, LogPaths.LEGACY_FILE).exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `prune deletes files beyond per-level retention`() {
        val root = tempRoot()
        try {
            val today = LocalDate.of(2026, 3, 10)
            LogPaths.file(root, LogLevel.ERROR, LogModule.AGENT, LocalDate.of(2026, 3, 2)).writeText("x")
            LogPaths.file(root, LogLevel.ERROR, LogModule.AGENT, LocalDate.of(2026, 3, 9)).writeText("x")
            LogPaths.file(root, LogLevel.INFO, LogModule.AGENT, LocalDate.of(2026, 3, 8)).writeText("x")
            LogPaths.file(root, LogLevel.INFO, LogModule.AGENT, LocalDate.of(2026, 3, 9)).writeText("x")
            LogPaths.file(root, LogLevel.TRACE, LogModule.TRACE, LocalDate.of(2026, 3, 8)).writeText("x")

            val deleted = LogPaths.prune(root, today, budgetBytes = Long.MAX_VALUE)

            assertEquals(2, deleted)
            val remaining = LogPaths.allFiles(root).map { it.file.name }.sorted()
            assertEquals(listOf("agent-2026-03-08.log", "agent-2026-03-09.log", "agent-2026-03-09.log"), remaining)
            assertEquals(1, LogPaths.files(root, LogLevel.ERROR).size)
            assertEquals(2, LogPaths.files(root, LogLevel.INFO).size)
            assertTrue(LogPaths.files(root, LogLevel.TRACE).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `prune trims oldest files until total budget is met`() {
        val root = tempRoot()
        try {
            val today = LocalDate.of(2026, 3, 10)
            val dates = listOf(LocalDate.of(2026, 3, 6), LocalDate.of(2026, 3, 7), LocalDate.of(2026, 3, 8), LocalDate.of(2026, 3, 9))
            dates.forEach { d ->
                LogPaths.file(root, LogLevel.ERROR, LogModule.AGENT, d).writeText("0123456789")
            }
            // 4 个文件各 10 字节，预算 20 字节 → 删掉最旧 2 个
            val deleted = LogPaths.prune(root, today, budgetBytes = 20)

            assertEquals(2, deleted)
            assertEquals(
                listOf("agent-2026-03-08.log", "agent-2026-03-09.log"),
                LogPaths.files(root, LogLevel.ERROR).map { it.file.name }.sorted()
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `unknown file names are ignored by scan`() {
        val root = tempRoot()
        try {
            val dir = File(root, "error").apply { mkdirs() }
            File(dir, "notes.txt").writeText("x")
            File(dir, "unknown-2026-03-02.log").writeText("x")
            File(dir, "Agent-2026-03-02.log").writeText("x")
            assertTrue(LogPaths.files(root, LogLevel.ERROR).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `gzipOldFiles compresses only files older than 24h`() {
        val root = tempRoot()
        try {
            val now = 1_800_000_000_000L
            val old = LogPaths.file(root, LogLevel.ERROR, LogModule.AGENT, LocalDate.of(2026, 3, 2))
            old.writeText("03-02 10:00:00 [ERROR] agent: boom\n")
            old.setLastModified(now - 25L * 3600_000L)
            val recent = LogPaths.file(root, LogLevel.INFO, LogModule.SYSTEM, LocalDate.of(2026, 3, 3))
            recent.writeText("03-03 10:00:00 [INFO] system: ok\n")
            recent.setLastModified(now - 1L * 3600_000L)

            val count = LogPaths.gzipOldFiles(root, nowMillis = now, enabled = true)

            assertEquals(1, count)
            assertFalse(old.exists())
            val gz = File(old.parentFile, old.name + ".gz")
            assertTrue(gz.isFile)
            assertEquals("03-02 10:00:00 [ERROR] agent: boom\n", readLogBytes(gz).decodeToString())
            assertTrue(recent.isFile)
            assertFalse(File(recent.parentFile, recent.name + ".gz").exists())
            val metas = LogPaths.files(root, LogLevel.ERROR)
            assertEquals(1, metas.size)
            assertTrue(metas.single().gz)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `gzipOldFiles is no-op when disabled and skips empty files`() {
        val root = tempRoot()
        try {
            val now = 1_800_000_000_000L
            val old = LogPaths.file(root, LogLevel.ERROR, LogModule.AGENT, LocalDate.of(2026, 3, 2))
            old.writeText("boom\n")
            old.setLastModified(now - 48L * 3600_000L)

            assertEquals(0, LogPaths.gzipOldFiles(root, nowMillis = now, enabled = false))
            assertTrue(old.isFile)

            val empty = LogPaths.file(root, LogLevel.ERROR, LogModule.SYSTEM, LocalDate.of(2026, 3, 1))
            empty.writeText("")
            empty.setLastModified(now - 48L * 3600_000L)
            assertEquals(1, LogPaths.gzipOldFiles(root, nowMillis = now, enabled = true))
            assertTrue(empty.isFile)
            assertFalse(File(empty.parentFile, empty.name + ".gz").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
