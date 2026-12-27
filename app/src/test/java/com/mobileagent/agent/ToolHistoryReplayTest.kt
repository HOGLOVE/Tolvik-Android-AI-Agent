package com.mobileagent.agent

import com.mobileagent.agent.plugin.PLUGIN_RESULT_SAFETY_CHARS
import com.mobileagent.agent.plugin.PLUGIN_TRUNCATION_NOTICE
import com.mobileagent.agent.tools.RecallHistoryTool
import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.PerfMode
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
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
 * 历史回灌与重启恢复（1.23.33 融合修订版，任务书 Batch 6 / 测试清单
 * 「历史回灌」「重启后恢复」「存储性能」）。
 *
 * 核心不变式：**同一段有序历史 + 同一预算种子 ⇒ 本轮生成与从 DB 重建渲染出
 * 逐字相同的文本**。初版对每条 tool 消息独立按窗口份额渲染、彼此不扣减，
 * 恢复会话时几十条大结果会各自按满额展开，合起来远超窗口。
 */
class ToolHistoryReplayTest {

    private val json = Json { ignoreUnknownKeys = true }

    private class BigTool(override val name: String, private val size: Int) : AgentTool {
        override val description = "回灌测试工具"
        override val isReadOnly = true
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult = ToolResult.ok("r".repeat(size))
    }

    private fun engine(store: InMemoryChatStore, tools: List<AgentTool>) = ToolExecutionEngine(
        toolRegistry = ToolRegistry { listOf(BuiltinToolSource(tools)) },
        toolCallDao = store.toolCallDao,
        messageDao = store.messageDao,
        clock = { 1_000L },
        browserSiteAllowed = { false },
        parallelGate = Semaphore(4),
        database = null
    )

    private fun settings(tools: List<AgentTool>, window: Int = 128_000) = AppSettings(
        enabledTools = tools.map { it.name }.toSet(),
        toolPermission = ToolPermission.ALLOW,
        perfMode = PerfMode.FAST,
        contextWindowTokens = window
    )

    private fun text(item: HistoryItem): String? = (item.wire.content as? JsonPrimitive)?.content

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("缺少结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    /**
     * 跑两轮真实工具调用，落库口径与 AgentRunner 一致：
     * assistant 消息写占位符 + tool_calls，tool 结果写全文。
     */
    private fun runTwoRounds(store: InMemoryChatStore, tools: List<AgentTool>, window: Int): MutableList<HistoryItem> {
        val eng = engine(store, tools)
        val cfg = settings(tools, window)
        val history = mutableListOf<HistoryItem>()
        runBlocking {
            val userId = store.messageDao.insert(
                MessageEntity(
                    sessionId = 7L, role = ROLE_USER, content = "请处理这批数据",
                    toolCallsJson = null, toolCallId = null, name = null, model = null,
                    status = STATUS_OK, createdAt = 1L
                )
            )
            history += HistoryItem(wire = store.messageDao.findById(userId)!!.toWireMessage())
            for (round in 1..2) {
                val calls = tools.mapIndexed { i, t ->
                    WireToolCall(id = "c${round}_$i", function = WireFunctionCall(name = t.name, arguments = "{}"))
                }
                val assistantId = store.messageDao.insert(
                    MessageEntity(
                        sessionId = 7L, role = ROLE_ASSISTANT, content = RUN_PLACEHOLDER_CONTENT,
                        toolCallsJson = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(WireToolCall.serializer()), calls),
                        toolCallId = null, name = null, model = "m", status = STATUS_OK, createdAt = (round * 10).toLong()
                    )
                )
                // 本轮外发：assistant 正文为空（占位符只是 UI 状态）
                history += HistoryItem(
                    wire = com.mobileagent.net.WireMessage(role = ROLE_ASSISTANT, content = null, toolCalls = calls)
                )
                eng.executeToolCalls(
                    settings = cfg,
                    outcome = RoundOutcome(content = "", toolCalls = calls),
                    assistantMessageId = assistantId,
                    sessionId = 7L,
                    runScope = RunScope(7L),
                    wireHistory = history,
                    sessionApproved = mutableSetOf(),
                    autoDenyConfirmation = false,
                    readCache = ReadCache(),
                    emit = {}
                )
            }
        }
        return history
    }

    private fun replay(store: InMemoryChatStore, tools: List<AgentTool>, window: Int): List<HistoryItem> {
        val eng = engine(store, tools)
        val cfg = settings(tools, window)
        val chain = resolveRequestChainContextBudget(cfg)
        return runBlocking {
            replayHistoryItems(
                entities = store.messageDao.bySession(7L),
                replayReasoning = false,
                outputPolicyFor = { eng.outputPolicy(it) },
                envelope = ToolEnvelopeContext(
                    windowTokens = chain.compressionWindowTokens,
                    metadataFor = { eng.outputMetadata(it) }
                ),
                historyBudgetChars = chain.historyChars,
                inputChars = chain.inputChars,
                systemChars = 0,
                toolSchemaChars = toolSchemaChars(eng.toolSchemas(cfg))
            )
        }
    }

    /** 6.1 生成与恢复逐字一致（多轮、多工具、预算收紧场景）。 */
    @Test
    fun `replay renders byte-identical envelopes to the generating round`() {
        val tools = listOf(BigTool("a", 60_000), BigTool("b", 45_000), BigTool("c", 30_000))
        val store = InMemoryChatStore()
        val generated = runTwoRounds(store, tools, window = 128_000)
        val restored = replay(store, tools, window = 128_000)
        assertEquals("消息条数必须一致", generated.size, restored.size)
        generated.indices.forEach { i ->
            assertEquals("第 $i 条正文必须逐字一致", text(generated[i]), text(restored[i]))
            assertEquals(generated[i].wire.role, restored[i].wire.role)
            assertEquals(generated[i].wire.toolCallId, restored[i].wire.toolCallId)
        }
    }

    /** 6.2 极小窗口下同样一致：恢复不得把本轮截短的结果重新展开。 */
    @Test
    fun `replay under tight budget does not re-expand truncated results`() {
        val tools = listOf(BigTool("a", 80_000), BigTool("b", 80_000), BigTool("c", 80_000), BigTool("d", 80_000))
        val store = InMemoryChatStore()
        val generated = runTwoRounds(store, tools, window = 1_000)
        val restored = replay(store, tools, window = 1_000)
        assertEquals(generated.size, restored.size)
        generated.indices.forEach { i ->
            assertEquals("第 $i 条必须一致", text(generated[i]), text(restored[i]))
        }
        val restoredToolChars = restored.filter { it.wire.role == ROLE_TOOL }.sumOf { text(it)!!.length }
        val fullChars = store.recordedMessages.filter { it.role == ROLE_TOOL }.sumOf { it.content.length }
        assertTrue("恢复后不得整段重新注入：$restoredToolChars vs $fullChars", restoredToolChars < fullChars / 10)
    }

    /** 6.3 恢复后引用仍可用：按回灌里的 full_result_ref 能逐页读回全文。 */
    @Test
    fun `refs remain usable after replay and pages reassemble`() = runBlocking {
        val tools = listOf(BigTool("a", 50_000))
        val store = InMemoryChatStore()
        runTwoRounds(store, tools, window = 128_000)
        val restored = replay(store, tools, window = 128_000)
        val toolItem = restored.first { it.wire.role == ROLE_TOOL }
        val meta = metaOf(text(toolItem)!!)
        val ref = meta.fullResultRef
        assertNotNull("恢复后引用不得丢失", ref)
        val recall = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })
        val assembled = StringBuilder()
        var offset = 0
        var guard = 0
        while (guard++ < 20) {
            val page = recall.invoke(buildJsonObject {
                put("full_result_ref", ref!!)
                put("offset", offset)
                put("max_chars", 12_000)
            })
            assertFalse(page.isError)
            val pm = metaOf(page.text)
            val start = pm.currentRange!!.substringBefore('–').toInt()
            val end = pm.currentRange!!.substringAfter('–').toInt()
            assembled.append("r".repeat(end - start))
            if (!pm.hasMore) break
            offset = pm.extensions["next_offset"]!!.toInt()
        }
        assertEquals(50_000, assembled.length)
    }

    /** 6.4 重启/切换会话不得串线：引用与会话绑定，别的会话读不到。 */
    @Test
    fun `session switch does not cross wire refs`() = runBlocking {
        val tools = listOf(BigTool("a", 30_000))
        val store = InMemoryChatStore()
        runTwoRounds(store, tools, window = 128_000)
        val restored = replay(store, tools, window = 128_000)
        val ref = metaOf(text(restored.first { it.wire.role == ROLE_TOOL })!!).fullResultRef!!
        // 另一个会话的读取器
        val other = RecallHistoryTool(store.messageDao, sessionIdProvider = { 99L })
        val refused = other.invoke(buildJsonObject { put("full_result_ref", ref) })
        assertTrue(refused.isError)
        assertFalse(refused.text.contains("rrrr"))
        // 原会话仍可读
        val mine = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })
        assertFalse(mine.invoke(buildJsonObject { put("full_result_ref", ref); put("max_chars", 100) }).isError)
    }

    /** 6.5 回灌只发信封：DB 全文不被改写，也不被整段塞回上下文。 */
    @Test
    fun `replay keeps full text in storage and never re-injects it`() {
        val tools = listOf(BigTool("a", 120_000), BigTool("b", 90_000))
        val store = InMemoryChatStore()
        runTwoRounds(store, tools, window = 128_000)
        val restored = replay(store, tools, window = 128_000)
        val persisted = store.recordedMessages.filter { it.role == ROLE_TOOL }
        assertEquals(4, persisted.size)
        assertTrue(persisted.all { it.content.length >= 90_000 })
        restored.filter { it.wire.role == ROLE_TOOL }.forEach {
            assertTrue("单条回灌不得等于全文", text(it)!!.length < 90_000)
            assertTrue("必须带结构化摘要", text(it)!!.contains(TOOL_RESULT_META_TAG))
        }
    }

    /** 6.6 回灌预算种子与本轮同口径：系统段与 schema 同样扣减。 */
    @Test
    fun `replay budget accounts for system prompt and tool schemas`() {
        val tools = listOf(BigTool("a", 200_000), BigTool("b", 200_000))
        val store = InMemoryChatStore()
        runTwoRounds(store, tools, window = 128_000)
        val eng = engine(store, tools)
        val cfg = settings(tools, 128_000)
        val chain = resolveRequestChainContextBudget(cfg)
        val schemaChars = toolSchemaChars(eng.toolSchemas(cfg))
        fun replayWith(systemChars: Int): Int = runBlocking {
            replayHistoryItems(
                entities = store.messageDao.bySession(7L),
                replayReasoning = false,
                outputPolicyFor = { eng.outputPolicy(it) },
                envelope = ToolEnvelopeContext(chain.compressionWindowTokens, { eng.outputMetadata(it) }),
                historyBudgetChars = chain.historyChars,
                inputChars = chain.inputChars,
                systemChars = systemChars,
                toolSchemaChars = schemaChars
            ).filter { it.wire.role == ROLE_TOOL }.sumOf { text(it)!!.length }
        }
        val lean = replayWith(0)
        // 1.23.34：输出预留改由统一元数据解析（目录/Provider 的 max_output_tokens 参与），
        // 输入额度随之动态变化——重系统段占用按实际 inputChars 派生，不再写死旧口径的 185K。
        val heavy = replayWith((chain.inputChars - 2_000).coerceAtLeast(0))
        assertTrue("系统段占用越大，回灌交付必须越小：$lean vs $heavy", heavy < lean)
    }

    /** 6.7 助手占位符不得在恢复后变成正文（本轮 content 为 null）。 */
    @Test
    fun `assistant placeholder is not replayed as content`() {
        val tools = listOf(BigTool("a", 1_000))
        val store = InMemoryChatStore()
        runTwoRounds(store, tools, window = 128_000)
        val restored = replay(store, tools, window = 128_000)
        restored.filter { it.wire.role == ROLE_ASSISTANT }.forEach {
            assertEquals("占位符不得外发", null, text(it))
            assertNotNull(it.wire.toolCalls)
        }
    }

    /** 6.8 纯函数口径保持不变：不带分配器的信封渲染仍与初版一致（轨迹归档路径）。 */
    @Test
    fun `envelope context without ledger keeps legacy pure rendering`() {
        val text = "z".repeat(40_000)
        val a = renderToolResultEnvelope(text, false, fullResultRef = "msg#1", windowTokens = 16_000)
        val b = renderToolResultEnvelope(text, false, fullResultRef = "msg#1", windowTokens = 16_000)
        assertEquals(a.text, b.text)
        val viaContext = com.mobileagent.model.MessageEntity(
            id = 1L, sessionId = 7L, role = ROLE_TOOL, content = text,
            toolCallsJson = null, toolCallId = "c1", name = "a", model = null,
            status = STATUS_OK, createdAt = 1L
        ).toWireMessage(false, ToolOutputPolicy.DEFAULT, ToolEnvelopeContext(16_000))
        assertEquals(a.text, (viaContext.content as JsonPrimitive).content)
    }

    /** 二次完善 Batch 7：消息删除后，回灌里的引用与游标必须安全过期。 */
    @Test
    fun `deleted message invalidates refs and cursors after replay`() = runBlocking {
        val tools = listOf(BigTool("a", 50_000))
        val store = InMemoryChatStore()
        runTwoRounds(store, tools, window = 128_000)
        val restored = replay(store, tools, window = 128_000)
        val ref = metaOf(text(restored.first { it.wire.role == ROLE_TOOL })!!).fullResultRef!!
        val recall = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })
        val first = recall.invoke(buildJsonObject { put("full_result_ref", ref); put("max_chars", 3_000) })
        assertFalse(first.isError)
        val cursor = metaOf(first.text).extensions["next_cursor"]!!
        val messageId = ref.removePrefix("msg#").toLong()
        store.messageDao.deleteFrom(7L, messageId)
        val byRef = recall.invoke(buildJsonObject { put("full_result_ref", ref) })
        assertTrue(byRef.isError)
        assertTrue(byRef.text.contains("已过期或不存在"))
        val byCursor = recall.invoke(buildJsonObject { put("full_result_ref", ref); put("cursor", cursor) })
        assertTrue(byCursor.isError)
        assertTrue(byCursor.text.contains("已过期或不存在"))
    }

    /** 二次完善 Batch 7：整个会话删除后，所有引用失效，恢复得到空历史而不是崩溃。 */
    @Test
    fun `deleted session invalidates every ref and restores empty`() = runBlocking {
        val tools = listOf(BigTool("a", 40_000), BigTool("b", 40_000))
        val store = InMemoryChatStore()
        runTwoRounds(store, tools, window = 128_000)
        val restored = replay(store, tools, window = 128_000)
        val refs = restored.filter { it.wire.role == ROLE_TOOL }.map { metaOf(text(it)!!).fullResultRef!! }
        assertTrue(refs.isNotEmpty())
        store.messageDao.bySession(7L).forEach { store.messageDao.deleteFrom(7L, it.id) }
        val recall = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })
        refs.forEach { ref ->
            val r = recall.invoke(buildJsonObject { put("full_result_ref", ref) })
            assertTrue("会话删除后引用必须失效：$ref", r.isError)
            assertTrue(r.text.contains("已过期或不存在"))
        }
        val empty = replay(store, tools, window = 128_000)
        assertTrue("会话删除后恢复必须为空", empty.isEmpty())
    }

    /** 二次完善 Batch 7：恢复后继续跑新一轮工具调用，再次恢复仍逐字一致（无重复记账/重复展开）。 */
    @Test
    fun `restore then new tool round stays byte identical`() {
        val tools = listOf(BigTool("a", 40_000))
        val store = InMemoryChatStore()
        runTwoRounds(store, tools, window = 128_000)
        val restored = replay(store, tools, window = 128_000)
        val eng = engine(store, tools)
        val cfg = settings(tools, 128_000)
        val calls = listOf(WireToolCall(id = "c3_0", function = WireFunctionCall(name = "a", arguments = "{}")))
        val history = restored.toMutableList()
        runBlocking {
            val assistantId = store.messageDao.insert(
                MessageEntity(
                    sessionId = 7L, role = ROLE_ASSISTANT, content = RUN_PLACEHOLDER_CONTENT,
                    toolCallsJson = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(WireToolCall.serializer()), calls),
                    toolCallId = null, name = null, model = "m", status = STATUS_OK, createdAt = 30L
                )
            )
            history += HistoryItem(
                wire = com.mobileagent.net.WireMessage(role = ROLE_ASSISTANT, content = null, toolCalls = calls)
            )
            eng.executeToolCalls(
                settings = cfg,
                outcome = RoundOutcome(content = "", toolCalls = calls),
                assistantMessageId = assistantId,
                sessionId = 7L,
                runScope = RunScope(7L),
                wireHistory = history,
                sessionApproved = mutableSetOf(),
                autoDenyConfirmation = false,
                readCache = ReadCache(),
                emit = {}
            )
        }
        val restoredAgain = replay(store, tools, window = 128_000)
        assertEquals(history.size, restoredAgain.size)
        history.indices.forEach { i ->
            assertEquals("恢复后继续运行再恢复，第 $i 条必须逐字一致", text(history[i]), text(restoredAgain[i]))
        }
    }

    /** 二次完善 Batch 7：截断的插件结果落库后恢复——带截断警告、绝不重新展开、两次恢复逐字一致。 */
    @Test
    fun `truncated result restore warns and never re-expands`() {
        val store = InMemoryChatStore()
        val capped = "t".repeat(PLUGIN_RESULT_SAFETY_CHARS - PLUGIN_TRUNCATION_NOTICE.length) + PLUGIN_TRUNCATION_NOTICE
        val calls = listOf(WireToolCall(id = "c1", function = WireFunctionCall(name = "plugin_x", arguments = "{}")))
        runBlocking {
            store.messageDao.insert(
                MessageEntity(
                    sessionId = 7L, role = ROLE_USER, content = "跑插件",
                    toolCallsJson = null, toolCallId = null, name = null, model = null, status = STATUS_OK, createdAt = 1L
                )
            )
            store.messageDao.insert(
                MessageEntity(
                    sessionId = 7L, role = ROLE_ASSISTANT, content = RUN_PLACEHOLDER_CONTENT,
                    toolCallsJson = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(WireToolCall.serializer()), calls),
                    toolCallId = null, name = null, model = "m", status = STATUS_OK, createdAt = 2L
                )
            )
            store.messageDao.insert(
                MessageEntity(
                    sessionId = 7L, role = ROLE_TOOL, content = capped,
                    toolCallsJson = null, toolCallId = "c1", name = "plugin_x", model = null, status = STATUS_OK, createdAt = 3L
                )
            )
        }
        val tools = listOf(BigTool("plugin_x", 10))
        val restored = replay(store, tools, window = 8_000)
        val toolText = text(restored.first { it.wire.role == ROLE_TOOL })!!
        assertTrue("小窗口恢复不得整段展开截断结果", toolText.length < capped.length)
        val meta = metaOf(toolText)
        assertTrue("恢复侧必须识别截断状态：${meta.warnings}", meta.warnings.any { it.contains("结果不完整") })
        val again = replay(store, tools, window = 8_000)
        assertEquals("两次恢复必须逐字一致", toolText, text(again.first { it.wire.role == ROLE_TOOL }))
    }

    /**
     * 6.9 回灌侧恢复通道与生成侧同口径（1.24.6）。
     *
     * 原先 replayHistoryItems 建账不传 recoveryCallsPerRound（默认 0）⇒ 回灌时
     * recoveryLeft=0、allowRecovery 形同失效：上一轮生成侧按恢复通道交付了全文，
     * 下一轮从 DB 重建却按主预算分配，主预算被历史吃满时只剩「可用 recall_history
     * 分页读取」，模型照着再调一次，多轮重复取回同一段内容。
     */
    @Test
    fun `replay keeps recovery channel for recovery-capable tool under exhausted budget`() = runBlocking {
        val big = "r".repeat(6_000)
        val calls = listOf(WireToolCall(id = "c1", function = WireFunctionCall(name = "recall_history", arguments = "{}")))
        fun storeWith(name: String): InMemoryChatStore {
            val s = InMemoryChatStore()
            runBlocking {
                s.messageDao.insert(
                    MessageEntity(
                        sessionId = 7L, role = ROLE_USER, content = "查一下完整输出",
                        toolCallsJson = null, toolCallId = null, name = null, model = null,
                        status = STATUS_OK, createdAt = 1L
                    )
                )
                s.messageDao.insert(
                    MessageEntity(
                        sessionId = 7L, role = ROLE_ASSISTANT, content = RUN_PLACEHOLDER_CONTENT,
                        toolCallsJson = json.encodeToString(
                            kotlinx.serialization.builtins.ListSerializer(WireToolCall.serializer()), calls
                        ),
                        toolCallId = null, name = null, model = "m", status = STATUS_OK, createdAt = 2L
                    )
                )
                s.messageDao.insert(
                    MessageEntity(
                        sessionId = 7L, role = ROLE_TOOL, content = big,
                        toolCallsJson = null, toolCallId = "c1", name = name, model = null,
                        status = STATUS_OK, createdAt = 3L
                    )
                )
            }
            return s
        }
        fun replayWith(name: String, policy: ToolOutputPolicy): String = runBlocking {
            replayHistoryItems(
                entities = storeWith(name).messageDao.bySession(7L),
                replayReasoning = false,
                outputPolicyFor = { policy },
                envelope = ToolEnvelopeContext(windowTokens = 128_000),
                // 历史预算吃满：主预算为 0，只剩协议池
                historyBudgetChars = 100,
                inputChars = 0,
                systemChars = 0,
                toolSchemaChars = 0
            ).first { it.wire.role == ROLE_TOOL }.let { text(it)!! }
        }
        val recovering = ToolOutputPolicy(
            maxInlineChars = 12_000, deliveryMaxInlineChars = 12_000, recoveryChars = 12_000
        )
        val plain = ToolOutputPolicy(maxInlineChars = 12_000, deliveryMaxInlineChars = 12_000)
        val withChannel = replayWith("recall_history", recovering)
        val withoutChannel = replayWith("recall_history", plain)
        assertTrue("恢复通道开启时回灌不得落到最短提示：${withChannel.length}", withChannel.length > MIN_DELIVERY_CHARS)
        assertEquals("恢复通道开启时应全额交付原文", big.length, withChannel.length)
        assertTrue("未声明恢复额度时仍应回落最短提示：${withoutChannel.length}", withoutChannel.length <= MIN_DELIVERY_CHARS)
    }
}
