package com.mobileagent.data.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LinuxShimTest {

    @Test
    fun injectsContainerPathWhenEnabledAndShimPresent() {
        assertEquals(
            "/usr/lib/tolvik/accept4shim.so",
            LinuxShim.ldPreloadValue(enabled = true, shimExists = true)
        )
    }

    @Test
    fun doesNotInjectWhenShimMissing() {
        assertNull(LinuxShim.ldPreloadValue(enabled = true, shimExists = false))
    }

    @Test
    fun doesNotInjectWhenCompatModeDisabled() {
        assertNull(LinuxShim.ldPreloadValue(enabled = false, shimExists = true))
        assertNull(LinuxShim.ldPreloadValue(enabled = false, shimExists = false))
    }

    @Test
    fun shimFileLivesInRootfsAndMatchesInjectedPath() {
        val rootfs = File("/rootfs")
        assertEquals(
            "/rootfs/usr/lib/tolvik/accept4shim.so",
            LinuxShim.shimFile(rootfs).absolutePath
        )
        // 注入值必须是【容器内】路径：rootfs 挂成 /，故等于 "/" + 相对路径
        assertEquals("/" + LinuxShim.ROOTFS_REL_PATH, LinuxShim.CONTAINER_PATH)
    }

    @Test
    fun shimBinaryIsShippedInAssets() {
        // 防回归：shim 忘了放进 assets 时，init 之后所有环境都会“静默不注入”
        val candidates = listOf("src/main/assets", "app/src/main/assets")
            .map { File(it, LinuxShim.ASSET_PATH) }
        val asset = candidates.firstOrNull { it.isFile }
        assertNotNull(
            "assets 里缺少 ${LinuxShim.ASSET_PATH}（试过 ${candidates.joinToString { it.path }}）",
            asset
        )
        assertTrue("shim 体积异常：${asset!!.length()} B", asset.length() > 1000)
    }
}
