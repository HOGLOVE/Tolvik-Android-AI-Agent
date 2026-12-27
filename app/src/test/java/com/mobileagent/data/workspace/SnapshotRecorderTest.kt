package com.mobileagent.data.workspace

import com.mobileagent.model.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 写前快照的「旧内容三态」（1.23.13）：能读出 / 确实不存在 / 存在但无法如实保存。
 *
 * 旧实现把「读失败」和「不存在」压成同一个 null：覆盖一个超限文件后，回滚会把新写的文件当成
 * 「新建出来的」删掉；覆盖二进制文件则被有损解码成乱码，回滚时把乱码写回去。
 */
class SnapshotRecorderTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class Env(
        val root: File,
        val ws: InternalWorkspace,
        val snaps: WorkspaceSnapshots,
        val recorder: SnapshotRecorder
    )

    /** textLimit 压到 100 字节：不用真的写 8MiB 就能造出「超限文件」。 */
    private fun env(): Env {
        val root = folder.newFolder("ws")
        val ws = InternalWorkspace(root, "测试", 100L)
        val snaps = WorkspaceSnapshots(folder.newFolder("snaps"))
        return Env(root, ws, snaps, SnapshotRecorder(snaps))
    }

    private val note = SnapshotRecorder.UNRESTORABLE_NOTE

    @Test
    fun `新建文件落快照且before为空`() = runTest {
        val e = env()
        val result = e.recorder.recordWrite(e.ws, "a.txt", "write_file") {
            e.ws.write("a.txt", "hi").getOrThrow()
            ToolResult.ok("ok")
        }
        assertEquals("ok", result.text)
        val entries = e.snaps.list()
        assertEquals(1, entries.size)
        assertNull(entries[0].before)
        assertEquals("hi", entries[0].after)
    }

    @Test
    fun `覆盖普通文本记录前后内容`() = runTest {
        val e = env()
        File(e.root, "a.txt").writeText("old")
        e.recorder.recordWrite(e.ws, "a.txt", "write_file") {
            e.ws.write("a.txt", "new").getOrThrow()
            ToolResult.ok("ok")
        }
        val entry = e.snaps.list().single()
        assertEquals("old", entry.before)
        assertEquals("new", entry.after)
    }

    @Test
    fun `覆盖超限文本不落快照并提示不可回滚`() = runTest {
        val e = env()
        File(e.root, "big.txt").writeText("x".repeat(500))
        val result = e.recorder.recordWrite(e.ws, "big.txt", "write_file") {
            e.ws.write("big.txt", "small").getOrThrow()
            ToolResult.ok("ok")
        }
        // 旧实现会记 before=null，回滚时把新写的文件当成「新建的」删掉
        assertTrue(e.snaps.list().isEmpty())
        assertEquals("ok$note", result.text)
        assertEquals("small", File(e.root, "big.txt").readText())
    }

    @Test
    fun `覆盖非UTF8二进制不落快照`() = runTest {
        val e = env()
        File(e.root, "b.bin").writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0x80.toByte()))
        val result = e.recorder.recordWrite(e.ws, "b.bin", "write_file") {
            e.ws.write("b.bin", "text").getOrThrow()
            ToolResult.ok("ok")
        }
        // 旧实现：读成带替换字符的乱码当作 before，回滚时把乱码写回去
        assertTrue(e.snaps.list().isEmpty())
        assertTrue(result.text.endsWith(note))
    }

    @Test
    fun `合法UTF8文本里恰好含替换字符时仍可快照`() = runTest {
        val e = env()
        File(e.root, "u.txt").writeText("a\uFFFDb")
        e.recorder.recordWrite(e.ws, "u.txt", "write_file") {
            e.ws.write("u.txt", "c").getOrThrow()
            ToolResult.ok("ok")
        }
        assertEquals("a\uFFFDb", e.snaps.list().single().before)
    }

    @Test
    fun `删除超限文件不落快照并提示不可回滚`() = runTest {
        val e = env()
        File(e.root, "big.bin").writeText("x".repeat(500))
        val result = e.recorder.recordWrite(e.ws, "big.bin", "delete_file") {
            e.ws.delete("big.bin").getOrThrow()
            ToolResult.ok("已删除")
        }
        assertTrue(e.snaps.list().isEmpty())
        assertEquals("已删除$note", result.text)
        assertFalse(File(e.root, "big.bin").exists())
    }

    @Test
    fun `删除目录同样不落快照并提示`() = runTest {
        // PRoot 构建容器里 JVM 删不了目录（见 LocalWorkspacesTest），不支持时跳过
        val probe = folder.newFolder("probe")
        assumeTrue(runCatching { java.nio.file.Files.delete(probe.toPath()) }.isSuccess && !probe.exists())
        val e = env()
        File(e.root, "d").mkdirs()
        File(e.root, "d/f.txt").writeText("x")
        val result = e.recorder.recordWrite(e.ws, "d", "delete_file") {
            e.ws.delete("d").getOrThrow()
            ToolResult.ok("已删除")
        }
        assertTrue(e.snaps.list().isEmpty())
        assertTrue(result.text.endsWith(note))
    }

    @Test
    fun `写失败不落快照也不追加提示`() = runTest {
        val e = env()
        File(e.root, "big.txt").writeText("x".repeat(500))
        val result = e.recorder.recordWrite(e.ws, "big.txt", "write_file") { ToolResult.error("失败") }
        assertTrue(e.snaps.list().isEmpty())
        assertEquals("失败", result.text)
    }

    @Test
    fun `带点号前缀的新建路径仍判为不存在而落快照`() = runTest {
        val e = env()
        File(e.root, "sub").mkdirs()
        e.recorder.recordWrite(e.ws, "./sub/n.txt", "write_file") {
            e.ws.write("./sub/n.txt", "x").getOrThrow()
            ToolResult.ok("ok")
        }
        val entry = e.snaps.list().single()
        assertNull(entry.before)
        assertEquals("x", entry.after)
    }

    @Test
    fun `回滚新建文件仍是删除该文件`() = runTest {
        val e = env()
        e.recorder.recordWrite(e.ws, "a.txt", "write_file") {
            e.ws.write("a.txt", "hi").getOrThrow()
            ToolResult.ok("ok")
        }
        val entry = e.snaps.list().single()
        assertTrue(e.recorder.rollback(e.ws, entry).isSuccess)
        assertFalse(File(e.root, "a.txt").exists())
    }
}
