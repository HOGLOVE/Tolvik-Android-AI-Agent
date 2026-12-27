package com.mobileagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Date

class CrashHistoryTest {

    @Test fun `history name is crash plus timestamp and never the main file name`() {
        assertEquals("crash-2026-03-02-10-30-05.txt", crashHistoryName("2026-03-02-10-30-05"))
        assertTrue(
            Regex("""\d{4}-\d{2}-\d{2}-\d{2}-\d{2}-\d{2}""").matches(crashHistoryStamp(Date(0)))
        )
        assertTrue(crashHistoryName(crashHistoryStamp()).endsWith(".txt"))
    }

    @Test fun `pruneCrashHistory keeps the newest N and leaves main crash files alone`() {
        val dir = Files.createTempDirectory("crash-history-test").toFile()
        try {
            File(dir, "crash.txt").writeText("main")
            File(dir, "crash-mobileagent.txt").writeText("main2")
            listOf(
                "2026-03-01-00-00-01",
                "2026-03-01-00-00-02",
                "2026-03-01-00-00-03",
                "2026-03-01-00-00-04"
            ).forEach { stamp -> File(dir, "crash-$stamp.txt").writeText(stamp) }

            assertEquals(2, pruneCrashHistory(dir, keep = 2))

            assertTrue(File(dir, "crash.txt").isFile)
            assertTrue(File(dir, "crash-mobileagent.txt").isFile)
            assertTrue(File(dir, "crash-2026-03-01-00-00-04.txt").isFile)
            assertTrue(File(dir, "crash-2026-03-01-00-00-03.txt").isFile)
            assertFalse(File(dir, "crash-2026-03-01-00-00-02.txt").exists())
            assertFalse(File(dir, "crash-2026-03-01-00-00-01.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `pruneCrashHistory tolerates missing dir and empty dir`() {
        assertEquals(0, pruneCrashHistory(File("/definitely-not-a-dir-xyz")))
        val dir = Files.createTempDirectory("crash-empty-test").toFile()
        try {
            assertEquals(0, pruneCrashHistory(dir))
        } finally {
            dir.deleteRecursively()
        }
    }
}
