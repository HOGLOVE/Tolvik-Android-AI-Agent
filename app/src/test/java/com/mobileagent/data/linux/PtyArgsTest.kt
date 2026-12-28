package com.mobileagent.data.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PtyArgsTest {

    @Test
    fun `no script means no pty wrapper`() {
        assertNull(ptyArgs(false))
    }

    @Test
    fun `script present yields script -qc sh`() {
        assertEquals(
            listOf("/usr/bin/script", "-q", "-c", "/bin/sh", "/dev/null"),
            ptyArgs(true)
        )
    }
}

class BuildShellArgsPtyTest {

    private fun args(hasScript: Boolean): List<String> =
        com.mobileagent.data.linux.LinuxRunner.buildShellArgs(
            loader = "/loader",
            libDir = "/lib",
            proot = "/proot",
            rootfs = "/rootfs",
            workspace = null,
            storageRoot = null,
            cwd = "/workspace",
            ldPreload = null,
            hasScript = hasScript
        )

    @Test
    fun `without script the shell is plain bin sh`() {
        val list = args(false)
        // 结尾就是 /bin/sh，前面没有任何包装器
        assertEquals("/bin/sh", list.last())
        assert(!list.contains("/usr/bin/script"))
    }

    @Test
    fun `with script the shell is wrapped and output goes to dev null`() {
        val list = args(true)
        assertEquals("/dev/null", list.last())
        // script 必须紧跟在 TERM=xterm 之后，且 -c 的正是 /bin/sh
        val termIndex = list.indexOf("TERM=xterm")
        assertEquals(listOf("/usr/bin/script", "-q", "-c", "/bin/sh"), list.subList(termIndex + 1, list.size - 1))
    }

    @Test
    fun `command mode never gets the pty wrapper`() {
        val list = com.mobileagent.data.linux.LinuxRunner.buildArgs(
            loader = "/loader",
            libDir = "/lib",
            proot = "/proot",
            rootfs = "/rootfs",
            workspace = null,
            storageRoot = null,
            cwd = "/workspace",
            command = "echo hi",
            hasScript = true
        )
        assert(!list.contains("/usr/bin/script"))
        assertEquals(listOf("/bin/sh", "-c", "echo hi"), list.takeLast(3))
    }
}
