package com.mobileagent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 地址闸门（1.21.24）的纯 JVM 用例。
 *
 * 这里只测 [BrowserSecurity.check]，不测 [BrowserSecurity.harden]——后者要真 WebSettings。
 * 闸门是全项目唯一「模型给的地址能不能出网」的判定点，任何一条放宽都必须有测试同步。
 */
class BrowserSecurityTest {

    @Test
    fun httpsUrlAllowedAsIs() {
        val v = BrowserSecurity.check("https://example.com/a?b=1")
        assertTrue(v.allowed)
        assertEquals("https://example.com/a?b=1", v.url)
    }

    @Test
    fun bareDomainGetsHttpsScheme() {
        val v = BrowserSecurity.check("example.com")
        assertTrue(v.allowed)
        assertEquals("https://example.com", v.url)
    }

    @Test
    fun protocolRelativeGetsHttpsScheme() {
        val v = BrowserSecurity.check("//example.com/x")
        assertTrue(v.allowed)
        assertEquals("https://example.com/x", v.url)
    }

    @Test
    fun fileSchemeRejected() {
        val v = BrowserSecurity.check("file:///etc/passwd")
        assertFalse(v.allowed)
        assertTrue(v.reason.contains("只支持 http/https"))
    }

    @Test
    fun contentAndJavascriptSchemeRejected() {
        assertFalse(BrowserSecurity.check("content://com.android.providers/x").allowed)
        assertFalse(BrowserSecurity.check("javascript:alert(1)").allowed)
    }

    @Test
    fun emptyUrlRejected() {
        val v = BrowserSecurity.check("   ")
        assertFalse(v.allowed)
        assertEquals("地址为空", v.reason)
    }

    @Test
    fun loopbackAndLocalhostRejected() {
        assertFalse(BrowserSecurity.check("http://127.0.0.1:8080/").allowed)
        assertFalse(BrowserSecurity.check("http://localhost/").allowed)
        assertFalse(BrowserSecurity.check("http://127.1.2.3/").allowed)
        assertFalse(BrowserSecurity.check("http://foo.localhost/").allowed)
    }

    @Test
    fun privateRangesRejected() {
        assertFalse(BrowserSecurity.check("http://10.0.0.5/").allowed)
        assertFalse(BrowserSecurity.check("http://192.168.1.1/").allowed)
        assertFalse(BrowserSecurity.check("http://172.20.0.1/").allowed)
        assertFalse(BrowserSecurity.check("http://169.254.1.1/").allowed)
    }

    @Test
    fun publicIpIn172RangeOtherThanPrivateAllowed() {
        assertTrue(BrowserSecurity.check("http://172.32.0.1/").allowed)
    }

    @Test
    fun internalTldRejected() {
        assertFalse(BrowserSecurity.check("http://nas.local/").allowed)
        assertFalse(BrowserSecurity.check("https://svc.internal/").allowed)
    }

    @Test
    fun hostlessUrlRejected() {
        val v = BrowserSecurity.check("https://")
        assertFalse(v.allowed)
        assertTrue(v.reason.isNotEmpty())
    }
    @Test
    fun blocksIpv6PrivateAndLinkLocalAddresses() {
        assertFalse(BrowserSecurity.check("http://[fd00::1]/").allowed)
        assertFalse(BrowserSecurity.check("http://[fe80::1]/").allowed)
        assertFalse(BrowserSecurity.check("http://[::ffff:127.0.0.1]/").allowed)
    }

    @Test
    fun blocksCgnatAndObfuscatedNumericHosts() {
        assertFalse(BrowserSecurity.check("http://100.64.0.1/").allowed)
        assertFalse(BrowserSecurity.check("http://2130706433/").allowed)
        assertFalse(BrowserSecurity.check("http://0x7f000001/").allowed)
        assertFalse(BrowserSecurity.check("http://0177.1/").allowed)
    }

    @Test
    fun blocksHomeArpaNames() {
        assertFalse(BrowserSecurity.check("http://router.home.arpa/").allowed)
    }

    @Test
    fun resolvedCheckStillRejectsLiteralPrivateTargetsBeforeDns() {
        assertFalse(BrowserSecurity.checkResolved("http://127.0.0.1/").allowed)
        assertFalse(BrowserSecurity.checkResolved("http://router.local/").allowed)
    }

}
