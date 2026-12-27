package com.mobileagent.ui.chat

import com.mobileagent.model.ToolCallEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StepGroupingTest {

    private fun call(name: String, ok: Boolean = true, elapsed: Long = 10L) = ToolCallEntity(
        messageId = 1,
        name = name,
        argsJson = "{}",
        resultText = "",
        ok = ok,
        elapsedMs = elapsed,
        createdAt = 1
    )

    private val labels = GroupLabels(
        read = "读取了 %1\$d 个文件",
        write = "写入了 %1\$d 个文件",
        edit = "编辑了 %1\$d 处",
        list = "查看了 %1\$d 个目录",
        search = "搜索了 %1\$d 次",
        shell = "运行了 %1\$d 条命令",
        web = "请求了 %1\$d 个网址"
    )

    @Test
    fun `相邻同类成功调用合并成一组`() {
        val groups = StepGrouping.group(
            listOf(call("read_file"), call("read_file"), call("read_file", elapsed = 5L))
        )
        assertEquals(1, groups.size)
        assertTrue(groups[0].isMerged)
        assertEquals("read", groups[0].kind)
        assertEquals(listOf(0, 1, 2), groups[0].items.map { it.index })
        assertEquals(25L, groups[0].elapsedMs)
    }

    @Test
    fun `中间隔了别的类型就断开并保持顺序`() {
        val groups = StepGrouping.group(
            listOf(call("read_file"), call("run_shell"), call("read_file"))
        )
        assertEquals(listOf("read", "shell", "read"), groups.map { it.kind })
        assertTrue(groups.none { it.isMerged })
    }

    @Test
    fun `失败的调用永远单独成行`() {
        val groups = StepGrouping.group(
            listOf(call("run_shell"), call("run_shell", ok = false), call("run_shell"), call("run_shell"))
        )
        // 成功的 1 条 | 失败的 1 条 | 后面两条成功的合并
        assertEquals(3, groups.size)
        assertFalse(groups[0].isMerged)
        assertFalse(groups[1].isMerged)
        assertFalse(groups[1].items.single().value.ok)
        assertTrue(groups[2].isMerged)
        assertEquals(listOf(2, 3), groups[2].items.map { it.index })
    }

    @Test
    fun `删除建目录子代理与未知工具不合并`() {
        val groups = StepGrouping.group(
            listOf(
                call("delete_file"), call("delete_file"),
                call("create_dir"), call("create_dir"),
                call("spawn_agent"), call("spawn_agent"),
                call("some_unknown_tool"), call("some_unknown_tool")
            )
        )
        assertEquals(8, groups.size)
        assertTrue(groups.none { it.isMerged })
    }

    @Test
    fun `大量连续步骤合并后仍保留数量与原始索引`() {
        val calls = List(2_000) { call("read_file", elapsed = 2L) }
        val groups = StepGrouping.group(calls)

        assertEquals(1, groups.size)
        assertEquals(2_000, groups.single().items.size)
        assertEquals((0 until 2_000).toList(), groups.single().items.map { it.index })
        assertEquals(4_000L, groups.single().elapsedMs)
    }

    @Test
    fun `大批量步骤中的失败项仍独立且不打乱顺序`() {
        val calls = List(120) { index ->
            call("run_shell", ok = index != 60)
        }
        val groups = StepGrouping.group(calls)

        assertEquals(3, groups.size)
        assertEquals(60, groups[0].items.size)
        assertEquals(60, groups[1].items.single().index)
        assertFalse(groups[1].items.single().value.ok)
        assertEquals(61, groups[2].items.first().index)
        assertEquals(119, groups[2].items.last().index)
    }

    @Test
    fun `空列表得到空分组`() {
        assertTrue(StepGrouping.group(emptyList()).isEmpty())
    }

    @Test
    fun `合并行标题按类型取模板`() {
        assertEquals("读取了 5 个文件", StepGrouping.title("read", 5, labels))
        assertEquals("写入了 2 个文件", StepGrouping.title("file", 2, labels))
        assertEquals("编辑了 3 处", StepGrouping.title("edit", 3, labels))
        assertEquals("运行了 4 条命令", StepGrouping.title("shell", 4, labels))
        assertEquals("请求了 2 个网址", StepGrouping.title("web", 2, labels))
        assertNull(StepGrouping.title("other", 2, labels))
        assertNull(StepGrouping.title("delete", 2, labels))
    }

    @Test
    fun `阶段汇总标题按首次出现的顺序`() {
        val summary = StepGrouping.summary(
            listOf(
                call("read_file"), call("run_shell"), call("read_file"),
                call("read_file"), call("run_shell")
            ),
            labels
        )
        assertEquals("读取了 3 个文件 · 运行了 2 条命令", summary)
    }

    @Test
    fun `阶段汇总最多列三类并补省略`() {
        val summary = StepGrouping.summary(
            listOf(call("read_file"), call("run_shell"), call("search"), call("http_fetch")),
            labels
        )
        assertEquals("读取了 1 个文件 · 运行了 1 条命令 · 搜索了 1 次 …", summary)
    }

    @Test
    fun `没有可汇总的调用时返回 null`() {
        assertNull(StepGrouping.summary(listOf(call("spawn_agent"), call("delete_file")), labels))
        assertNull(StepGrouping.summary(emptyList(), labels))
    }
    @Test
    fun `五十次工具调用中失败项独立且前后成功调用顺序稳定`() {
        val calls = List(50) { index -> call("read_file", ok = index != 25, elapsed = index.toLong()) }
        val groups = StepGrouping.group(calls)

        assertEquals(3, groups.size)
        assertTrue(groups[0].isMerged)
        assertEquals((0 until 25).toList(), groups[0].items.map { it.index })
        assertFalse(groups[1].isMerged)
        assertEquals(25, groups[1].items.single().index)
        assertFalse(groups[1].items.single().value.ok)
        assertTrue(groups[2].isMerged)
        assertEquals((26 until 50).toList(), groups[2].items.map { it.index })
    }

}
