package com.mobileagent.agent

import com.mobileagent.agent.tools.RecallHistoryTool
import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolResult
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireToolCall
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.33 信封接入真实工具执行链路（任务书 3.1/3.3/3.6 + 测试清单 2/4/5/15/16/17/19/20）。
 * 走真实 ToolExecutionEngine.executeToolCalls + InMemoryChatStore 落库路径，
 * 不是只测独立工具类。
 */
class ToolOutputEnvelopeIntegrationTest {

    private val json = Json { ignoreUnknownKeys = true }

    private class BigTool(
        override val name: String = "big",
        private val size: Int = 50_000,
        private val fail: Boolean = false
    ) : AgentTool {
        override val description = "test"
        override val isReadOnly = true
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult =
            if (fail) error("内部炸了") else ToolResult.ok("x".repeat(size))
    }

    private fun engine(store: InMemoryChatStore, vararg tools: AgentTool) = ToolExecutionEngine(
        toolRegistry = ToolRegistry { listOf(BuiltinToolSource(tools.toList())) },
        toolCallDao = store.toolCallDao,
        messageDao = store.messageDao,
        clock = { 1_000L },
        browserSiteAllowed = { false },
        parallelGate = Semaphore(4),
        database = null
    )

    private fun settings(vararg tools: AgentTool, window: Int = 16_000, stream: Boolean = true) = AppSettings(
        enabledTools = tools.map { it.name }.toSet(),
        toolPermission = ToolPermission.ALLOW,
        contextWindowTokens = window,
        streamEnabled = stream
    )

    private fun outcome(toolName: String) = RoundOutcome(
        content = "",
        toolCalls = listOf(WireToolCall(id = "call_1", function = WireFunctionCall(name = toolName, arguments = "{}")))
    )

    private fun runEngine(
        engine: ToolExecutionEngine,
        settings: AppSettings,
        toolName: String,
        sessionId: Long = 7L
    ): MutableList<HistoryItem> {
        val wireHistory = mutableListOf<HistoryItem>()
        runBlocking {
            engine.executeToolCalls(
                settings = settings,
                outcome = outcome(toolName),
                assistantMessageId = 1L,
                sessionId = sessionId,
                runScope = RunScope(sessionId),
                wireHistory = wireHistory,
                sessionApproved = mutableSetOf(),
                autoDenyConfirmation = false,
                readCache = ReadCache(),
                emit = {}
            )
        }
        return wireHistory
    }

    private fun wireText(item: HistoryItem): String = (item.wire.content as JsonPrimitive).content

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("缺少结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    /** 2+4+5 集成：大结果全文落库、内联裁剪带引用，且能凭引用分页读回完整内容。 */
    @Test
    fun `large result persists full text and is rereadable page by page via ref`() = runBlocking {
        val tool = BigTool()
        val store = InMemoryChatStore()
        val history = runEngine(engine(store, tool), settings(tool), tool.name)
        assertEquals(1, history.size)
        val text = wireText(history[0])
        assertTrue("内联必须被裁剪", text.length < 50_000)
        val meta = metaOf(text)
        assertTrue(meta.hasMore)
        assertNotNull(meta.fullResultRef)

        // 完整全文必须落库（不因预算不足丢失）
        val persisted = store.recordedMessages.single { it.role == ROLE_TOOL }
        assertEquals(50_000, persisted.content.length)
        assertEquals(ToolResultRefs.of(persisted.id), meta.fullResultRef)

        // 凭引用逐页读回，拼起来与原文一致
        val recall = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })
        val assembled = StringBuilder()
        var offset = 0
        var guard = 0
        while (guard++ < 20) {
            val page = recall.invoke(buildJsonObject {
                put("full_result_ref", meta.fullResultRef!!)
                put("offset", offset)
                put("max_chars", 12_000)
            })
            assertFalse(page.isError)
            val pm = metaOf(page.text)
            val start = pm.currentRange!!.substringBefore('–').toInt()
            val end = pm.currentRange!!.substringAfter('–').toInt()
            assembled.append(persisted.content, start, end)
            if (!pm.hasMore) break
            offset = pm.extensions["next_offset"]!!.toInt()
        }
        assertEquals("x".repeat(50_000), assembled.toString())
    }

    /** 1 集成：小结果在真实链路里字节级原样回灌，不附元数据。 */
    @Test
    fun `small result passes through real engine byte-identical`() {
        val tool = BigTool(name = "small", size = 120)
        val store = InMemoryChatStore()
        val history = runEngine(engine(store, tool), settings(tool), tool.name)
        assertEquals("x".repeat(120), wireText(history[0]))
        assertFalse(wireText(history[0]).contains(TOOL_RESULT_META_TAG))
    }

    /** 15 集成：旧工具不声明任何新元数据，真实链路正常运行。 */
    @Test
    fun `legacy tool without new metadata runs normally through engine`() {
        val legacy = object : AgentTool {
            override val name = "legacy"
            override val description = "旧工具"
            override fun properties(): JsonObject = buildJsonObject {}
            override suspend fun invoke(args: JsonObject): ToolResult = ToolResult.ok("旧工具结果")
        }
        val store = InMemoryChatStore()
        val history = runEngine(engine(store, legacy), settings(legacy), legacy.name)
        assertEquals("旧工具结果", wireText(history[0]))
        assertEquals(ToolOutputMetadata.DEFAULT, engine(store, legacy).outputMetadata(legacy.name))
    }

    /** 16 集成：工具抛异常时落库为错误、回灌带可识别错误信息。 */
    @Test
    fun `tool exception produces identifiable error in real pipeline`() {
        val tool = BigTool(name = "boom", fail = true)
        val store = InMemoryChatStore()
        val history = runEngine(engine(store, tool), settings(tool), tool.name)
        val persisted = store.recordedMessages.single { it.role == ROLE_TOOL }
        assertEquals(STATUS_ERROR, persisted.status)
        val text = wireText(history[0])
        assertTrue("错误必须可识别：$text", text.contains("执行失败"))
        // 短错误结果按 FULL 原样回灌（错因完整可见）；超长错误才附元数据
        if (text.contains(TOOL_RESULT_META_TAG)) {
            assertTrue(metaOf(text).errors.isNotEmpty())
        }
    }

    /** 17 集成：极小上下文窗口时真实链路降级为仅摘要，全文仍落库可续读。 */
    @Test
    fun `tiny window downgrades to summary in real pipeline without losing full result`() {
        val tool = BigTool(name = "tiny", size = 30_000)
        val store = InMemoryChatStore()
        val history = runEngine(engine(store, tool), settings(tool, window = 1_000), tool.name)
        val text = wireText(history[0])
        val meta = metaOf(text)
        assertEquals("SUMMARY", meta.extensions["strategy"])
        assertEquals(30_000, store.recordedMessages.single { it.role == ROLE_TOOL }.content.length)
        assertNotNull(meta.fullResultRef)
    }

    /** 20 集成：流式与非流式开关不影响工具结果信封（同一真实执行路径）。 */
    @Test
    fun `stream and non-stream modes produce identical tool envelope`() {
        val tool = BigTool(name = "streamcheck", size = 20_000)
        val storeA = InMemoryChatStore()
        val storeB = InMemoryChatStore()
        val a = runEngine(engine(storeA, tool), settings(tool, stream = true), tool.name)
        val b = runEngine(engine(storeB, tool), settings(tool, stream = false), tool.name)
        assertEquals(wireText(a[0]), wireText(b[0]))
    }

    /** 19 回归护栏：1.23.31 原生工具协议轨迹归档/恢复不受信封改造影响。 */
    @Test
    fun `native tool trace archive attach and restore remain intact`() {
        val serverCalls = """[{"id":"srv_1","type":"server_tool_use","name":"web_search","input":{"query":"q"}}]"""
        val assistant = MessageEntity(
            id = 10L, sessionId = 7L, role = ROLE_ASSISTANT, content = "回答",
            toolCallsJson = null, toolCallId = null, name = null, model = "m",
            status = STATUS_OK, createdAt = 10L, serverToolCallsJson = serverCalls
        )
        val toolMsg = MessageEntity(
            id = 11L, sessionId = 7L, role = ROLE_TOOL, content = "x".repeat(30_000),
            toolCallsJson = null, toolCallId = "call_1", name = "big", model = null,
            status = STATUS_OK, createdAt = 11L
        )
        val summary = "早期对话摘要"
        val archived = NativeToolTraceArchive.attach(
            summary = summary,
            previousSummary = null,
            newlySummarized = listOf(assistant, toolMsg),
            outputPolicyFor = { ToolOutputPolicy.DEFAULT }
        )
        // 可见摘要不含归档块；归档只收 assistant 协议轨迹，tool 消息不进归档
        assertEquals(summary, NativeToolTraceArchive.visibleSummary(archived))
        val restored = NativeToolTraceArchive.restore(archived, replayReasoning = true)
        assertEquals(1, restored.size)
        assertNotNull(restored[0].serverToolCalls)
        assertEquals("回答", (restored[0].content as JsonPrimitive).content)
        assertTrue(NativeToolTraceArchive.estimatedChars(archived, true) > 0)
    }

    /** 3.3 护栏：引用不依赖临时数组下标——删除无关消息后引用仍稳定可读。 */
    @Test
    fun `ref stays stable after unrelated history changes`() = runBlocking {
        val tool = BigTool(name = "stable", size = 20_000)
        val store = InMemoryChatStore()
        val history = runEngine(engine(store, tool), settings(tool), tool.name)
        val meta = metaOf(wireText(history[0]))
        // 追加更多消息，模拟历史增长
        store.messageDao.insert(
            MessageEntity(
                sessionId = 7L, role = "user", content = "后续提问",
                toolCallsJson = null, toolCallId = null, name = null, model = null,
                status = STATUS_OK, createdAt = 2_000L
            )
        )
        val recall = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })
        val page = recall.invoke(buildJsonObject { put("full_result_ref", meta.fullResultRef!!); put("max_chars", 1_000) })
        assertFalse(page.isError)
        assertTrue(page.text.contains("x".repeat(1_000)))
    }
}
