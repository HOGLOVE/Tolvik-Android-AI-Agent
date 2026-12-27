package com.mobileagent.data.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class LocalWorkspacesTest {

    @get:Rule
    val folder = TemporaryFolder()

    // ---- validateLocalWorkspaceName ----

    @Test
    fun `trims surrounding spaces`() {
        val name = validateLocalWorkspaceName("  Tolvik 源码  ", emptyList()).getOrThrow()
        assertEquals("Tolvik 源码", name)
    }

    @Test
    fun `rejects blank and whitespace only`() {
        assertTrue(validateLocalWorkspaceName("", emptyList()).isFailure)
        assertTrue(validateLocalWorkspaceName("   ", emptyList()).isFailure)
    }

    @Test
    fun `accepts name at length limit`() {
        val name = "a".repeat(LOCAL_WORKSPACE_NAME_MAX_LENGTH)
        assertEquals(name, validateLocalWorkspaceName(name, emptyList()).getOrThrow())
    }

    @Test
    fun `rejects name over length limit`() {
        val name = "a".repeat(LOCAL_WORKSPACE_NAME_MAX_LENGTH + 1)
        assertTrue(validateLocalWorkspaceName(name, emptyList()).isFailure)
    }

    @Test
    fun `rejects slashes`() {
        assertTrue(validateLocalWorkspaceName("a/b", emptyList()).isFailure)
        assertTrue(validateLocalWorkspaceName("a\\b", emptyList()).isFailure)
    }

    @Test
    fun `rejects parent references and lone dot`() {
        assertTrue(validateLocalWorkspaceName("..", emptyList()).isFailure)
        assertTrue(validateLocalWorkspaceName(".", emptyList()).isFailure)
        assertTrue(validateLocalWorkspaceName("a..b", emptyList()).isFailure)
        assertTrue(validateLocalWorkspaceName("../x", emptyList()).isFailure)
    }

    @Test
    fun `rejects absolute path forms`() {
        assertTrue(validateLocalWorkspaceName("/sdcard", emptyList()).isFailure)
        assertTrue(validateLocalWorkspaceName("C:data", emptyList()).isFailure)
        assertTrue(validateLocalWorkspaceName("\\\\server\\share", emptyList()).isFailure)
    }

    @Test
    fun `rejects control characters`() {
        assertTrue(validateLocalWorkspaceName("a\u0000b", emptyList()).isFailure)
        assertTrue(validateLocalWorkspaceName("a\nb", emptyList()).isFailure)
        assertTrue(validateLocalWorkspaceName("a\u007Fb", emptyList()).isFailure)
    }

    @Test
    fun `rejects duplicate name ignoring case`() {
        assertTrue(validateLocalWorkspaceName("notes", listOf("Notes")).isFailure)
        assertTrue(validateLocalWorkspaceName(" NOTES ", listOf("notes")).isFailure)
    }

    @Test
    fun `accepts unique name`() {
        val name = validateLocalWorkspaceName("Alpha", listOf("Beta", "Gamma")).getOrThrow()
        assertEquals("Alpha", name)
    }

    // ---- id / dirName ----

    @Test
    fun `derives deterministic id from given uuid`() {
        assertEquals("w1234567890", generateLocalWorkspaceId(UUID(0x1234567890abcdefL, 0L)))
    }

    @Test
    fun `ids differ for different uuids`() {
        assertTrue(
            generateLocalWorkspaceId(UUID(0x1234567890abcdefL, 0L)) !=
                generateLocalWorkspaceId(UUID(0L, 0L))
        )
    }

    @Test
    fun `derives stable dir name from id`() {
        assertEquals("ws_w1234567890", localWorkspaceDirName("w1234567890"))
    }

    @Test
    fun `unique dir name appends suffix when taken`() {
        assertEquals("ws_a", uniqueLocalDirName("ws_a", emptyList()))
        assertEquals("ws_a-2", uniqueLocalDirName("ws_a", listOf("ws_a")))
        assertEquals("ws_a-3", uniqueLocalDirName("ws_a", listOf("ws_a", "ws_a-2")))
    }

    // ---- localDirUnder ----

    @Test
    fun `resolves direct child under root`() {
        val root = folder.newFolder("workspaces")
        val dir = localDirUnder(root, "ws_demo")
        assertEquals(File(root, "ws_demo").canonicalPath, dir.canonicalPath)
    }

    @Test
    fun `rejects parent traversal`() {
        val root = folder.newFolder("workspaces")
        assertThrows(IllegalArgumentException::class.java) { localDirUnder(root, "../evil") }
        assertThrows(IllegalArgumentException::class.java) { localDirUnder(root, "a/../..") }
    }

    @Test
    fun `rejects nested blank and root itself`() {
        val root = folder.newFolder("workspaces")
        assertThrows(IllegalArgumentException::class.java) { localDirUnder(root, "a/b") }
        assertThrows(IllegalArgumentException::class.java) { localDirUnder(root, "") }
        assertThrows(IllegalArgumentException::class.java) { localDirUnder(root, ".") }
    }

    @Test
    fun `absolute looking name stays inside root`() {
        val root = folder.newFolder("workspaces")
        val dir = localDirUnder(root, "/etc")
        assertTrue(dir.canonicalPath.startsWith(root.canonicalPath + File.separator))
    }

    @Test
    fun `rejects symlink pointing outside root`() {
        val root = folder.newFolder("workspaces")
        val outside = folder.newFolder("outside")
        val linked = runCatching {
            java.nio.file.Files.createSymbolicLink(
                File(root, "ws_link").toPath(),
                outside.toPath()
            )
        }.isSuccess
        if (!linked) return  // 文件系统不支持符号链接时跳过

        assertThrows(IllegalArgumentException::class.java) { localDirUnder(root, "ws_link") }
    }

    // ---- deleteLocalDirUnder ----

    /** PRoot 容器（本项目的构建容器）无法用 JVM 删除目录，真机无此限制；不支持时跳过删除断言。 */
    private fun dirDeleteSupported(root: File): Boolean {
        val probe = File(root, ".probe").apply { mkdir() }
        return probe.delete()
    }

    @Test
    fun `deletes child dir recursively`() {
        val root = folder.newFolder("workspaces")
        if (!dirDeleteSupported(root)) return
        val target = File(root, "ws_demo").apply { mkdirs() }
        File(target, "a/b.txt").apply {
            parentFile!!.mkdirs()
            writeText("x")
        }

        val result = deleteLocalDirUnder(root, "ws_demo")

        assertTrue(result.isSuccess)
        assertFalse(target.exists())
        assertTrue(root.exists())
    }

    @Test
    fun `missing dir counts as deleted`() {
        val root = folder.newFolder("workspaces")
        assertTrue(deleteLocalDirUnder(root, "ws_missing").isSuccess)
    }

    @Test
    fun `refuses to touch outside target`() {
        val root = folder.newFolder("workspaces")
        val outside = folder.newFolder("outside")

        val result = deleteLocalDirUnder(root, "../outside")

        assertTrue(result.isFailure)
        assertTrue(outside.exists())
    }

    // ---- orphanLocalDirNames / validateOrphanLocalDirName ----

    @Test
    fun `lists only unregistered ws_ dirs`() {
        val root = folder.newFolder("workspaces")
        File(root, "ws_keep").mkdirs()
        File(root, "ws_orphan").mkdirs()
        File(root, "other").mkdirs()
        File(root, "ws_file.txt").writeText("x")

        val orphans = orphanLocalDirNames(root, listOf("ws_keep"))

        assertEquals(listOf("ws_orphan"), orphans)
    }

    @Test
    fun `orphan list is empty when root missing`() {
        val root = File(folder.root, "no-such-workspaces")

        assertTrue(orphanLocalDirNames(root, emptyList()).isEmpty())
    }

    @Test
    fun `validateOrphanLocalDirName accepts unregistered ws_ dir`() {
        assertEquals("ws_orphan", validateOrphanLocalDirName("ws_orphan", listOf("ws_keep")).getOrThrow())
    }

    @Test
    fun `validateOrphanLocalDirName rejects registered dir`() {
        assertTrue(validateOrphanLocalDirName("ws_keep", listOf("ws_keep")).isFailure)
    }

    @Test
    fun `validateOrphanLocalDirName rejects non ws prefix and traversal`() {
        assertTrue(validateOrphanLocalDirName("other", emptyList()).isFailure)
        assertTrue(validateOrphanLocalDirName("../outside", emptyList()).isFailure)
        assertTrue(validateOrphanLocalDirName("ws_../x", emptyList()).isFailure)
        assertTrue(validateOrphanLocalDirName("", emptyList()).isFailure)
    }
}
