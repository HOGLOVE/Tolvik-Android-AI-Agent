package com.mobileagent.data.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxPresetsTest {

    @Test
    fun `packagesFor covers every preset`() {
        assertEquals(listOf("python3", "py3-pip"), LinuxPresets.packagesFor("python"))
        assertEquals(listOf("nodejs", "npm"), LinuxPresets.packagesFor("node"))
        assertEquals(listOf("git"), LinuxPresets.packagesFor("git"))
        assertEquals(
            listOf("python3", "py3-pip", "nodejs", "npm", "git", "curl", "vim", "nano", "tree"),
            LinuxPresets.packagesFor("all")
        )
    }

    @Test
    fun `unknown preset falls back to full set`() {
        assertEquals(LinuxPresets.packagesFor("all"), LinuxPresets.packagesFor("nonsense"))
    }

    @Test
    fun `installCommand lists exactly the preset packages`() {
        val cmd = LinuxPresets.installCommand("python")
        assertTrue(cmd.contains("apk add"))
        assertTrue(cmd.contains("python3"))
        assertTrue(cmd.contains("py3-pip"))
        assertFalse(cmd.contains("nodejs"))
    }

    @Test
    fun `detect command is separated by semicolon so it runs even when apk exits non-zero`() {
        val cmd = LinuxPresets.installAndDetectCommand("python")
        // 关键：apk add 之后必须是 `;` 而不是 `&&`，否则探测段会被 exit=1 吞掉
        assertTrue(cmd.contains("; apk info -e python3 && echo python3"))
        assertTrue(cmd.contains("; apk info -e py3-pip && echo py3-pip"))
    }

    @Test
    fun `each detect segment is separated by a command separator`() {
        // 段与段之间只留空格会让 shell 把它们当同一条命令（echo python3 apk info -e ...）
        LinuxPresets.packagesFor("all").forEach { pkg ->
            val cmd = LinuxPresets.installAndDetectCommand("all")
            assertTrue("$pkg 的探测段缺少分隔符", cmd.contains("; apk info -e $pkg && echo $pkg"))
        }
    }

    @Test
    fun `detect command probes exactly the preset packages`() {
        val cmd = LinuxPresets.installAndDetectCommand("node")
        assertTrue(cmd.contains("apk add --no-cache --cache-dir /tmp/apk nodejs npm"))
        assertTrue(cmd.contains("apk info -e nodejs"))
        assertTrue(cmd.contains("apk info -e npm"))
        assertFalse("node 预设不该探测 git", cmd.contains("apk info -e git"))
    }

    @Test
    fun `judgeInstall success when all packages detected`() {
        val output = """
            fetch https://dl-cdn.alpinelinux.org/...
            Installing python3 (3.12.11-r0)
            Executing busybox-1.37.0-r14.trigger
            python3
            py3-pip
            1 error; 446 MiB in 96 packages
        """.trimIndent()
        val v = LinuxPresets.judgeInstall("python", output)
        assertTrue(v.success)
        assertEquals(listOf("python3", "py3-pip"), v.installed)
        assertTrue(v.missing.isEmpty())
    }

    @Test
    fun `judgeInstall ignores install log lines that merely contain the package name`() {
        // 只有整行等于包名才算命中，"Installing python3 (3.12.11-r0)" 这种不算
        val output = "Installing python3 (3.12.11-r0)\nInstalling py3-pip (25.1.2-r0)"
        val v = LinuxPresets.judgeInstall("python", output)
        assertFalse(v.success)
        assertEquals(listOf("python3", "py3-pip"), v.missing)
    }

    @Test
    fun `judgeInstall reports partial installs`() {
        val output = "python3\n"
        val v = LinuxPresets.judgeInstall("python", output)
        assertFalse(v.success)
        assertEquals(listOf("python3"), v.installed)
        assertEquals(listOf("py3-pip"), v.missing)
    }

    @Test
    fun `judgeInstall tolerates blank and whitespace lines`() {
        val output = "\n  python3  \n\n\tpy3-pip\n"
        val v = LinuxPresets.judgeInstall("python", output)
        assertTrue(v.success)
    }

    @Test
    fun `judgeInstall empty output means nothing installed`() {
        val v = LinuxPresets.judgeInstall("git", "")
        assertFalse(v.success)
        assertTrue(v.installed.isEmpty())
        assertEquals(listOf("git"), v.missing)
    }

    @Test
    fun `judgeInstall does not cross match between presets`() {
        // node 预设里出现 git 的探测行不应算进 node 的结果
        val output = "nodejs\nnpm\ngit"
        val v = LinuxPresets.judgeInstall("node", output)
        assertTrue(v.success)
        assertEquals(listOf("nodejs", "npm"), v.installed)
    }
}
