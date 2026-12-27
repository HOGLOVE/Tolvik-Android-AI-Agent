package com.mobileagent.ui.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 消息 WebView 的默认安全姿态：全部收紧。
 * 只测默认值——真正下发到 WebSettings 的赋值在设备上生效，属真机验收项。
 */
class WebViewSecurityTest {

    private val security = WebViewSecurity()

    @Test
    fun `默认关闭脚本与文件访问`() {
        assertFalse(security.javaScriptEnabled)
        assertFalse(security.allowFileAccess)
        assertFalse(security.allowContentAccess)
        assertFalse(security.allowFileAccessFromFileURLs)
        assertFalse(security.allowUniversalAccessFromFileURLs)
    }

    @Test
    fun `默认阻断网络与混合内容`() {
        assertTrue(security.blockNetworkLoads)
        assertFalse(security.loadsImagesAutomatically)
        assertFalse(security.allowMixedContent)
    }
}
