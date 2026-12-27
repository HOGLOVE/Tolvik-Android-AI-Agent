package com.mobileagent.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserProxyAuthPolicyTest {
    private val authority = "127.0.0.1:49152"
    private val realm = "Tolvik Browser Proxy"

    @Test fun acceptsOnlyExactProxyAuthorityAndRealm() {
        assertTrue(BrowserProxyAuthPolicy.matches(authority, realm, authority, realm))
    }

    @Test fun acceptsWebViewHostWithOrWithoutPort() {
        assertTrue(BrowserProxyAuthPolicy.matches(authority, realm, "127.0.0.1:49152", realm))
        assertTrue(BrowserProxyAuthPolicy.matches(authority, realm, "127.0.0.1", realm))
    }

    @Test fun rejectsDifferentPortOrHost() {
        assertFalse(BrowserProxyAuthPolicy.matches(authority, realm, "127.0.0.1:49153", realm))
        assertFalse(BrowserProxyAuthPolicy.matches(authority, realm, "localhost:49152", realm))
        assertFalse(BrowserProxyAuthPolicy.matches(authority, realm, "192.168.1.2", realm))
    }

    @Test fun rejectsDifferentOrEmptyRealm() {
        assertFalse(BrowserProxyAuthPolicy.matches(authority, realm, authority, ""))
        assertFalse(BrowserProxyAuthPolicy.matches(authority, realm, authority, "Other Realm"))
    }

    @Test fun rejectsMissingExpectedValues() {
        assertFalse(BrowserProxyAuthPolicy.matches("", realm, authority, realm))
        assertFalse(BrowserProxyAuthPolicy.matches(authority, "", authority, realm))
    }
}
