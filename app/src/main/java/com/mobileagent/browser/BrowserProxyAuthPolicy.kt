package com.mobileagent.browser

/** Exact-realm proxy-auth policy tolerant of WebView host values with or without the port. */
internal object BrowserProxyAuthPolicy {
    fun matches(
        expectedAuthority: String,
        expectedRealm: String,
        challengeHost: String,
        challengeRealm: String
    ): Boolean {
        if (expectedAuthority.isBlank() || expectedRealm.isBlank() || challengeRealm != expectedRealm) {
            return false
        }
        val expectedHost = expectedAuthority.substringBeforeLast(':', expectedAuthority)
        return challengeHost == expectedAuthority || challengeHost == expectedHost
    }
}
