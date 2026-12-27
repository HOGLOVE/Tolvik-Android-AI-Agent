package com.mobileagent.share

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SAF / 分享 Uri 解析的真机验证。
 *
 * JVM 层 ShareIntentTest 用字符串参数覆盖了 [isAcceptableShareUri] 的全部分支；
 * 这里补的是「真实 android.net.Uri 解析出来的 scheme/authority 与 JVM 假设一致」——
 * 特别是 content:// 的 authority 大小写、own-package 前缀伪装、以及 file:///http 混入，
 * 防止 Android Uri 实现与纯字符串断言出现偏差（这是分享入口的安全边界）。
 */
@RunWith(AndroidJUnit4::class)
class ShareUriInstrumentedTest {

    private val own = "com.mobileagent"

    private fun acceptable(raw: String): Boolean {
        val uri = Uri.parse(raw)
        return isAcceptableShareUri(uri.scheme, uri.authority, own)
    }

    @Test
    fun foreignContentUriIsAccepted() {
        assertTrue(acceptable("content://com.android.providers.media.documents/document/image%3A1"))
        assertTrue(acceptable("content://com.dropbox.android.provider/file/x"))
    }

    @Test
    fun ownAndLookalikeAuthoritiesAreRejected() {
        assertFalse(acceptable("content://com.mobileagent/file/x"))
        assertFalse(acceptable("content://com.mobileagent.fileprovider/file/x"))
        assertFalse(acceptable("content://COM.MOBILEAGENT.FileProvider/file/x"))
        // 前缀相似但非子域：应放行（不能一刀切按字符串前缀误杀）。
        assertTrue(acceptable("content://com.mobileagentx.provider/file/x"))
    }

    @Test
    fun nonContentSchemesAreRejected() {
        assertFalse(acceptable("file:///sdcard/secret.txt"))
        assertFalse(acceptable("http://example.com/x"))
        assertFalse(acceptable("https://example.com/x"))
    }

    @Test
    fun buildShareTextComposesSubjectAndBody() {
        assertEquals("主题\n\n正文", buildShareText(" 主题 ", " 正文 "))
        assertEquals("仅正文", buildShareText(null, "仅正文"))
        assertEquals("仅主题", buildShareText("仅主题", null))
    }
}
