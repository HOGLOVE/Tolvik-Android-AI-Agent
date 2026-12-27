package com.mobileagent.util

import com.mobileagent.data.workspace.InternalWorkspace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * 递归删除不跟随符号链接（1.23.14）。
 *
 * 符号链接在个别平台/文件系统上建不了，建不了就跳过（assume），不算失败。
 */
class FileTreeTest {

    @get:Rule
    val folder = TemporaryFolder()

    /**
     * 本项目的构建容器（PRoot）里 JVM 的 File.delete() 删不了目录（走 musl remove()），真机无此限制。
     * 这里直接探测实现所用的原语 Files.delete：不支持就整类跳过，避免在这类容器里误报失败。
     */
    @Before
    fun requireDirectoryDelete() {
        val probe = folder.newFolder("probe")
        assumeTrue(runCatching { Files.delete(probe.toPath()) }.isSuccess && !probe.exists())
    }

    /** 在 [link] 处建一条指向 [target] 的符号链接；建不了返回 false。 */
    private fun symlink(link: File, target: File): Boolean = try {
        Files.createSymbolicLink(link.toPath(), target.toPath())
        true
    } catch (e: Exception) {
        false
    }

    /** 造一个「外部目录」：里面有一个不该被动到的文件。 */
    private fun outsideWithFile(): Pair<File, File> {
        val outside = folder.newFolder("outside")
        val victim = File(outside, "keep.txt").apply { writeText("别删我") }
        return outside to victim
    }

    @Test
    fun `普通目录树被整棵删掉`() {
        val root = folder.newFolder("tree")
        File(root, "a/b").mkdirs()
        File(root, "a/b/f.txt").writeText("x")
        File(root, "g.txt").writeText("y")

        assertTrue(deleteTreeNoFollow(root))
        assertFalse(root.exists())
    }

    @Test
    fun `目标不存在视为已删除`() {
        assertTrue(deleteTreeNoFollow(File(folder.root, "nope")))
    }

    @Test
    fun `目录里嵌套的符号链接只删链接而不穿透到外部`() {
        val (outside, victim) = outsideWithFile()
        val tree = folder.newFolder("tree")
        File(tree, "inner").mkdirs()
        File(tree, "inner/f.txt").writeText("x")
        assumeTrue(symlink(File(tree, "inner/link"), outside))

        assertTrue(deleteTreeNoFollow(tree))

        assertFalse(tree.exists())
        assertTrue("外部目录不能被穿透删除", outside.exists())
        assertEquals("别删我", victim.readText())
    }

    @Test
    fun `目标本身是符号链接时只删链接`() {
        val (outside, victim) = outsideWithFile()
        val link = File(folder.root, "toplink")
        assumeTrue(symlink(link, outside))

        assertTrue(deleteTreeNoFollow(link))

        assertFalse(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(victim.exists())
    }

    @Test
    fun `悬空符号链接也能删`() {
        val tree = folder.newFolder("tree")
        assumeTrue(symlink(File(tree, "dangling"), File(folder.root, "no-such-target")))

        assertTrue(deleteTreeNoFollow(tree))
        assertFalse(tree.exists())
    }

    @Test
    fun `工作区delete不会穿过目录内的符号链接删外部文件`() {
        val (outside, victim) = outsideWithFile()
        val root = folder.newFolder("ws")
        val ws = InternalWorkspace(root, "测试")
        File(root, "dir").mkdirs()
        File(root, "dir/own.txt").writeText("mine")
        assumeTrue(symlink(File(root, "dir/escape"), outside))

        assertTrue(ws.delete("dir").isSuccess)

        assertFalse(File(root, "dir").exists())
        assertTrue("工作区外的文件必须保留", victim.exists())
    }

    @Test
    fun `工作区delete能删掉悬空符号链接`() {
        val root = folder.newFolder("ws")
        val ws = InternalWorkspace(root, "测试")
        val link = File(root, "dangling")
        assumeTrue(symlink(link, File(folder.root, "no-such-target")))

        val result = ws.delete("dangling")

        assertTrue("悬空链接应能删除，实际: ${result.exceptionOrNull()}", result.isSuccess)
        assertFalse(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }
}
