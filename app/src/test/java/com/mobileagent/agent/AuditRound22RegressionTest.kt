package com.mobileagent.agent

import com.mobileagent.agent.tools.RunTeamTool
import com.mobileagent.agent.tools.SpawnAgentTool
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolResult
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireToolCall
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Audit Round 22 回归测试：修复子代理/团队仅回传单句摘要导致主会话重复查证的问题。
 */
class AuditRound22RegressionTest {

    private class NoopTokenStatDao : TokenStatDao {
        override suspend fun since(since: Long): List<TokenStatEntity> = emptyList()
        override suspend fun all(): List<TokenStatEntity> = emptyList()
        override suspend fun page(limit: Int, offset: Int): List<TokenStatEntity> = emptyList()
        override suspend fun count(): Int = 0
        override suspend fun insert(stat: TokenStatEntity): Long = 1
        override suspend fun insertAll(items: List<TokenStatEntity>) = Unit
        override suspend fun deleteById(id: Long): Int = 0
        override suspend fun deleteSince(since: Long): Int = 0
        override suspend fun deleteByModel(model: String, since: Long): Int = 0
        override suspend fun deleteByProviderKey(key: String, since: Long): Int = 0
        override suspend fun before(before: Long): List<TokenStatEntity> = emptyList()
        override suspend fun deleteBefore(before: Long): Int = 0
        override suspend fun clear() = Unit
    }

    private class ReadStubTool : AgentTool {
        override val name = "read_file"
        override val description = "读取文件"
        override val isReadOnly = true
        override fun properties(): JsonObject = buildJsonObject {
            putJsonObject("path") { put("type", "string") }
        }
        override suspend fun invoke(args: JsonObject): ToolResult = ToolResult.ok("file content")
    }

    @Test
    fun `buildForParent preserves full multi-sentence conclusions and session ids`() {
        val fullConclusion = "第一句结论：确认存在两处问题。\n第二句依据：SubAgentRunner.kt:624 与 TeamPolicy.kt:133。\n第三句建议：保留完整回传。"
        val report = TeamDigest.buildForParent(
            summary = "代码审计团队",
            members = listOf(
                TeamMemberResult(
                    role = "审计员A",
                    conclusion = fullConclusion,
                    steps = 4,
                    subAgentSessionId = 42L
                ),
                TeamMemberResult(
                    role = "审计员B",
                    conclusion = "部分结果：已核对完前半段",
                    steps = 2,
                    budgetSkipped = true,
                    reason = "预算耗尽",
                    subAgentSessionId = 43L
                )
            )
        )

        assertTrue(report.contains("代码审计团队"))
        assertTrue(report.contains("### [1] 审计员A · 步数 4 · 会话 id：42"))
        assertTrue("第二句和第三句必须完整保留", report.contains("SubAgentRunner.kt:624") && report.contains("第三句建议：保留完整回传。"))
        assertTrue(report.contains("### [2] 审计员B（预算不足·未执行） · 步数 2 · 会话 id：43"))
        assertTrue("预算停止时的已有部分结论也应保留", report.contains("部分结果：已核对完前半段"))
    }

    @Test
    fun `buildForParent truncates long conclusion surrogate-safely with resume hint`() {
        val body = "A".repeat(29) + "\uD83D\uDE80" + "后续内容很长".repeat(10)
        val report = TeamDigest.buildForParent(
            summary = null,
            members = listOf(
                TeamMemberResult(
                    role = "分析员",
                    conclusion = body,
                    steps = 1,
                    subAgentSessionId = 99L
                )
            ),
            maxCharsPerMember = 31
        )

        assertTrue("超长截断时应提示用 resume 追问", report.contains("resume=99"))
        assertFalse("截断结果不得包含孤立高代理项", report.any { Character.isHighSurrogate(it) && report.indexOf(it) == report.length - 1 })
        // 校验不存在未配对的代理项
        for (i in report.indices) {
            if (Character.isHighSurrogate(report[i])) {
                assertTrue("高代理项后必须紧跟低代理项", i + 1 < report.length && Character.isLowSurrogate(report[i + 1]))
            }
        }
    }

    @Test
    fun `summarizeToolCallTarget extracts allowlisted keys and ignores secrets`() {
        assertEquals(
            "app/src/main/SubAgentRunner.kt",
            SubAgentRunner.summarizeToolCallTarget("""{"path":"app/src/main/SubAgentRunner.kt","limit":50}""")
        )
        assertEquals(
            "TeamDigest",
            SubAgentRunner.summarizeToolCallTarget("""{"query":"TeamDigest\n"}""")
        )
        // 不在白名单中的敏感字段不得暴露
        assertEquals(
            "",
            SubAgentRunner.summarizeToolCallTarget("""{"api_key":"sk-secret","password":"123","content":"big body"}""")
        )
        assertEquals("", SubAgentRunner.summarizeToolCallTarget("not-json"))

        // 超长按 60 字符截断且代理对安全
        val longPath = "a".repeat(58) + "\uD83D\uDE00" + "tail"
        val clipped = SubAgentRunner.summarizeToolCallTarget("""{"path":"$longPath"}""")
        assertTrue(clipped.length <= 60)
        assertTrue(clipped.endsWith("…"))
        assertFalse(Character.isHighSurrogate(clipped[clipped.length - 2]))
    }

    @Test
    fun `childSettingsFor appends delivery contract idempotently`() {
        val runner = SubAgentRunner(
            registryProvider = { ToolRegistry { emptyList() } },
            tokenStatDao = NoopTokenStatDao()
        )
        val base = AppSettings(systemPrompt = "你是一名严谨的工程师。")
        val once = runner.childSettingsFor(base)
        assertTrue(once.systemPrompt.contains("你是一名严谨的工程师。"))
        assertTrue(once.systemPrompt.contains(SubAgentRunner.SUBAGENT_DELIVERY_CONTRACT_TAG))

        val twice = runner.childSettingsFor(once)
        assertEquals("重复调用不应重复拼接交付要求", once.systemPrompt, twice.systemPrompt)
    }

    @Test
    fun `run and runTeam include step targets, delivery contract, and multi-sentence findings`() = runTest {
        val capturedSystemPrompts = CopyOnWriteArrayList<String>()
        val roundCounter = AtomicInteger(0)
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                request.messages.firstOrNull { it.role == "system" }?.content?.toString()?.let {
                    capturedSystemPrompts.add(it)
                }
                val task = request.messages.firstOrNull { it.role == "user" }?.content?.toString().orEmpty()
                if (task.contains("单子代理") && roundCounter.getAndIncrement() == 0) {
                    emit(
                        StreamEvent.Completed(
                            "",
                            listOf(
                                WireToolCall(
                                    id = "call_1",
                                    function = WireFunctionCall(
                                        name = "read_file",
                                        arguments = """{"path":"app/src/Foo.kt"}"""
                                    )
                                )
                            ),
                            finishReason = "tool_calls"
                        )
                    )
                } else {
                    emit(
                        StreamEvent.Completed(
                            "第一句结论：检查完成。\n第二句证据：Foo.kt 第 12 行已核实。",
                            emptyList(),
                            finishReason = "stop"
                        )
                    )
                }
            }

            override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
        }

        val runner = SubAgentRunner(
            registryProvider = { ToolRegistry { listOf(BuiltinToolSource(listOf(ReadStubTool()))) } },
            tokenStatDao = NoopTokenStatDao(),
            clientFactory = { _, _, _, _ -> client }
        )
        val settings = AppSettings(
            baseUrl = "https://api.openai.com/v1",
            apiKey = "k",
            providerId = "openai",
            model = "test-model",
            enabledTools = setOf("read_file"),
            toolPermission = ToolPermission.ALLOW
        )

        val singleResult = runner.run("单子代理核查", settings)
        assertTrue("步骤清单应携带工具目标路径：$singleResult", singleResult.contains("1. read_file (app/src/Foo.kt) ✓"))
        assertTrue(
            "子代理系统提示词必须包含交付要求",
            capturedSystemPrompts.any { it.contains(SubAgentRunner.SUBAGENT_DELIVERY_CONTRACT_TAG) }
        )

        val teamResult = runner.runTeam(
            title = "核查团队",
            sharedContext = "",
            members = listOf(TeamMemberSpec(null, "核查成员一")),
            settings = settings
        )
        assertTrue("团队回传给主会话必须保留多句完整依据：$teamResult", teamResult.contains("第二句证据：Foo.kt 第 12 行已核实。"))
    }

    @Test
    fun `RunTeamTool and SpawnAgentTool declare expanded HEAD_TAIL output policies`() {
        val runner = SubAgentRunner(
            registryProvider = { ToolRegistry { emptyList() } },
            tokenStatDao = NoopTokenStatDao()
        )
        val runTeamTool = RunTeamTool(
            runner = runner,
            settingsProvider = { AppSettings() },
            memoriesProvider = { emptyList() }
        )
        val spawnTool = SpawnAgentTool(
            runner = runner,
            settingsProvider = { AppSettings() },
            memoriesProvider = { emptyList() }
        )

        assertEquals(12_000, runTeamTool.outputPolicy.maxInlineChars)
        assertEquals(ToolOutputClipMode.HEAD_TAIL, runTeamTool.outputPolicy.clipMode)
        assertFalse("run_team 描述不应再误导为仅返回一行摘要", runTeamTool.description.contains("一行摘要"))

        assertEquals(10_000, spawnTool.outputPolicy.maxInlineChars)
        assertEquals(ToolOutputClipMode.HEAD_TAIL, spawnTool.outputPolicy.clipMode)
    }
}
