package com.mobileagent.data.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile

class WorkspaceCopyToTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun copyTo_allowsFileLargerThan16MbBinaryLimit() {
        val wsRoot = tempFolder.newFolder("ws")
        val ws = InternalWorkspace(wsRoot, "test")
        val video = File(wsRoot, "demo_18mb.mp4")
        val eighteenMb = 18L * 1024L * 1024L
        RandomAccessFile(video, "rw").use { raf ->
            raf.setLength(eighteenMb)
            raf.seek(0)
            raf.write(byteArrayOf(0x00, 0x00, 0x00, 0x18))
            raf.seek(eighteenMb - 4)
            raf.write(byteArrayOf(0x11, 0x22, 0x33, 0x44))
        }

        // readBytesCapped 仍严格保持 16MB 堆内存上限保护
        assertTrue(ws.readBytesCapped("demo_18mb.mp4", 32L * 1024L * 1024L).isFailure)

        // copyTo 流式复制不受 16MB 限制，18MB 原片应直接成功
        val out = File(tempFolder.newFolder("out"), "demo_18mb.mp4")
        val copied = ws.copyTo("demo_18mb.mp4", out).getOrThrow()
        assertEquals(eighteenMb, copied)
        assertEquals(eighteenMb, out.length())
    }

    @Test
    fun copyTo_rejectsOversizeAndDoesNotLeaveTarget() {
        val wsRoot = tempFolder.newFolder("ws_over")
        val ws = InternalWorkspace(wsRoot, "test")
        val big = File(wsRoot, "big.mp4").apply { writeBytes(ByteArray(4096) { 7 }) }
        assertTrue(big.exists())

        val out = File(tempFolder.newFolder("out_over"), "big.mp4")
        val result = ws.copyTo("big.mp4", out, maxBytes = 1024L)
        assertTrue(result.isFailure)
        assertFalse(out.exists())
    }

    @Test
    fun copyTo_blocksPathTraversal() {
        val wsRoot = tempFolder.newFolder("ws_guard")
        val secret = File(tempFolder.root, "secret.mp4").apply { writeText("secret") }
        assertTrue(secret.exists())
        val ws = InternalWorkspace(wsRoot, "test")

        val out = File(tempFolder.newFolder("out_guard"), "stolen.mp4")
        val result = ws.copyTo("../secret.mp4", out)
        assertTrue(result.isFailure)
        assertFalse(out.exists())
    }

    @Test
    fun copyStreamCapped_deletesPartialFileWhenStreamExceedsLimit() {
        val out = File(tempFolder.newFolder("out_stream"), "partial.bin")
        val input = ByteArrayInputStream(ByteArray(2048) { 1 })
        val failed = runCatching {
            copyStreamCapped(input, out, "partial.bin", limit = 512L)
        }
        assertTrue(failed.isFailure)
        assertFalse(out.exists())
    }
}
