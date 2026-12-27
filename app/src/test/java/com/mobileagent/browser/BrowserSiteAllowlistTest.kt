package com.mobileagent.browser

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 站点放行表（1.21.29，P2.3）的纯 JVM 用例。
 *
 * 锁住三点：归一化口径（大小写/端口/userinfo/尾点）、子域不互相覆盖、
 * 以及「放行判定只认当前页面真实 host，不认模型给的参数」这条安全边界。
 */
class BrowserSiteAllowlistTest {

    @After
    fun tearDown() {
        BrowserSiteAllowlist.clear()
    }

    @Test
    fun normalizeStripsSchemePortUserInfoAndTrailingDot() {
        assertEquals("example.com", BrowserSiteAllowlist.normalize("HTTPS://User:pw@Example.COM:8443/path?q=1"))
        assertEquals("example.com", BrowserSiteAllowlist.normalize("example.com."))
        assertEquals("example.com", BrowserSiteAllowlist.normalize("  example.com  "))
        assertNull(BrowserSiteAllowlist.normalize(""))
        assertNull(BrowserSiteAllowlist.normalize("   "))
        assertNull(BrowserSiteAllowlist.normalize("has space/here"))
    }

    @Test
    fun hostOfOnlyAcceptsHttpAndHttps() {
        assertEquals("example.com", BrowserSiteAllowlist.hostOf("https://example.com/a"))
        assertEquals("example.com", BrowserSiteAllowlist.hostOf("http://example.com:8080/a"))
        assertNull(BrowserSiteAllowlist.hostOf("about:blank"))
        assertNull(BrowserSiteAllowlist.hostOf("file:///sdcard/x.html"))
        assertNull(BrowserSiteAllowlist.hostOf(""))
        assertNull(BrowserSiteAllowlist.hostOf(null))
    }

    @Test
    fun allowThenIsAllowedAcrossCaseAndPort() {
        assertTrue(BrowserSiteAllowlist.allow("Example.COM:443"))
        assertTrue(BrowserSiteAllowlist.isAllowed("example.com"))
        assertTrue(BrowserSiteAllowlist.isAllowed("https://EXAMPLE.com/login"))
        assertFalse(BrowserSiteAllowlist.isAllowed("other.com"))
    }

    @Test
    fun subdomainsDoNotCoverEachOther() {
        BrowserSiteAllowlist.allow("a.example.com")
        assertFalse(BrowserSiteAllowlist.isAllowed("example.com"))
        assertFalse(BrowserSiteAllowlist.isAllowed("b.example.com"))
        assertTrue(BrowserSiteAllowlist.isAllowed("a.example.com"))
    }

    @Test
    fun allowRejectsBlankAndDuplicate() {
        assertFalse(BrowserSiteAllowlist.allow(null))
        assertFalse(BrowserSiteAllowlist.allow(""))
        assertTrue(BrowserSiteAllowlist.allow("example.com"))
        assertFalse(BrowserSiteAllowlist.allow("example.com"))
        assertEquals(listOf("example.com"), BrowserSiteAllowlist.snapshot())
    }

    @Test
    fun revokeAndClearReportWhatChanged() {
        BrowserSiteAllowlist.allow("a.com")
        BrowserSiteAllowlist.allow("b.com")
        assertEquals(listOf("a.com", "b.com"), BrowserSiteAllowlist.snapshot())
        assertTrue(BrowserSiteAllowlist.revoke("a.com"))
        assertFalse(BrowserSiteAllowlist.revoke("a.com"))
        assertFalse(BrowserSiteAllowlist.isAllowed("a.com"))
        assertEquals(1, BrowserSiteAllowlist.clear())
        assertEquals(0, BrowserSiteAllowlist.clear())
        assertEquals(emptyList<String>(), BrowserSiteAllowlist.hostsFlow.value)
    }

    @Test
    fun allowWithoutConfirmOnlyForBrowserActOnAllowedHost() {
        assertFalse(BrowserActConfirmPolicy.allowWithoutConfirm("browser_act", "example.com"))
        BrowserSiteAllowlist.allow("example.com")
        assertTrue(BrowserActConfirmPolicy.allowWithoutConfirm("browser_act", "example.com"))
        // 其它工具（含 browser_read 等只读工具）一律走原逻辑
        assertFalse(BrowserActConfirmPolicy.allowWithoutConfirm("browser_read", "example.com"))
        assertFalse(BrowserActConfirmPolicy.allowWithoutConfirm("file_write", "example.com"))
        assertFalse(BrowserActConfirmPolicy.allowWithoutConfirm("browser_act", null))
    }
}
