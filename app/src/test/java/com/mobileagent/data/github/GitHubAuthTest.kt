package com.mobileagent.data.github

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubAuthTest {

    @Test
    fun deviceCodeFormCarriesClientIdAndScope() {
        assertEquals(
            listOf("client_id" to "Iv1.abc", "scope" to "read:user"),
            deviceCodeForm("Iv1.abc")
        )
        assertEquals(
            listOf("client_id" to "Iv1.abc", "scope" to "repo"),
            deviceCodeForm("Iv1.abc", "repo")
        )
    }

    @Test
    fun deviceTokenFormCarriesGrantType() {
        assertEquals(
            listOf(
                "client_id" to "Iv1.abc",
                "device_code" to "dev-123",
                "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"
            ),
            deviceTokenForm("Iv1.abc", "dev-123")
        )
    }

    @Test
    fun pollDecisionReturnsTokenOnSuccess() {
        assertEquals(
            PollDecision.Success("gho_token"),
            pollDecision("""{"access_token":"gho_token","token_type":"bearer","scope":"read:user"}""")
        )
    }

    @Test
    fun pollDecisionKeepsPollingOnPending() {
        assertEquals(
            PollDecision.Pending,
            pollDecision("""{"error":"authorization_pending","error_description":"waiting"}""")
        )
        // 无法解析的响应（限流页/瞬时异常）不终止流程
        assertEquals(PollDecision.Pending, pollDecision(""))
        assertEquals(PollDecision.Pending, pollDecision("<html>rate limited</html>"))
    }

    @Test
    fun pollDecisionRaisesIntervalOnSlowDown() {
        assertEquals(PollDecision.SlowDown(5), pollDecision("""{"error":"slow_down"}"""))
        assertEquals(
            PollDecision.SlowDown(10),
            pollDecision("""{"error":"slow_down","interval":10}""")
        )
    }

    @Test
    fun pollDecisionTerminatesOnFatalErrors() {
        assertEquals(
            PollDecision.Terminated("expired_token"),
            pollDecision("""{"error":"expired_token"}""")
        )
        assertEquals(
            PollDecision.Terminated("access_denied"),
            pollDecision("""{"error":"access_denied"}""")
        )
    }

    @Test
    fun maskTokenKeepsHeadAndTail() {
        assertEquals("ghp_…cdef", maskToken("ghp_1234567890abcdef"))
        assertEquals("ghp_…cdef", maskToken("  ghp_1234567890abcdef  "))
        assertEquals("…", maskToken("short"))
        assertEquals("", maskToken("   "))
    }

    @Test
    fun parsesAccountWithMissingFields() {
        assertEquals(
            GitHubAccount("octocat", "Mona Lisa", "https://avatars.example/u/1"),
            parseAccount(
                """{"login":"octocat","name":"Mona Lisa","avatar_url":"https://avatars.example/u/1"}"""
            )
        )
        // name / avatar_url 缺失时用空串兜底
        assertEquals(GitHubAccount("octocat", "", ""), parseAccount("""{"login":"octocat"}"""))
        // 缺 login 无法识别账号
        assertNull(parseAccount("""{"name":"nobody"}"""))
        assertNull(parseAccount("not json"))
    }

    @Test
    fun errorDetailPrefersGithubMessage() {
        assertEquals(
            "Bad credentials",
            errorDetail("""{"message":"Bad credentials","documentation_url":"https://docs"}""")
        )
        assertEquals(
            "The client_id is not valid",
            errorDetail("""{"error":"invalid_client_id","error_description":"The client_id is not valid"}""")
        )
        assertEquals("boom", errorDetail("boom"))
        assertEquals("", errorDetail("  "))
    }

    @Test
    fun connectFailureHintExplainsUnreachableHost() {
        // 实测：github.com 在部分网络下连接超时，而 api.github.com 可用 → 必须引导到 PAT
        val timeout = connectFailureHint("failed to connect to github.com/20.6.7.17 (port 443) after 15000ms: isConnected failed: ETIMEDOUT")
        assertTrue(timeout.contains("访问令牌"))
        assertTrue(connectFailureHint("connect timed out").isNotEmpty())
        assertTrue(connectFailureHint("Unable to resolve host \"github.com\"").isNotEmpty())
        assertTrue(connectFailureHint("java.net.UnknownHostException").isNotEmpty())
        assertTrue(connectFailureHint("SSL handshake aborted").isNotEmpty())
        // 已能归类的问题不再兜底成空串；无法归类的交给调用方原样显示
        assertEquals("", connectFailureHint("HTTP 401: Bad credentials"))
    }

    @Test
    fun devicePromptPrefersCompleteVerificationUri() {
        assertEquals(
            "https://github.com/login/device?user_code=ABCD-1234",
            DeviceFlowPrompt("ABCD-1234", "https://github.com/login/device", "https://github.com/login/device?user_code=ABCD-1234").bestUri
        )
        // GitHub 未返回 verification_uri_complete 时退回基础地址
        assertEquals(
            "https://github.com/login/device",
            DeviceFlowPrompt("ABCD-1234", "https://github.com/login/device").bestUri
        )
    }
}
