package com.mobileagent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceSelfCheckTest {

    @Test
    fun countsNodesFromTreeLines() {
        val tree = """
            text="确定" bounds=[100,200][300,260] clickable
            text="取消" bounds=[0,0][100,60] clickable
        """.trimIndent()

        assertEquals(2, DeviceSelfCheck.countNodes(tree))
        assertEquals(0, DeviceSelfCheck.countNodes("（当前界面没有可读控件）"))
    }

    @Test
    fun reportsSuccessFacts() {
        val report = DeviceSelfCheck.formatReport(
            channel = "Shizuku",
            capabilities = listOf("读屏/控件树", "截屏"),
            nodeCount = 12,
            screenshotName = "shot-1.png",
            screenshotBytes = 150_000,
            error = null
        )

        assertTrue(report.contains("通道：Shizuku"))
        assertTrue(report.contains("读到 12 个控件"))
        assertTrue(report.contains("146 KB"))
    }

    @Test
    fun reportsFailureAndEmptyTree() {
        val failed = DeviceSelfCheck.formatReport(
            channel = "无",
            capabilities = emptyList(),
            nodeCount = null,
            screenshotName = null,
            screenshotBytes = null,
            error = "没有可用的设备通道"
        )
        assertTrue(failed.contains("结果：失败"))
        assertTrue(failed.contains("没有可用的设备通道"))

        val empty = DeviceSelfCheck.formatReport(
            channel = "无障碍",
            capabilities = emptyList(),
            nodeCount = 0,
            screenshotName = null,
            screenshotBytes = null,
            error = null
        )
        assertTrue(empty.contains("读到 0 个控件"))
        assertTrue(empty.contains("能力：无"))
        assertTrue(empty.contains("截屏：失败"))
    }
}
