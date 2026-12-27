package com.mobileagent.data.workspace

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceSnapshotsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun newStore(): WorkspaceSnapshots =
        WorkspaceSnapshots(File(temp.root, "snapshots"))

    @Test
    fun `record 记录内容变化`() = runBlocking {
        val store = newStore()
        val entry = store.record("内置目录", "a.txt", "old", "new", "write_file")!!
        assertEquals("a.txt", entry.path)
        assertEquals("old", entry.before)
        assertEquals("new", entry.after)
        assertEquals(1, store.list().size)
    }

    @Test
    fun `内容未变不记录`() = runBlocking {
        val store = newStore()
        assertNull(store.record("内置目录", "a.txt", "same", "same", "write_file"))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `新建文件 before 为 null 也记录`() = runBlocking {
        val store = newStore()
        val entry = store.record("内置目录", "new.txt", null, "content", "write_file")!!
        assertNull(entry.before)
        assertEquals("content", entry.after)
    }

    @Test
    fun `删除文件 after 为 null 也记录`() = runBlocking {
        val store = newStore()
        val entry = store.record("内置目录", "gone.txt", "content", null, "delete_file")!!
        assertEquals("content", entry.before)
        assertNull(entry.after)
    }

    @Test
    fun `超出上限时丢最旧的`() = runBlocking {
        val store = newStore()
        repeat(WorkspaceSnapshots.MAX_ENTRIES + 3) { index ->
            store.record("内置目录", "f$index.txt", "old$index", "new$index", "write_file")
        }
        val list = store.list()
        assertEquals(WorkspaceSnapshots.MAX_ENTRIES, list.size)
        // 最旧的三条被挤掉，队首应是 f3
        assertEquals("f3.txt", list.first().path)
        assertEquals("f${WorkspaceSnapshots.MAX_ENTRIES + 2}.txt", list.last().path)
    }

    @Test
    fun `find 按 id 取条目 drop 后取不到`() = runBlocking {
        val store = newStore()
        val entry = store.record("内置目录", "a.txt", "old", "new", "write_file")!!
        assertEquals(entry.id, store.find(entry.id)?.id)
        store.drop(entry.id)
        assertNull(store.find(entry.id))
    }

    @Test
    fun `id 跨实例单调递增`() = runBlocking {
        val dir = File(temp.root, "snapshots")
        val first = WorkspaceSnapshots(dir).record("内置目录", "a.txt", "1", "2", "write_file")!!
        // 模拟进程重启：新建实例读回 seq.txt，不能从 0 重新开始
        val second = WorkspaceSnapshots(dir).record("内置目录", "b.txt", "1", "2", "write_file")!!
        assertTrue(second.id > first.id)
    }

    @Test
    fun `构造不碰磁盘`() {
        // 目录不存在也不该被创建：说明构造函数一次 IO 都没做
        val dir = File(temp.root, "never-touched")
        WorkspaceSnapshots(dir)
        assertFalse("构造时不应 mkdirs()", dir.exists())
    }

    @Test
    fun `并发 record 不产生重复 id`() = runBlocking {
        val dir = File(temp.root, "snapshots")
        val store = WorkspaceSnapshots(dir)
        val ids = (1..32).map { index ->
            async(Dispatchers.Default) {
                store.record("内置目录", "f$index.txt", "old", "new", "write_file")!!.id
            }
        }.awaitAll()
        assertEquals("并发分配不应撞 id", ids.size, ids.toSet().size)

        // 落盘值必须是最大值：否则重启后会用回已分配过的 id
        val second = WorkspaceSnapshots(dir)
            .record("内置目录", "after.txt", "1", "2", "write_file")!!
        assertTrue("重启后新 id 必须大于本进程分配过的全部 id", second.id > (ids.maxOrNull() ?: 0L))
    }

    @Test
    fun `两个新实例并发首访都继承已有 seq`() = runBlocking {
        // ensureLoaded 里的双重检查若失效，两个协程会各自把 seq 覆盖回文件里的旧值，
        // 表现为「新实例并发首访后 id 回退」。这里用两个新实例对同一目录并发首访来钉住它。
        val dir = File(temp.root, "snapshots")
        WorkspaceSnapshots(dir).record("内置目录", "seed.txt", "1", "2", "write_file")

        val first = WorkspaceSnapshots(dir)
        val second = WorkspaceSnapshots(dir)
        val a = async(Dispatchers.Default) {
            first.record("内置目录", "a.txt", "1", "2", "write_file")!!.id
        }
        val b = async(Dispatchers.Default) {
            second.record("内置目录", "b.txt", "1", "2", "write_file")!!.id
        }
        assertTrue("两个实例都应在已有 seq 之上继续分配", a.await() > 1L && b.await() > 1L)
    }

    @Test
    fun `clear 清空全部`() = runBlocking {
        val store = newStore()
        store.record("内置目录", "a.txt", "1", "2", "write_file")
        store.clear()
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `diff 反映改动内容`() {
        val entry = WorkspaceSnapshots.Entry(
            id = 1,
            workspaceName = "内置目录",
            path = "a.txt",
            before = "line1\nline2",
            after = "line1\nline3",
            toolName = "write_file",
            createdAt = 0
        )
        val diff = entry.diff()
        assertTrue(diff.contains("-line2"))
        assertTrue(diff.contains("+line3"))
    }

    @Test
    fun `seq 落盘为原子替换且不留临时文件`() = runBlocking {
        // 钉住落盘方式：若退回 `counterFile.writeText(...)`（先截断再写），另一个实例
        // 并发首访会读到空文件 → 兜底 0 → id 从 1 重开（见 `两个新实例并发首访都继承已有 seq`）。
        val dir = File(temp.root, "snapshots")
        val store = WorkspaceSnapshots(dir)
        val last = (1..5).map {
            store.record("内置目录", "f$it.txt", "1", "2", "write_file")!!.id
        }.max()

        val seqFile = File(dir, "seq.txt")
        assertEquals("seq.txt 必须恰好是最后分配的值", last.toString(), seqFile.readText().trim())
        val leftovers = dir.listFiles()?.filter { it.name.startsWith("seq") && it.name.endsWith(".tmp") } ?: emptyList()
        assertTrue("原子写不应残留临时文件，实际: ${leftovers.map { it.name }}", leftovers.isEmpty())
    }
}
