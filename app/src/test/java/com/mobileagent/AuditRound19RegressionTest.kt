package com.mobileagent

import com.mobileagent.agent.tools.SettingsMasking
import com.mobileagent.agent.tools.SettingsPatch
import com.mobileagent.agent.tools.ShellCompat
import com.mobileagent.data.db.MessageContentPaging
import com.mobileagent.data.repo.MemoryVector
import com.mobileagent.device.DeviceShellCommands
import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.net.ApiKeyPoolManager
import com.mobileagent.net.sanitizeTraceText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第 16 轮深度审计回归测试。 */
class AuditRound19RegressionTest {

    @Test
    fun `SettingsMasking detects and masks single-line JSON headers`() {
        val raw = """{"Authorization":"Bearer sk-secret-123456","X-Api-Key":"k-999","X-Custom":"ok"}"""
        assertTrue(SettingsMasking.hasSensitiveHeader(raw))
        val masked = SettingsMasking.headers(raw)
        assertFalse(masked.contains("sk-secret-123456"))
        assertFalse(masked.contains("k-999"))
        assertTrue(masked.contains("X-Custom"))
        assertTrue(masked.contains("ok"))
    }

    @Test
    fun `sanitizeTraceText redacts quoted JSON and key-value secrets`() {
        val raw = """error payload {"token":"super_secret_token_999","api_key":"sk-live-abcdef"}"""
        val sanitized = sanitizeTraceText(raw).orEmpty()
        assertFalse(sanitized.contains("super_secret_token_999"))
        assertFalse(sanitized.contains("sk-live-abcdef"))
        assertTrue(sanitized.contains("<redacted-credential>"))
    }

    @Test
    fun `SettingsPatch excludes sub_agent_roles from autoPatchKeys`() {
        assertFalse("sub_agent_roles" in SettingsPatch.autoPatchKeys)
    }

    @Test
    fun `ApiKeyPoolManager does not increment consecutiveFailures on HTTP 400`() {
        val now = 1_000_000L
        val manager = ApiKeyPoolManager(clock = { now })
        manager.replacePool(
            ProviderKeyPool(
                providerId = "openai",
                entries = listOf(
                    ApiKeyEntry(id = "k1", label = "primary", secret = "sk-test-1", enabled = true)
                )
            )
        )
        val lease1 = requireNotNull(manager.acquire("openai"))
        manager.reportFailure(lease1, httpCode = 400)
        assertEquals(0, manager.health("openai", "k1").consecutiveFailures)

        val lease2 = requireNotNull(manager.acquire("openai"))
        manager.reportFailure(lease2, httpCode = 404)
        assertEquals(0, manager.health("openai", "k1").consecutiveFailures)
    }

    @Test
    fun `ShellCompat rejects wildcard metacharacters in pattern or dir while keeping glob rewrite`() {
        val safe = ShellCompat.normalize("grep -rn --include=*.kt foo app/src")
        assertTrue(safe.applied)

        val unsafePattern = ShellCompat.normalize("grep -rn --include=*.kt foo* app/src")
        assertFalse(unsafePattern.applied)

        val unsafeDir = ShellCompat.normalize("grep -rn --include=*.kt foo app/[a-z]")
        assertFalse(unsafeDir.applied)
    }

    @Test
    fun `DeviceShellCommands launchApp rejects malformed package names`() {
        assertNotNull(DeviceShellCommands.launchApp("com.example.app"))
        assertNull(DeviceShellCommands.launchApp(".."))
        assertNull(DeviceShellCommands.launchApp(".com.example"))
        assertNull(DeviceShellCommands.launchApp("singleword"))
        assertNull(DeviceShellCommands.launchApp("123.example"))
    }

    @Test
    fun `MemoryVector cosine returns null for NaN and Infinity`() {
        assertNull(MemoryVector.cosine(floatArrayOf(Float.NaN, 1f), floatArrayOf(1f, 1f)))
        assertNull(MemoryVector.cosine(floatArrayOf(Float.POSITIVE_INFINITY, 1f), floatArrayOf(1f, 1f)))
        assertNull(MemoryVector.cosine(floatArrayOf(Float.NEGATIVE_INFINITY, 1f), floatArrayOf(1f, 1f)))
        val ok = MemoryVector.cosine(floatArrayOf(1f, 0f), floatArrayOf(1f, 0f))
        assertNotNull(ok)
        assertEquals(1.0, ok!!, 1e-6)
    }

    @Test
    fun `MessageContentPaging unescapes literal backslash and percent in LIKE patterns`() {
        val msg = MessageEntity(
            id = 1L,
            sessionId = 10L,
            role = "user",
            content = """path C:\temp\100% done""",
            toolCallsJson = null,
            toolCallId = null,
            name = null,
            model = null,
            status = "done",
            createdAt = 100L
        )
        val hits = MessageContentPaging.previews(
            messages = listOf(msg),
            sessionId = 10L,
            pattern = """%C:\\temp\\100\%%""",
            needle = """C:\temp\100%""",
            backoff = 5,
            windowChars = 40,
            limit = 10
        )
        assertEquals(1, hits.size)
        assertTrue(hits.first().window.contains("""C:\temp\100%"""))
    }
}
