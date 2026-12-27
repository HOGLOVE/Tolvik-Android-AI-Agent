package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.util.asTextOrNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.mobileagent.model.ToolResult

class GitHubHttpToolTest {

    @Test
    fun hostWhitelistRequiresExactHostAndHttps() {
        assertTrue(isGitHubHttpsUrl("https://api.github.com/user"))
        assertTrue(isGitHubHttpsUrl("https://github.com/a/b"))
        assertTrue(isGitHubHttpsUrl("https://raw.githubusercontent.com/a/b"))
        assertTrue(isGitHubHttpsUrl("https://uploads.github.com/x"))
        assertTrue(isGitHubHttpsUrl("https://API.github.com/user"))

        assertFalse(isGitHubHttpsUrl("https://api.github.com.evil.com/user"))
        assertFalse(isGitHubHttpsUrl("https://evil.com/?x=api.github.com"))
        assertFalse(isGitHubHttpsUrl("https://api.github.comx.com/"))
        assertFalse(isGitHubHttpsUrl("https://api.github.com@evil.com/user"))
        assertFalse(isGitHubHttpsUrl("http://api.github.com/user"))
        assertFalse(isGitHubHttpsUrl("/user"))
        assertFalse(isGitHubHttpsUrl(""))
    }

    @Test
    fun resolveAcceptsPathOrFullUrlOnly() {
        assertEquals("https://api.github.com/user", resolveGitHubUrl("/user"))
        assertEquals("https://github.com/foo/bar", resolveGitHubUrl("https://github.com/foo/bar"))
        assertEquals("https://api.github.com//evil.com/x", resolveGitHubUrl("//evil.com/x"))
        assertNull(resolveGitHubUrl("https://evil.com/user"))
        assertNull(resolveGitHubUrl("api.github.com/user"))
        assertNull(resolveGitHubUrl(""))
    }

    @Test
    fun methodNormalizationCoversOptionalArgs() {
        assertEquals("GET", normalizeGitHubMethod(null))
        assertEquals("GET", normalizeGitHubMethod(""))
        assertEquals("GET", normalizeGitHubMethod("undefined"))
        assertEquals("GET", normalizeGitHubMethod("null"))
        assertEquals("DELETE", normalizeGitHubMethod("delete"))
        assertNull(normalizeGitHubMethod("HEAD"))
        assertNull(normalizeGitHubMethod("TRACE"))
    }

    @Test
    fun headersJsonParsingIsLenientOnMissingButStrictOnBroken() {
        assertEquals(emptyMap<String, String>(), parseGitHubHeaders(null))
        assertEquals(emptyMap<String, String>(), parseGitHubHeaders("undefined"))
        assertEquals(
            mapOf("Accept" to "application/vnd.github+json"),
            parseGitHubHeaders("""{"Accept":"application/vnd.github+json"}""")
        )
        assertNull(parseGitHubHeaders("[1,2]"))
        assertNull(parseGitHubHeaders("{broken"))
    }

    @Test
    fun cookieLikeResponseHeadersAreFiltered() {
        assertFalse(isSafeResponseHeader("Set-Cookie"))
        assertFalse(isSafeResponseHeader("set-cookie2"))
        assertTrue(isSafeResponseHeader("Content-Type"))
        assertTrue(isSafeResponseHeader("X-RateLimit-Remaining"))
    }

    @Test
    fun authorizationHeaderIsAppended() {
        assertEquals(
            "Accept: application/vnd.github+json\nAuthorization: Bearer tok123",
            injectGitHubAuthorization("Accept: application/vnd.github+json", "tok123")
        )
        assertEquals("Authorization: Bearer tok123", injectGitHubAuthorization("", "tok123"))
    }

    private class RecordingHttpFetch : AgentTool {
        var lastArgs: JsonObject? = null
        override val name = "http_fetch"
        override val description = "原始描述"
        override val requiredArgs = listOf("url")
        override fun properties(): JsonObject = buildJsonObject {
            putJsonObject("url") { put("type", "string") }
        }

        override suspend fun invoke(args: JsonObject): ToolResult {
            lastArgs = args
            return ToolResult.ok("delegated")
        }
    }

    private fun args(url: String, auth: String? = null, headers: String? = null): JsonObject =
        buildJsonObject {
            put("url", url)
            if (auth != null) put("auth", auth)
            if (headers != null) put("headers", headers)
        }

    @Test
    fun withoutAuthArgBehaviorIsUnchanged() = runTest {
        val delegate = RecordingHttpFetch()
        val tool = GitHubAuthHttpFetchTool(delegate) { "tok" }

        val result = tool.invoke(args("https://example.com/x"))

        assertEquals("delegated", result.text)
        assertFalse(result.isError)
        assertNull(delegate.lastArgs!!["auth"])
        assertNull(delegate.lastArgs!!["headers"])
    }

    @Test
    fun rejectsUnknownAuthValue() = runTest {
        val tool = GitHubAuthHttpFetchTool(RecordingHttpFetch()) { "tok" }

        val result = tool.invoke(args("https://api.github.com/user", auth = "gitlab"))

        assertTrue(result.isError)
        assertEquals("auth 只支持 \"github\"", result.text)
    }

    @Test
    fun rejectsNonGithubDomain() = runTest {
        val tool = GitHubAuthHttpFetchTool(RecordingHttpFetch()) { "tok" }

        val result = tool.invoke(args("https://api.github.com.evil.com/user", auth = "github"))

        assertTrue(result.isError)
        assertEquals("auth=github 只能用于 GitHub 官方域名", result.text)
    }

    @Test
    fun reportsMissingLogin() = runTest {
        val tool = GitHubAuthHttpFetchTool(RecordingHttpFetch()) { "" }

        val result = tool.invoke(args("https://api.github.com/user", auth = "github"))

        assertTrue(result.isError)
        assertEquals("尚未登录 GitHub，请到 设置 → GitHub 帐号 登录", result.text)
    }

    @Test
    fun injectsBearerTokenForGithubHost() = runTest {
        val delegate = RecordingHttpFetch()
        val tool = GitHubAuthHttpFetchTool(delegate) { "ghp_test" }

        val result = tool.invoke(
            args(
                "https://api.github.com/user",
                auth = "github",
                headers = "Accept: application/vnd.github+json"
            )
        )

        assertEquals("delegated", result.text)
        val forwarded = delegate.lastArgs!!
        assertNull(forwarded["auth"])
        assertEquals("https://api.github.com/user", forwarded["url"].asTextOrNull())
        assertEquals(
            "Accept: application/vnd.github+json\nAuthorization: Bearer ghp_test",
            forwarded["headers"].asTextOrNull()
        )
    }

    @Test
    fun propertiesAdvertiseAuthParameter() {
        val tool = GitHubAuthHttpFetchTool(RecordingHttpFetch()) { "tok" }

        assertTrue(tool.properties().containsKey("auth"))
        assertTrue(tool.description.contains("GitHub"))
        assertEquals(listOf("url"), tool.requiredArgs)
    }
}
