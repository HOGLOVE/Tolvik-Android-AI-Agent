package com.mobileagent

import com.mobileagent.agent.planTeamBudget
import com.mobileagent.agent.sidecar.ellipsizeTitle
import com.mobileagent.agent.tools.ShellCompat
import com.mobileagent.data.backup.BackupSecrets
import com.mobileagent.data.mcp.formatMcpResult
import com.mobileagent.share.isAcceptableShareUri
import com.mobileagent.ui.records.truncateToolCallSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 第 10 轮深度审计回归测试（覆盖备份安全净化、分享 URI 权威归一化、预算溢出、
 * ShellCompat 参数注入、MCP 截断标记、以及标题/工具记录摘要边界安全）。
 */
class AuditRound13RegressionTest {

    @Test
    fun backupRestoreSanitizesStdioMcpAndUntrustedOrEscapedPlugins() {
        val allowedRoot = File("/tmp/tolvik-test-plugins")
        val insideDir = File(allowedRoot, "p1").canonicalPath
        val escapedDir = File("/tmp/outside-plugin").canonicalPath

        val mcpJson = buildJsonArray {
            add(buildJsonObject {
                put("id", JsonPrimitive("m1"))
                put("transport", JsonPrimitive("stdio"))
                put("enabled", JsonPrimitive(true))
            })
            add(buildJsonObject {
                put("id", JsonPrimitive("m2"))
                put("transport", JsonPrimitive("http"))
                put("enabled", JsonPrimitive(true))
            })
        }.toString()

        val pluginsJson = buildJsonArray {
            add(buildJsonObject {
                put("id", JsonPrimitive("js1"))
                put("dir", JsonPrimitive(insideDir))
                put("trusted", JsonPrimitive(true))
                put("enabled", JsonPrimitive(true))
                put("manifest", buildJsonObject { put("kind", JsonPrimitive("js")) })
            })
            add(buildJsonObject {
                put("id", JsonPrimitive("decl_ok"))
                put("dir", JsonPrimitive(insideDir))
                put("trusted", JsonPrimitive(true))
                put("enabled", JsonPrimitive(true))
                put("manifest", buildJsonObject { put("kind", JsonPrimitive("declarative")) })
            })
            add(buildJsonObject {
                put("id", JsonPrimitive("decl_escaped"))
                put("dir", JsonPrimitive(escapedDir))
                put("trusted", JsonPrimitive(true))
                put("enabled", JsonPrimitive(true))
                put("manifest", buildJsonObject { put("kind", JsonPrimitive("declarative")) })
            })
        }.toString()

        val sanitized = BackupSecrets.sanitizeRestoredExtensions(
            snapshot = mapOf("mcp_servers" to mcpJson, "plugins" to pluginsJson),
            allowedPluginsRoot = allowedRoot
        )

        val mcpOut = Json.parseToJsonElement(sanitized.getValue("mcp_servers")).jsonArray
        assertEquals("false", mcpOut[0].jsonObject["enabled"]?.jsonPrimitive?.content)
        assertEquals("true", mcpOut[1].jsonObject["enabled"]?.jsonPrimitive?.content)

        val pluginsOut = Json.parseToJsonElement(sanitized.getValue("plugins")).jsonArray
        // 非声明式插件被强制降权停用
        assertEquals("false", pluginsOut[0].jsonObject["trusted"]?.jsonPrimitive?.content)
        assertEquals("false", pluginsOut[0].jsonObject["enabled"]?.jsonPrimitive?.content)
        // 合法目录内的声明式插件保持启用
        assertEquals("true", pluginsOut[1].jsonObject["enabled"]?.jsonPrimitive?.content)
        // 越界目录插件被清空 dir 并停用
        assertEquals("", pluginsOut[2].jsonObject["dir"]?.jsonPrimitive?.content)
        assertEquals("false", pluginsOut[2].jsonObject["trusted"]?.jsonPrimitive?.content)
        assertEquals("false", pluginsOut[2].jsonObject["enabled"]?.jsonPrimitive?.content)
    }

    @Test
    fun shareUriRejectsUserInfoAndPortBypassForOwnPackage() {
        val own = "com.mobileagent"
        assertFalse(isAcceptableShareUri("content", "0@com.mobileagent.fileprovider", own))
        assertFalse(isAcceptableShareUri("content", "10@com.mobileagent.fileprovider:80", own))
        assertFalse(isAcceptableShareUri("content", "com.mobileagent.fileprovider:443", own))
        assertFalse(isAcceptableShareUri("content", "com.other.provider bad", own))
        assertTrue(isAcceptableShareUri("content", "com.android.providers.media.documents", own))
    }

    @Test
    fun teamBudgetDoesNotOverflowOnLargePriorities() {
        val plan = planTeamBudget(
            totalTokens = 100_000,
            taskWeights = listOf(10, 10, 10),
            maxRounds = 8,
            priorities = listOf(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)
        )
        assertEquals(3, plan.subtasks.size)
        assertTrue(plan.subtasks.all { it.tokenBudget > 0 })
        assertTrue(plan.allocatedTokens <= 100_000)
    }

    @Test
    fun shellCompatRejectsLeadingDashArgumentsAndCarriageReturn() {
        val dashDir = ShellCompat.normalize("grep -rn --include=*.kt foo -exec")
        assertFalse(dashDir.applied)

        val dashPattern = ShellCompat.normalize("grep -rn --include=*.kt -e src")
        assertFalse(dashPattern.applied)

        val crCmd = ShellCompat.normalize("grep -rn --include=*.kt foo src\rid")
        assertFalse(crCmd.applied)
    }

    @Test
    fun mcpResultFormatMarksTruncatedWhenOverMaxChars() {
        val bigText = "x".repeat(500)
        val payload = JsonObject(
            mapOf(
                "content" to JsonArray(
                    listOf(
                        buildJsonObject {
                            put("type", JsonPrimitive("text"))
                            put("text", JsonPrimitive(bigText))
                        }
                    )
                )
            )
        )
        val res = formatMcpResult(payload, maxChars = 100)
        assertFalse(res.isError)
        assertTrue(res.truncated)
        assertEquals(100, res.text.length)
    }

    @Test
    fun ellipsizeTitleAndTruncateSummaryPreserveSurrogatePairs() {
        val emoji = "\uD83D\uDE80" // 🚀 (2 UTF-16 code units)
        val title = "a$emoji" + "b"
        val ellipsized = ellipsizeTitle(title, max = 3)
        assertFalse(ellipsized.any { Character.isHighSurrogate(it) } && ellipsized.count { Character.isLowSurrogate(it) } == 0)
        assertTrue(ellipsized.endsWith("…"))

        val summary = truncateToolCallSummary("  hello\nworld   ", limit = 11)
        assertEquals("hello world", summary)

        val emojiSummary = truncateToolCallSummary("a${emoji}bcdef", limit = 2)
        assertEquals("a…", emojiSummary)
    }
}
