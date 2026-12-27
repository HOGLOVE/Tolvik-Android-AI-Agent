package com.mobileagent.agent.tools

import com.mobileagent.data.workspace.InternalWorkspace
import com.mobileagent.data.workspace.Workspace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * delete_file 的参数级确认（1.24.1）。
 *
 * 背景：`Workspace.delete` 对目录是**递归**删除，而写盘快照只救得回单个文本文件
 * （`SnapshotRecorder` 对目录走 Unrestorable 分支，不落快照）。删错目录等于整棵子树没了、
 * 没有回滚入口，所以在工具层按「目标是目录」触发确认。
 *
 * 这里只测判定与文案两个纯函数——`DeleteFileTool` 本身要 WorkspaceProvider（构造需 Context），
 * JVM 单测起不来；判定逻辑抽成纯函数就是为了能在这里覆盖。
 */
class DeleteFileConfirmTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun workspaceWith(): Pair<Workspace, File> {
        val root = tmp.newFolder("ws")
        return InternalWorkspace(root) to root
    }

    @Test
    fun `目录目标需要确认`() {
        val (ws, root) = workspaceWith()
        File(root, "sub").mkdirs()

        assertTrue("目录必须触发确认（递归删除且不可回滚）", isDirectoryTarget(ws, "sub"))
    }

    @Test
    fun `空目录同样需要确认`() {
        val (ws, root) = workspaceWith()
        File(root, "empty").mkdirs()

        assertTrue("空目录也是递归删除，同样要确认", isDirectoryTarget(ws, "empty"))
    }

    @Test
    fun `文件目标不需要额外确认`() {
        val (ws, root) = workspaceWith()
        File(root, "a.txt").writeText("x")

        assertFalse("文件删除已有快照可回滚，不再额外确认", isDirectoryTarget(ws, "a.txt"))
    }

    @Test
    fun `不存在的路径不触发确认`() {
        val (ws, _) = workspaceWith()

        assertFalse("路径不存在时不该让用户白点一次确认", isDirectoryTarget(ws, "no-such-path"))
    }

    @Test
    fun `嵌套目录路径也能识别`() {
        val (ws, root) = workspaceWith()
        File(root, "a/b").mkdirs()

        assertTrue(isDirectoryTarget(ws, "a/b"))
        assertFalse("父目录不是目标本身", isDirectoryTarget(ws, "a/b/c"))
    }

    @Test
    fun `预览文案报出直接下级数量并说明不可回滚`() {
        val entries = listOf(
            entry("a.txt", isDir = false),
            entry("b.txt", isDir = false),
            entry("sub", isDir = true)
        )
        val text = describeDirectoryDelete("docs", entries)

        assertTrue("缺路径: $text", text.contains("docs"))
        assertTrue("缺文件计数: $text", text.contains("2 个文件"))
        assertTrue("缺子目录计数: $text", text.contains("1 个子目录"))
        assertTrue("必须说明不可回滚: $text", text.contains("无法回滚"))
    }

    @Test
    fun `空目录的预览文案写 0 个文件`() {
        val text = describeDirectoryDelete("empty", emptyList())

        assertTrue(text.contains("0 个文件"))
        assertTrue(text.contains("0 个子目录"))
    }

    @Test
    fun `真实目录的条目统计与预览一致`() {
        val (ws, root) = workspaceWith()
        File(root, "docs").mkdirs()
        File(root, "docs/a.txt").writeText("a")
        File(root, "docs/sub").mkdirs()

        val entries = ws.list("docs").getOrThrow()
        assertEquals(2, entries.size)
        val text = describeDirectoryDelete("docs", entries)

        assertTrue(text.contains("1 个文件"))
        assertTrue(text.contains("1 个子目录"))
    }

    private fun entry(name: String, isDir: Boolean) = Workspace.Entry(
        path = name,
        name = name,
        isDirectory = isDir,
        size = 0L
    )
}
