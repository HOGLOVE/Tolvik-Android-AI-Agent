package com.mobileagent.agent

import com.mobileagent.util.PathGuard
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PathGuardTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun guard(): PathGuard {
        val root = File(folder.newFolder("workspace"), "nested")
        root.mkdirs()
        return PathGuard(root)
    }

    @Test
    fun `resolves relative path inside root`() {
        val guard = guard()
        val resolved = guard.resolve("docs/note.txt")
        assertTrue(resolved.isFile || !resolved.exists())
        assertTrue(resolved.path.endsWith("docs/note.txt"))
    }

    @Test
    fun `rejects parent traversal`() {
        assertThrows(SecurityException::class.java) { guard().resolve("../outside.txt") }
    }

    @Test
    fun `rejects deep traversal`() {
        assertThrows(SecurityException::class.java) { guard().resolve("a/../../outside.txt") }
    }

    @Test
    fun `rejects absolute path outside root`() {
        assertThrows(SecurityException::class.java) { guard().resolve("/etc/passwd") }
    }

    @Test
    fun `rejects null byte`() {
        assertThrows(SecurityException::class.java) { guard().resolve("a\u0000b.txt") }
    }

    @Test
    fun `rejects empty path`() {
        assertThrows(SecurityException::class.java) { guard().resolve("   ") }
    }

    @Test
    fun `allows path that merely shares root prefix`() {
        val root = File(folder.newFolder("ws"), "root")
        root.mkdirs()
        val sibling = File(root.parentFile, "root-sibling")
        sibling.mkdirs()

        val guard = PathGuard(root)
        assertThrows(SecurityException::class.java) { guard.resolve("../root-sibling/x.txt") }
    }
}
