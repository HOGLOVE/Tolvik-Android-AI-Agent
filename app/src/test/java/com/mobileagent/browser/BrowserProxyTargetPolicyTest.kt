package com.mobileagent.browser

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserProxyTargetPolicyTest {
    private fun ip(value: String) = InetAddress.getByName(value)

    @Test fun acceptsPublicAddressAndReturnsPinnedAddress() {
        val public = ip("93.184.216.34")
        val result = BrowserProxyTargetPolicy.resolvePublic("example.test") { arrayOf(public) }
        assertTrue(result.allowed)
        assertEquals(listOf(public), result.addresses)
    }

    @Test fun rejectsMixedPublicAndPrivateDnsAnswersAsAWhole() {
        val result = BrowserProxyTargetPolicy.resolvePublic("mixed.test") {
            arrayOf(ip("93.184.216.34"), ip("192.168.1.10"))
        }
        assertFalse(result.allowed)
        assertTrue(result.addresses.isEmpty())
    }

    @Test fun rejectsLoopbackLinkLocalCgnatAndDocumentationRanges() {
        listOf("127.0.0.1", "169.254.10.2", "100.64.0.1", "192.0.2.10", "198.51.100.2")
            .forEach { assertTrue("$it should be blocked", BrowserProxyTargetPolicy.isNonPublic(ip(it))) }
    }

    @Test fun rejectsPrivateAndDocumentationIpv6() {
        listOf("::1", "fc00::1", "fe80::1", "2001:db8::1")
            .forEach { assertTrue("$it should be blocked", BrowserProxyTargetPolicy.isNonPublic(ip(it))) }
    }

    @Test fun dnsFailureAndEmptyAnswersFailClosed() {
        assertFalse(BrowserProxyTargetPolicy.resolvePublic("bad.test") { throw java.io.IOException() }.allowed)
        assertFalse(BrowserProxyTargetPolicy.resolvePublic("empty.test") { emptyArray() }.allowed)
    }
}
