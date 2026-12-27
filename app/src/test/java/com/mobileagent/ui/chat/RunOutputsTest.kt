package com.mobileagent.ui.chat

import com.mobileagent.model.ToolCallEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunOutputsTest {

    private fun call(name: String, path: String?, ok: Boolean = true, args: String? = null) = ToolCallEntity(
        messageId = 1,
        name = name,
        argsJson = args ?: if (path == null) "{}" else """{"path":"$path"}""",
        resultText = "",
        ok = ok,
        elapsedMs = 1,
        createdAt = 1
    )

    @Test
    fun `成功的写入与编辑都算产出`() {
        val files = RunOutputs.extract(
            listOf(call("write_file", "/w/a.kt"), call("edit_file", "/w/b.kt"))
        )
        assertEquals(listOf("/w/a.kt", "/w/b.kt"), files.map { it.path })
        assertTrue(files[0].written)
        assertFalse(files[1].written)
    }

    @Test
    fun `同一路径只出现一次且按首次出现排序`() {
        val files = RunOutputs.extract(
            listOf(
                call("edit_file", "/w/a.kt"),
                call("write_file", "/w/b.kt"),
                call("edit_file", "/w/b.kt"),
                call("write_file", "/w/a.kt")
            )
        )
        assertEquals(listOf("/w/a.kt", "/w/b.kt"), files.map { it.path })
        // 有过 write_file 就算「写入」
        assertTrue(files.all { it.written })
    }

    @Test
    fun `失败的调用与只读工具不算产出`() {
        val files = RunOutputs.extract(
            listOf(
                call("write_file", "/w/a.kt", ok = false),
                call("read_file", "/w/b.kt"),
                call("run_shell", null, args = """{"command":"ls"}""")
            )
        )
        assertTrue(files.isEmpty())
    }

    @Test
    fun `之后被删除的文件不再算产出`() {
        val files = RunOutputs.extract(
            listOf(call("write_file", "/w/tmp.txt"), call("write_file", "/w/keep.txt"), call("delete_file", "/w/tmp.txt"))
        )
        assertEquals(listOf("/w/keep.txt"), files.map { it.path })
    }

    @Test
    fun `参数缺失或不是合法 JSON 时跳过而不是抛异常`() {
        val files = RunOutputs.extract(
            listOf(
                call("write_file", null),
                call("write_file", null, args = "not json"),
                call("write_file", null, args = """{"path":""}"""),
                call("write_file", null, args = """{"path":123}""")
            )
        )
        assertTrue(files.isEmpty())
    }

    @Test
    fun `长文件清单按批次渐进展开且不超过总数`() {
        assertEquals(25, RunOutputs.nextVisibleCount(1_000, RunOutputs.MAX_SHOWN))
        assertEquals(45, RunOutputs.nextVisibleCount(1_000, 25))
        assertEquals(1_000, RunOutputs.nextVisibleCount(1_000, 990))
        assertEquals(0, RunOutputs.nextVisibleCount(0, 5))
        assertEquals(0, RunOutputs.nextVisibleCount(-10, -5))
    }

    @Test
    fun `文件名与目录从路径拆出`() {
        val file = OutputFile("/workspace/src/Main.kt", written = true)
        assertEquals("Main.kt", file.name)
        assertEquals("/workspace/src", file.dir)

        val bare = OutputFile("notes.md", written = false)
        assertEquals("notes.md", bare.name)
        assertEquals("", bare.dir)
    }
}
