package com.mobileagent

import com.mobileagent.agent.tools.DeclarativeHttpTool
import com.mobileagent.data.backup.BackupSecrets
import com.mobileagent.data.linux.LinuxRunner
import com.mobileagent.model.PluginToolSpec
import com.mobileagent.ui.common.MarkdownBlockCache
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 第 8 轮深度审查回归测试。 */
class AuditRound11RegressionTest {

    @Test
    fun `BackupSecrets sanitizeRestoredPreferences strips root_channel mount_sdcard and tool_permission`() {
        val raw = mapOf(
            "root_channel" to "b:true",
            "mount_sdcard" to "b:true",
            "tool_permission" to "s:allow_all",
            "shell_allowlist" to "s:rm -rf",
            "model" to "s:gpt-4o"
        )
        val sanitized = BackupSecrets.sanitizeRestoredPreferences(raw)
        assertFalse(sanitized.containsKey("root_channel"))
        assertFalse(sanitized.containsKey("mount_sdcard"))
        assertFalse(sanitized.containsKey("tool_permission"))
        assertFalse(sanitized.containsKey("shell_allowlist"))
        assertEquals("s:gpt-4o", sanitized["model"])
    }

    @Test
    fun `DeclarativeHttpTool substitute escapes JSON strings and avoids secondary expansion`() {
        val tool = DeclarativeHttpTool(
            pluginId = "p1",
            spec = PluginToolSpec(
                name = "post_note",
                description = "test",
                method = "POST",
                url = "https://example.com/api",
                bodyTemplate = """{"a":"{a}","b":"{b}","n":{n}}"""
            )
        )
        val args = buildJsonObject {
            put("a", """hello "world"\n{b}""")
            put("b", "INJECTED")
            put("n", 42)
        }
        val rendered = tool.substitute("""{"a":"{a}","b":"{b}","n":{n}}""", args)
        assertFalse(rendered.contains(""""hello "world""""))
        assertTrue(rendered.contains("""{b}"""))
        assertTrue(rendered.contains(""""b":"INJECTED""""))
        assertTrue(rendered.contains(""""n":42"""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `LinuxRunner rejects workspace path containing colon`() {
        LinuxRunner.buildArgs(
            loader = "/lib/ld.so",
            libDir = "/lib",
            proot = "/bin/proot",
            rootfs = "/rootfs",
            workspace = File("/tmp/bad:dir"),
            cwd = "/workspace",
            storageRoot = null,
            command = "echo ok"
        )
    }

    @Test
    fun `MarkdownBlockCache returns cached blocks instance on identical input`() {
        val cache = MarkdownBlockCache()
        val md = "# Title\n\nParagraph text\n\n```kotlin\nval x = \"a\\\n```"
        val first = cache.blocks(md)
        val second = cache.blocks(md)
        assertSame(first, second)
        assertTrue(first.isNotEmpty())
    }
}
