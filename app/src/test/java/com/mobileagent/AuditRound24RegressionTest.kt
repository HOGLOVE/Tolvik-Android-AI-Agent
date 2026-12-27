package com.mobileagent

import com.mobileagent.agent.InMemoryChatStore
import com.mobileagent.agent.plugin.js.JsRuntime
import com.mobileagent.agent.plugin.js.readKvOrQuarantine
import com.mobileagent.agent.tools.isPrivateAddress
import com.mobileagent.data.backup.BackupCodec
import com.mobileagent.data.backup.BackupPayload
import com.mobileagent.data.schedule.ScheduledTaskWorker
import com.mobileagent.data.workspace.InternalWorkspace
import com.mobileagent.model.MessageEntity
import com.mobileagent.util.PathGuard
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Round 21 (24-item full-codebase audit) regression tests. */
class AuditRound24RegressionTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun scheduledTaskWorker_refCountedMutexNotEvictedWhileWaiting() {
        val taskId = 987_654_321L
        val m1 = ScheduledTaskWorker.acquireMutex(taskId)
        val m2 = ScheduledTaskWorker.acquireMutex(taskId)
        assertSame(m1, m2)

        // First worker finishes and releases, second still holds a ref
        ScheduledTaskWorker.releaseMutex(taskId)
        ScheduledTaskWorker.removeMutex(taskId)

        // Third caller must still receive the exact same mutex instance
        val m3 = ScheduledTaskWorker.acquireMutex(taskId)
        assertSame(m1, m3)

        ScheduledTaskWorker.releaseMutex(taskId)
        ScheduledTaskWorker.releaseMutex(taskId)
        assertFalse(ScheduledTaskWorker.taskMutexes.containsKey(taskId))
    }

    @Test
    fun internalWorkspace_deleteUnlinksSymlinkWithoutDeletingTargetAndDeletesDanglingLink() {
        val root = folder.newFolder("ws_sym")
        val ws = InternalWorkspace(root, "ws")
        val targetFile = File(root, "real.txt").apply { writeText("keep me") }
        val linkPath = File(root, "link.txt").toPath()
        val danglingPath = File(root, "dangling.txt").toPath()

        Files.createSymbolicLink(linkPath, targetFile.toPath())
        Files.createSymbolicLink(danglingPath, File(root, "does-not-exist.txt").toPath())

        val resLink = ws.delete("link.txt")
        assertTrue("Expected symlink delete to succeed: $resLink", resLink.isSuccess)
        assertFalse(Files.exists(linkPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue("Target file must remain intact", targetFile.exists())
        assertEquals("keep me", targetFile.readText())

        val resDangling = ws.delete("dangling.txt")
        assertTrue("Expected dangling symlink delete to succeed: $resDangling", resDangling.isSuccess)
        assertFalse(Files.exists(danglingPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun pathGuard_resolveNoFollowLeafRejectsTraversalAndAbsolutePaths() {
        val root = folder.newFolder("pg_root")
        val guard = PathGuard(root)
        for (bad in listOf("", " ", "..", "a/..", "/etc/passwd", "a/../..")) {
            try {
                guard.resolveNoFollowLeaf(bad)
                fail("Expected SecurityException for '$bad'")
            } catch (_: SecurityException) {
                // expected
            }
        }
    }

    @Test
    fun backupCodec_streamRoundTripWorks() {
        val payload = BackupPayload(
            version = BackupCodec.BACKUP_VERSION,
            exportedAt = 123456L
        )
        val out = ByteArrayOutputStream()
        BackupCodec.encodeToStream(payload, out)
        val decoded = BackupCodec.decodeFromStream(ByteArrayInputStream(out.toByteArray()))
        assertNotNull(decoded)
        assertEquals(payload.version, decoded!!.version)
        assertEquals(payload.exportedAt, decoded.exportedAt)
    }

    @Test
    fun jsRuntime_evalBoundedQuarantinesHungScopeWithoutBlockingOtherScopes() {
        val badScope = Any()
        val goodScope = Any()
        val releaseHung = CountDownLatch(1)

        try {
            val first = JsRuntime.evalBounded(timeoutMs = 50L, scopeKey = badScope) {
                // Ignore interrupt until test releases latch
                while (true) {
                    val released = try {
                        releaseHung.await(50, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        false
                    }
                    if (released) break
                }
                "done"
            }
            assertTrue("Expected timeout, got $first", first is JsRuntime.EvalResult.Timeout)

            // Second call on same hung scope should fail fast (quarantined)
            val start = System.currentTimeMillis()
            val second = JsRuntime.evalBounded(timeoutMs = 2_000L, scopeKey = badScope) { "never" }
            val elapsed = System.currentTimeMillis() - start
            assertTrue("Expected quarantined timeout, got $second", second is JsRuntime.EvalResult.Timeout)
            assertTrue("Quarantined scope should fail fast, elapsed=${elapsed}ms", elapsed < 500L)

            // Another healthy scope must still execute normally
            val healthy = JsRuntime.evalBounded(timeoutMs = 1_000L, scopeKey = goodScope) { 42 }
            assertEquals(JsRuntime.EvalResult.Ok(42), healthy)
        } finally {
            releaseHung.countDown()
        }
    }

    @Test
    fun urlGuard_blocksSiitIpv4TranslatedPrivateAddresses() {
        val loopbackSiit = InetAddress.getByAddress(
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0,
                0xFF.toByte(), 0xFF.toByte(), 0, 0,
                127, 0, 0, 1
            )
        )
        val metadataSiit = InetAddress.getByAddress(
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0,
                0xFF.toByte(), 0xFF.toByte(), 0, 0,
                169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()
            )
        )
        assertTrue(isPrivateAddress(loopbackSiit))
        assertTrue(isPrivateAddress(metadataSiit))
    }

    @Test
    fun readKvOrQuarantine_doesNotQuarantineOnIoException() {
        val file = File(folder.newFolder("kv_io"), "kv.json").apply { writeText("""{"a":"1"}""") }
        var quarantined = false
        try {
            readKvOrQuarantine(
                file = file,
                decode = { throw IOException("transient io") },
                onCorrupt = { _, _ -> quarantined = true }
            )
            fail("Expected IOException to propagate")
        } catch (_: IOException) {
            // expected
        }
        assertFalse("Transient IOException must not quarantine kv.json", quarantined)
        assertTrue("Original kv.json must remain intact", file.exists())
    }

    @Test
    fun bySessionPageAfter_continuesEvenWhenCursorRowDeleted() = runTest {
        val store = InMemoryChatStore()
        for (i in 1L..4L) {
            store.messageDao.insert(
                MessageEntity(
                    id = 0, sessionId = 1L, role = "user", content = "m$i",
                    toolCallsJson = null, toolCallId = null, name = null, model = null,
                    status = "ok", createdAt = 1000L + i
                )
            )
        }
        val page1 = store.messageDao.bySessionPageAfter(1L, 0L, 0L, 2)
        assertEquals(listOf("m1", "m2"), page1.map { it.content })

        // Simulate cursor row having been deleted (non-existent id at timestamp 1002L)
        val missingCursorId = 999_999L
        assertTrue(store.messageDao.bySessionPage(1L, missingCursorId, 2).isEmpty())

        // Composite cursor (afterCreatedAt, afterId) still advances cleanly to m3, m4
        val page2 = store.messageDao.bySessionPageAfter(1L, 1002L, missingCursorId, 2)
        assertEquals(listOf("m3", "m4"), page2.map { it.content })
    }
}
