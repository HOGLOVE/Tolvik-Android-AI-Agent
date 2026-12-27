package com.mobileagent.data.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自检判定：版本必须来自 rootfs 的真实版本，且根目录不能有宿主机的 `system`。
 *
 * 回归点：判据曾写死 `contains("3.24")`，而 rootfs 是 3.21.8，导致自检永远报「存疑」。
 */
class LinuxSelfCheckTest {

    private val ok = "release=${LinuxEnvironment.ROOTFS_ALPINE_RELEASE}.8\n" +
        "dirs=bin dev etc home lib media mnt opt proc root run sbin srv sys tmp usr var"

    @Test
    fun `版本与根目录都正常时通过`() {
        assertTrue(linuxSelfCheckPassed(ok, LinuxEnvironment.ROOTFS_ALPINE_RELEASE))
    }

    @Test
    fun `版本与内置 rootfs 一致是 3_21`() {
        assertEquals("3.21", LinuxEnvironment.ROOTFS_ALPINE_RELEASE)
    }

    @Test
    fun `根目录出现 system 判为未隔离`() {
        val leaked = ok.replace("dirs=", "dirs=system ")
        assertFalse(linuxSelfCheckPassed(leaked, LinuxEnvironment.ROOTFS_ALPINE_RELEASE))
    }

    @Test
    fun `版本不匹配时判失败`() {
        assertFalse(
            linuxSelfCheckPassed(
                "release=3.19.0\ndirs=bin etc usr",
                LinuxEnvironment.ROOTFS_ALPINE_RELEASE
            )
        )
    }

    @Test
    fun `缺版本行时判失败`() {
        assertFalse(linuxSelfCheckPassed("dirs=bin etc usr", LinuxEnvironment.ROOTFS_ALPINE_RELEASE))
    }

    @Test
    fun `缺根目录行时判失败`() {
        assertFalse(
            linuxSelfCheckPassed(
                "release=${LinuxEnvironment.ROOTFS_ALPINE_RELEASE}.8",
                LinuxEnvironment.ROOTFS_ALPINE_RELEASE
            )
        )
    }

    @Test
    fun `空输出与空期望版本都判失败`() {
        assertFalse(linuxSelfCheckPassed("", LinuxEnvironment.ROOTFS_ALPINE_RELEASE))
        assertFalse(linuxSelfCheckPassed(ok, ""))
    }

    @Test
    fun `前缀相同但更长的版本不算匹配`() {
        // 3.210 之类不能因为 startsWith("3.21") 就通过
        assertTrue(linuxSelfCheckPassed(ok, "3.21"))
        assertFalse(
            linuxSelfCheckPassed(
                "release=3.210\ndirs=bin etc",
                "3.211"
            )
        )
    }
}
