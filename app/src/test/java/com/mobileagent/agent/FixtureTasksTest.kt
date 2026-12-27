package com.mobileagent.agent

import com.mobileagent.agent.tools.RecallHistoryTool
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.net.RequestTracer
import java.io.File
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 固定任务测试夹具 T01–T07（1.23.32 任务四/五）。
 *
 * 每个任务都是可重复执行的剧本：ScriptedClient 回放固定模型行为，FixtureTool 回放固定
 * 工具结果——不依赖真实供应商与网络。全部断言基于实际构造的请求与落库结果，
 * 结果统一记入 [FixtureTaskResult]，可用于后续版本对比。
 */
class FixtureTasksTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() {
        FixtureRunRegistry.clear()
        RequestTracer.clear()
    }

    // ---------- T01 普通问答 ----------

    @Test
    fun `T01 普通问答`() = runTest {
        val result = t01BasicChat()
        assertTrue(result.success)
        assertEquals(1.0, result.score, 0.0)
        assertEquals(0, result.toolRounds)
    }

    internal suspend fun t01BasicChat(): FixtureTaskResult = runTestBody {
        val client = ScriptedClient(listOf(ScriptedRound("答案是 2")))
        val messageDao = FixtureMessageDao()
        val runner = fixtureRunner(messageDao = messageDao, client = client)
        val events = runner.run(1L, "1+1 等于几？", fixtureSettings(), personaPrompt = null).toList()

        val request = client.requests.single()
        val paramsOk = request.temperature != null &&
            request.stream &&
            request.tools == null &&
            request.reasoningEffort == null
        val answered = messageDao.messages.any { it.role == "assistant" && it.content.contains("2") }
        FixtureTaskResult(
            taskId = "T01", taskName = "普通问答", provider = "openai", model = "gpt-4o-mini",
            requestMode = if (request.stream) "streaming" else "non_streaming",
            keyParams = mapOf(
                "temperature" to "${request.temperature}",
                "tools" to "${request.tools?.size ?: 0}",
                "reasoning_effort" to (request.reasoningEffort ?: "<none>")
            ),
            success = paramsOk && answered, toolCalled = false, toolRounds = 0,
            score = if (paramsOk && answered) 1.0 else 0.0,
            failureReason = if (paramsOk && answered) null else "参数或回答不符合预期"
        )
    }

    // ---------- T02 复杂推理 ----------

    @Test
    fun `T02 复杂推理`() = runTest {
        val result = t02Reasoning()
        assertTrue(result.success)
        assertEquals("high", result.keyParams["reasoning_effort"])
    }

    internal suspend fun t02Reasoning(): FixtureTaskResult = runTestBody {
        val client = ScriptedClient(
            listOf(ScriptedRound("分三步：先…再…最后…。结论：42", reasoning = "逐步拆解中"))
        )
        val messageDao = FixtureMessageDao()
        val runner = fixtureRunner(messageDao = messageDao, client = client)
        runner.run(
            1L, "一个复杂的多步推理问题", fixtureSettings(thinkingLevel = ThinkingLevel.HIGH),
            personaPrompt = null
        ).toList()

        val request = client.requests.single()
        val effortOk = request.reasoningEffort == "high"
        val complete = messageDao.messages.any { it.role == "assistant" && it.content.contains("42") }
        FixtureTaskResult(
            taskId = "T02", taskName = "复杂推理", provider = "openai", model = "gpt-4o-mini",
            requestMode = "streaming",
            keyParams = mapOf("reasoning_effort" to (request.reasoningEffort ?: "<none>")),
            success = effortOk && complete, toolCalled = false, toolRounds = 0,
            score = (if (effortOk) 0.5 else 0.0) + (if (complete) 0.5 else 0.0),
            failureReason = if (effortOk && complete) null else "effort 未按档位生效或回答不完整"
        )
    }

    // ---------- T03 多文件代码理解 ----------

    @Test
    fun `T03 多文件代码理解`() = runTest {
        val result = t03MultiFile()
        assertTrue(result.success)
    }

    internal suspend fun t03MultiFile(): FixtureTaskResult = runTestBody {
        val fileA = folder.newFile("AuthService.kt").apply {
            writeText("class AuthService { val marker = \"ALPHA-9A3F\" }")
        }
        val fileB = folder.newFile("UserRepo.kt").apply {
            writeText("class UserRepo { val marker = \"BETA-7C2D\" }")
        }
        val client = ScriptedClient(listOf(ScriptedRound("两个文件的关联是 A 调 B")))
        val runner = fixtureRunner(client = client)
        runner.run(
            1L, "分析这两个文件的关联",
            fixtureSettings(),
            personaPrompt = null,
            attachments = listOf(
                Attachment(path = fileA.absolutePath, name = "AuthService.kt", mime = "text/plain", kind = Attachment.KIND_TEXT),
                Attachment(path = fileB.absolutePath, name = "UserRepo.kt", mime = "text/plain", kind = Attachment.KIND_TEXT)
            )
        ).toList()

        val request = client.requests.single()
        val flattened = request.flattenedContent()
        val bothFiles = flattened.contains("ALPHA-9A3F") && flattened.contains("BETA-7C2D")
        FixtureTaskResult(
            taskId = "T03", taskName = "多文件代码理解", provider = "openai", model = "gpt-4o-mini",
            requestMode = "streaming",
            keyParams = mapOf("attachments" to "2", "both_files_in_request" to "$bothFiles"),
            success = bothFiles, toolCalled = false, toolRounds = 0,
            score = if (bothFiles) 1.0 else 0.0,
            failureReason = if (bothFiles) null else "两个附件未同时进入请求正文"
        )
    }

    // ---------- T04 多轮工具调用 ----------

    @Test
    fun `T04 多轮工具调用`() = runTest {
        val result = t04ToolLoop()
        assertTrue(result.success)
        assertEquals(1, result.toolRounds)
    }

    internal suspend fun t04ToolLoop(): FixtureTaskResult = runTestBody {
        val tool = FixtureTool("lookup", resultText = "ok:weather=sunny")
        val client = ScriptedClient(
            listOf(
                ScriptedRound("", toolCalls = listOf(toolCall("c1", "lookup", """{"q":"weather"}"""))),
                ScriptedRound("今天晴天")
            )
        )
        val runner = fixtureRunner(tools = listOf(tool), client = client)
        val events = runner.run(
            1L, "查下天气", fixtureSettings(enabled = arrayOf("lookup"), maxRounds = 4),
            personaPrompt = null
        ).toList()

        val twoRounds = client.requests.size == 2
        val resultRoundTripped = client.requests[1].messages
            .any { it.role == "tool" && ((it.content as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "").contains("ok:weather") }
        val executed = tool.invocations == 1
        val finished = client.requests.size >= 2
        FixtureTaskResult(
            taskId = "T04", taskName = "多轮工具调用", provider = "openai", model = "gpt-4o-mini",
            requestMode = "streaming",
            keyParams = mapOf("requests" to "${client.requests.size}", "tool_rounds" to "1"),
            success = twoRounds && resultRoundTripped && executed,
            toolCalled = true, toolRounds = 1,
            score = (if (twoRounds) 0.4 else 0.0) + (if (resultRoundTripped) 0.4 else 0.0) + (if (executed) 0.2 else 0.0),
            failureReason = if (twoRounds && resultRoundTripped && executed) null else "工具调用协议未按两轮往返"
        )
    }

    // ---------- T05 长上下文回忆 ----------

    @Test
    fun `T05 长上下文回忆`() = runTest {
        val result = t05LongContextRecall()
        assertTrue(result.success)
    }

    internal suspend fun t05LongContextRecall(): FixtureTaskResult = runTestBody {
        val messageDao = FixtureMessageDao()
        val longText = buildString {
            append("开头标记 START-MARK。")
            repeat(1200) { i -> append("历史段落第 ${i} 行内容，用于撑长上下文。\n") }
            append("结尾标记 END-MARK。")
        }
        val targetId = messageDao.insert(
            MessageEntity(
                sessionId = 1L, role = ROLE_USER, content = longText,
                toolCallsJson = null, toolCallId = null, name = null, model = null,
                status = STATUS_OK, createdAt = 1L
            )
        )
        val tool = RecallHistoryTool(messageDao, sessionIdProvider = { 1L }, summaryUpToIdProvider = { null })

        // 分块读取：0/6000/12000，每块 6000 字符。正文捕获锚定到尾部的「\n\n[」提示块，
        // 避免正文自身含空行时被非贪婪匹配提前截断。
        val chunkRegex = Regex("""原文片段（字符 (\d+)–(\d+)/(\d+)）：\n([\s\S]*?)\n\n\[""", RegexOption.DOT_MATCHES_ALL)
        val reassembled = StringBuilder()
        val bounds = mutableListOf<Pair<Int, Int>>()
        var offset = 0
        var guard = 0
        while (offset < longText.length && guard < 20) {
            guard++
            val chunkResult = tool.invoke(
                buildJsonObject {
                    put("message_id", targetId)
                    put("offset", offset)
                    put("max_chars", 6_000)
                }
            )
            assertFalse("分块读取不应报错：${chunkResult.text.take(80)}", chunkResult.isError)
            val match = chunkRegex.find(chunkResult.text)!!
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt()
            bounds += start to end
            reassembled.append(match.groupValues[4])
            offset = end
        }

        val noLoss = reassembled.toString() == longText
        val contiguous = bounds.zipWithNext().all { (a, b) -> a.second == b.first } && bounds.first().first == 0

        // 查询模式：能检索到早期消息
        val searchResult = tool.invoke(buildJsonObject { put("query", "START-MARK") })
        val searchable = !searchResult.isError && searchResult.text.contains("msg#")

        // 会话隔离：别的会话读不到
        val otherSessionId = messageDao.insert(
            MessageEntity(
                sessionId = 2L, role = ROLE_USER, content = "别的会话",
                toolCallsJson = null, toolCallId = null, name = null, model = null,
                status = STATUS_OK, createdAt = 2L
            )
        )
        val crossRead = tool.invoke(buildJsonObject { put("message_id", otherSessionId) })
        val isolated = crossRead.isError

        FixtureTaskResult(
            taskId = "T05", taskName = "长上下文回忆", provider = "builtin", model = "recall_history",
            requestMode = "direct_tool",
            keyParams = mapOf("total_chars" to "${longText.length}", "chunks" to "${bounds.size}"),
            success = noLoss && contiguous && searchable && isolated,
            toolCalled = true, toolRounds = bounds.size,
            score = (if (noLoss) 0.5 else 0.0) + (if (contiguous) 0.2 else 0.0) + (if (searchable) 0.2 else 0.0) + (if (isolated) 0.1 else 0.0),
            failureReason = buildString {
                if (!noLoss) append("分块重组有丢失或重复；")
                if (!contiguous) append("分块边界不连续；")
                if (!searchable) append("检索未命中早期消息；")
                if (!isolated) append("跨会话读取未被拒绝")
            }.ifBlank { null }
        )
    }

    // ---------- T06 附件分析 ----------

    @Test
    fun `T06 附件分析`() = runTest {
        val result = t06AttachmentModality()
        assertTrue(result.success)
    }

    internal suspend fun t06AttachmentModality(): FixtureTaskResult = runTestBody {
        val imageFile = folder.newFile("shot.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)) }
        val imageAttachment = Attachment(
            path = imageFile.absolutePath, name = "shot.png", mime = "image/png", kind = Attachment.KIND_IMAGE
        )
        val tool = FixtureTool("scan", resultText = "scan done", resultAttachments = listOf(imageAttachment))

        // 视觉开启：图片作为 image_url 进入请求
        val visionClient = ScriptedClient(
            listOf(
                ScriptedRound("", toolCalls = listOf(toolCall("c1", "scan", "{}"))),
                ScriptedRound("图里有只猫")
            )
        )
        fixtureRunner(tools = listOf(tool), client = visionClient).run(
            1L, "看看图里有什么", fixtureSettings(enabled = arrayOf("scan"), deviceVision = true),
            personaPrompt = null
        ).toList()
        val visionRequest = visionClient.requests[1]
        val imageSent = visionRequest.messages.any { it.content.toString().contains("image_url") }

        // 视觉关闭：不发送 image_url
        val noVisionClient = ScriptedClient(
            listOf(
                ScriptedRound("", toolCalls = listOf(toolCall("c1", "scan", "{}"))),
                ScriptedRound("看不到图")
            )
        )
        fixtureRunner(tools = listOf(tool), client = noVisionClient).run(
            1L, "看看图里有什么", fixtureSettings(enabled = arrayOf("scan"), deviceVision = false),
            personaPrompt = null
        ).toList()
        val noVisionRequest = noVisionClient.requests[1]
        val imageBlocked = noVisionRequest.messages.none { it.content.toString().contains("image_url") }

        FixtureTaskResult(
            taskId = "T06", taskName = "附件分析", provider = "openai", model = "gpt-4o-mini",
            requestMode = "streaming",
            keyParams = mapOf("vision_on_image_url" to "$imageSent", "vision_off_image_url" to "$imageBlocked"),
            success = imageSent && imageBlocked, toolCalled = true, toolRounds = 1,
            score = (if (imageSent) 0.5 else 0.0) + (if (imageBlocked) 0.5 else 0.0),
            failureReason = if (imageSent && imageBlocked) null else "图片模态门控不符合 deviceVision 设置"
        )
    }

    // ---------- T07 非流式工具调用 ----------

    @Test
    fun `T07 非流式工具调用`() = runTest {
        val result = t07NonStreamTools()
        assertTrue(result.success)
    }

    internal suspend fun t07NonStreamTools(): FixtureTaskResult = runTestBody {
        val tool = FixtureTool("calc", resultText = "ok:result=6")
        val client = ScriptedClient(
            listOf(
                ScriptedRound("", toolCalls = listOf(toolCall("c1", "calc", """{"expr":"2*3"}"""))),
                ScriptedRound("计算结果是 6")
            )
        )
        val messageDao = FixtureMessageDao()
        fixtureRunner(messageDao = messageDao, tools = listOf(tool), client = client).run(
            1L, "算一下 2*3",
            fixtureSettings(enabled = arrayOf("calc"), stream = false),
            personaPrompt = null
        ).toList()

        val nonStream = client.requests.all { !it.stream }
        val twoRounds = client.requests.size == 2
        val resultRoundTripped = client.requests[1].messages
            .any { it.role == "tool" && ((it.content as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "").contains("ok:result=6") }
        val executed = tool.invocations == 1
        val answered = messageDao.messages.any { it.role == "assistant" && it.content.contains("6") }
        FixtureTaskResult(
            taskId = "T07", taskName = "非流式工具调用", provider = "openai", model = "gpt-4o-mini",
            requestMode = "non_streaming",
            keyParams = mapOf("requests" to "${client.requests.size}", "stream" to "false"),
            success = nonStream && twoRounds && resultRoundTripped && executed && answered,
            toolCalled = true, toolRounds = 1,
            score = (if (nonStream) 0.2 else 0.0) + (if (twoRounds) 0.2 else 0.0) +
                (if (resultRoundTripped) 0.3 else 0.0) + (if (executed) 0.1 else 0.0) + (if (answered) 0.2 else 0.0),
            failureReason = buildString {
                if (!nonStream) append("存在流式请求；")
                if (!twoRounds) append("请求数=${client.requests.size}≠2；")
                if (!resultRoundTripped) append("工具结果未回传到第二轮；")
                if (!executed) append("工具未执行(${tool.invocations}次)；")
                if (!answered) append("未生成含结果的最终回答")
            }.ifBlank { null }
        )
    }

    // ---------- 统一报告 ----------

    @Test
    fun `统一结果结构与全任务报告`() = runTest {
        val results = listOf(
            t01BasicChat(), t02Reasoning(), t03MultiFile(), t04ToolLoop(),
            t05LongContextRecall(), t06AttachmentModality(), t07NonStreamTools()
        )
        assertEquals(listOf("T01", "T02", "T03", "T04", "T05", "T06", "T07"), results.map { it.taskId })
        val report = FixtureRunRegistry.renderReport()
        assertTrue(report.contains("T01") && report.contains("T07"))
        // 结构可序列化（后续版本对比用）
        val json = Json { encodeDefaults = true }
        val encoded = json.encodeToString(FixtureTaskResult.serializer(), results.first())
        assertTrue(encoded.contains("\"taskId\":\"T01\""))
        assertTrue(encoded.contains("\"success\""))
    }
}

/** 把 runTest 内执行的夹具体统一包一层：结果自动登记进运行报告表。 */
private inline fun runTestBody(block: () -> FixtureTaskResult): FixtureTaskResult =
    block().also { FixtureRunRegistry.record(it) }
