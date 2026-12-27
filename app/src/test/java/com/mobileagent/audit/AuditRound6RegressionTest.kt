package com.mobileagent.audit

import com.mobileagent.agent.endsWithActionPlan
import com.mobileagent.agent.extension.validateDeclarativeTools
import com.mobileagent.agent.tools.SettingsMasking
import com.mobileagent.browser.BrowserSecurity
import com.mobileagent.device.DeviceShellCommands
import com.mobileagent.model.PluginToolSpec
import com.mobileagent.net.sanitizeTraceText
import com.mobileagent.ui.chat.WATCHDOG_IDLE_TIMEOUT_MS
import com.mobileagent.util.redact
import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditRound6RegressionTest {

    @Test
    fun `endsWithActionPlan ignores polite user-directed closings while keeping true plans`() {
        assertTrue(endsWithActionPlan("接下来我会检查日志："))
        assertTrue(endsWithActionPlan("好的，我现在开始执行排查。"))
        assertFalse(endsWithActionPlan("已修复完成，有其他问题我会继续协助。"))
        assertFalse(endsWithActionPlan("构建通过，下一步你可以直接发布。"))
    }

    @Test
    fun `watchdog idle timeout exceeds 300s LLM readTimeout`() {
        assertTrue(WATCHDOG_IDLE_TIMEOUT_MS > 300_000L)
    }

    @Test
    fun `SettingsMasking and validateDeclarativeTools block extended sensitive headers and bad schemes`() {
        assertTrue(SettingsMasking.hasSensitiveHeader("X-Access-Key: secret123"))
        assertTrue(SettingsMasking.hasSensitiveHeader("X-Session-Id: sess-999"))
        assertTrue(SettingsMasking.hasSensitiveHeader("X-Signature: deadbeef"))

        val badHeaderErr = validateDeclarativeTools(
            listOf(
                PluginToolSpec(
                    name = "fetch_data",
                    description = "test",
                    method = "GET",
                    url = "https://api.example.com/v1/items",
                    headers = "X-Access-Key: topsecret"
                )
            )
        )
        assertNotNull(badHeaderErr)

        val badSchemeErr = validateDeclarativeTools(
            listOf(
                PluginToolSpec(
                    name = "fetch_file",
                    description = "test",
                    method = "GET",
                    url = "file:///etc/passwd"
                )
            )
        )
        assertNotNull(badSchemeErr)

        val okErr = validateDeclarativeTools(
            listOf(
                PluginToolSpec(
                    name = "fetch_ok",
                    description = "test",
                    method = "GET",
                    url = "https://api.example.com/v1/items",
                    headers = "Accept: application/json"
                )
            )
        )
        assertNull(okErr)
    }

    @Test
    fun `RequestTrace and AppLog redact Cookie, Basic, query key, and vendor keys`() {
        val trace = sanitizeTraceText("Cookie: sid=abc12345 Basic dXNlcjpwYXNz gsk_1234567890abcdef")
        assertNotNull(trace)
        assertFalse(trace!!.contains("abc12345"))
        assertFalse(trace.contains("dXNlcjpwYXNz"))
        assertFalse(trace.contains("gsk_1234567890abcdef"))

        val log = redact("https://example.com/cb?code=secretcode&state=xyz123 AIzaSyA1234567890")
        assertFalse(log.contains("secretcode"))
        assertFalse(log.contains("xyz123"))
        assertFalse(log.contains("AIzaSyA1234567890"))
    }

    @Test
    fun `DeviceShellCommands quotes paths and deletes UI dump after cat`() {
        val cmd = DeviceShellCommands.dumpUi("/sdcard/.tolvik_ui.xml")
        assertTrue(cmd.contains("'/sdcard/.tolvik_ui.xml'"))
        assertTrue(cmd.contains("rm -f '/sdcard/.tolvik_ui.xml'"))
    }

    @Test
    fun `BrowserSecurity blocks NAT64 embedded loopback IPv4`() {
        val nat64Loopback = InetAddress.getByName("64:ff9b::127.0.0.1")
        assertTrue(BrowserSecurity.isPrivateAddress(nat64Loopback))
    }

    @Test
    fun `validateDeclarativeTools rejects literal query secret but allows template placeholder`() {
        val badQueryErr = validateDeclarativeTools(
            listOf(
                PluginToolSpec(
                    name = "fetch_q",
                    description = "test",
                    method = "GET",
                    url = "https://api.example.com/v1/items?api_key=sk-hardcoded-123"
                )
            )
        )
        assertNotNull(badQueryErr)

        val templateOk = validateDeclarativeTools(
            listOf(
                PluginToolSpec(
                    name = "fetch_q_tpl",
                    description = "test",
                    method = "GET",
                    url = "https://api.example.com/v1/items?api_key={{api_key}}"
                )
            )
        )
        assertNull(templateOk)
    }
}
