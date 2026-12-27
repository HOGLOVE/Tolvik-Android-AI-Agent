package com.mobileagent.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 路径守门：解压/安装插件时唯一防越界的一层，必须挡住常见的绕过写法。 */
class PathGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `同名前缀的兄弟目录不算在内`() {
        val root = tmp.newFolder("plugin")
        val sibling = tmp.newFolder("plugin-evil")
        assertTrue(isPathInside(root, File(root, "a.txt")))
        assertTrue(isPathInside(root, root))
        assertFalse(isPathInside(root, File(sibling, "a.txt")))
    }

    @Test
    fun `条目名越界返回 null`() {
        val root = tmp.newFolder("dest")
        assertNull(resolveInside(root, "../escaped.txt"))
        assertNull(resolveInside(root, "/etc/passwd"))
        assertNull(resolveInside(root, "   "))
    }

    @Test
    fun `正常条目解到目标目录内`() {
        val root = tmp.newFolder("dest")
        val resolved = resolveInside(root, "./sub/file.txt")
        assertTrue(resolved != null)
        assertTrue(resolved!!.path.startsWith(root.canonicalPath))
    }
}
