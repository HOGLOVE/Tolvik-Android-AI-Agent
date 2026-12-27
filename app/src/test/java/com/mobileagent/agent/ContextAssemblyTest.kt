package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.SessionEntity
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.WireTool
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/**
 * [ContextAssembly] 的独立回归网（1.23.50 从 `AgentRunner.run` 抽出时补）。
 *
 * 抽出前「算系统段/schema 开销 → 定预算计划 → 压摘要并落库 → 裁剪重建 wire 历史」
 * 只能靠 `run()` 的集成测试间接命中，出错时表现为「某轮突然 400」或「摘要反复重压
 * 烧钱」，看不出是哪一步坏的。这里直测四条口径：
 *
 * 1. 客户端的选取顺序：`settingsClientFactory` 优先，回落 `clientFactory`；
 * 2. 压缩的写入时机：只有『校验通过』才前移水位并落库，失败宁可让历史膨胀；
 * 3. 重试纪律：首次校验失败要带 `strictHint` 再试一次，两次都失败就放弃本轮；
 * 4. 契约：`wireHistory` 必须是同一份可变列表（循环内每轮往里追加），
 *    `contextSummary` / `summaryUpToId` 在不压缩时必须原样回传。
 */
class ContextAssemblyTest {

    // ---- 夹具 ----

    /** 记录调用次数与入参的摘要器；按脚本逐次返回。 */
    private class RecordingSummaryManager(
        private val script: List<String?> = listOf(null)
    ) : SummaryManager(
        clientFactory = { _, _, _, _ -> throw AssertionError("测试不应真发请求") }
    ) {
        var calls = 0
        val previousSummaries = mutableListOf<String?>()
        val strictHints = mutableListOf<Boolean>()
        val messageCounts = mutableListOf<Int>()

        override suspend fun compressContext(
            settings: AppSettings,
            previousSummary: String?,
            messages: List<MessageEntity>,
            strictHint: Boolean,
            outputPolicyFor: (String?) -> ToolOutputPolicy,
            retryOnFailure: Boolean
        ): String? {
            previousSummaries += previousSummary
            strictHints += strictHint
            messageCounts += messages.size
            val result = script.getOrElse(calls) { script.last() }
            calls++
            return result
        }
    }

    private val clientA = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "a") {}
    private val clientB = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "b") {}

    private var clientFactoryCalls = 0

    private fun assembly(
        summaryManager: SummaryManager = RecordingSummaryManager(),
        sessionDao: GoldenSessionDao = GoldenSessionDao(),
        settingsClientFactory: ((AppSettings) -> OpenAiClient)? = null,
        toolSchemas: (AppSettings) -> List<WireTool> = { emptyList() }
    ) = ContextAssembly(
        summaryManager = summaryManager,
        sessionDao = sessionDao,
        outputPolicyForTool = { ToolOutputPolicy.DEFAULT },
        outputMetadataFor = { ToolOutputMetadata.DEFAULT },
        toolSchemas = toolSchemas,
        clientFactory = { _, _, _, _ ->
            clientFactoryCalls++
            clientA
        },
        settingsClientFactory = settingsClientFactory
    )

    private fun userMessage(id: Long, text: String, sessionId: Long = 1L) = MessageEntity(
        id = id,
        sessionId = sessionId,
        role = ROLE_USER,
        content = text,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id
    )

    private fun assistantMessage(id: Long, text: String, sessionId: Long = 1L) = MessageEntity(
        id = id,
        sessionId = sessionId,
        role = ROLE_ASSISTANT,
        content = text,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id
    )

    /** 满足 [ContextCompressor.validateSummary] 的最小合格摘要。 */
    private fun validSummary(goal: String = "把 AgentRunner 按职责拆分"): String = buildString {
        ContextCompressor.SUMMARY_SECTIONS.forEach { section ->
            append("## ").append(section).append('\n')
            // 「用户目标」小节有最短长度要求，其余小节填一句话凑够总长下限。
            append(if (section == "用户目标") goal else "本节的占位内容，用来保证摘要总长超过下限。").append("\n\n")
        }
    }

    private fun session(sessionId: Long = 1L) = SessionEntity(
        id = sessionId,
        title = "测试会话",
        createdAt = 1L,
        updatedAt = 1L
    )

    // ---- 1. 客户端选取顺序 ----

    @Test
    fun `settingsClientFactory 优先于 clientFactory`() = runBlocking {
        clientFactoryCalls = 0
        val assembly = assembly(settingsClientFactory = { clientB })

        val assembled = assembly.assemble(
            allHistory = listOf(userMessage(1, "你好")),
            sessionId = 1L,
            settings = AppSettings(autoCompress = false),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = null,
            summaryUpToId = null,
            runScope = RunScope(1L)
        )

        assertSame("会话级覆盖的客户端必须优先，否则会拿错 Key 打错端点", clientB, assembled.client)
        assertEquals("既然已经用覆盖客户端，原工厂一次都不该被调用", 0, clientFactoryCalls)
    }

    @Test
    fun `没有覆盖客户端时回落 clientFactory`() = runBlocking {
        clientFactoryCalls = 0
        val assembly = assembly(settingsClientFactory = null)

        val assembled = assembly.assemble(
            allHistory = listOf(userMessage(1, "你好")),
            sessionId = 1L,
            settings = AppSettings(autoCompress = false),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = null,
            summaryUpToId = null,
            runScope = RunScope(1L)
        )

        assertSame(clientA, assembled.client)
        assertEquals("没覆盖时必须走默认工厂", 1, clientFactoryCalls)
    }

    // ---- 2. 基本装配与回传 ----

    @Test
    fun `不压缩时摘要与水位原样回传`() = runBlocking {
        val summaryManager = RecordingSummaryManager()
        val assembly = assembly(summaryManager)

        val assembled = assembly.assemble(
            allHistory = listOf(userMessage(6, "第一条"), assistantMessage(7, "第二条")),
            sessionId = 1L,
            settings = AppSettings(autoCompress = false),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = "已有摘要",
            summaryUpToId = 5L,
            runScope = RunScope(1L)
        )

        assertEquals("关掉自动压缩时一次都不该调摘要器（每次调用都是一次真实计费请求）", 0, summaryManager.calls)
        assertEquals("不压缩就不得改动摘要", "已有摘要", assembled.contextSummary)
        assertEquals("不压缩就不得移动水位", 5L, assembled.summaryUpToId)
        assertEquals("两条历史应原样进 wire 历史", 2, assembled.wireHistory.size)
        assertEquals("传入的 toolSchemas 要原样透传给调用方", 0, assembled.toolSchemas.size)
        assertEquals("空 schema 的字符开销必须是 0", 0, assembled.toolSchemaChars)
        assertTrue("系统段（含工具说明与输出语言）字符数必须为正，否则预算全算给历史了", assembled.systemPromptChars > 0)
        assertNotNull("预算计划必须是有效对象", assembled.budgetPlan)
    }

    @Test
    fun `返回的 wireHistory 是可变列表供循环内继续追加`() = runBlocking {
        val assembly = assembly()

        val assembled = assembly.assemble(
            allHistory = listOf(userMessage(1, "你好")),
            sessionId = 1L,
            settings = AppSettings(autoCompress = false),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = null,
            summaryUpToId = null,
            runScope = RunScope(1L)
        )

        val before = assembled.wireHistory.size
        assembled.wireHistory.add(
            HistoryItem(wire = com.mobileagent.net.WireMessage(role = ROLE_USER, content = kotlinx.serialization.json.JsonPrimitive("追加")))
        )
        assertEquals(
            "循环内每轮要往这份列表追加 assistant/tool/收尾提示，返回只读列表会让抽出后退化成每轮重建",
            before + 1,
            assembled.wireHistory.size
        )
    }

    @Test
    fun `水位之前的消息不进 wire 历史`() = runBlocking {
        val history = (1L..6L).map { id ->
            if (id % 2 == 1L) userMessage(id, "MSG-$id") else assistantMessage(id, "MSG-$id")
        }
        val assembly = assembly()

        val assembled = assembly.assemble(
            allHistory = history,
            sessionId = 1L,
            settings = AppSettings(autoCompress = false),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = "旧摘要",
            summaryUpToId = 3L,
            runScope = RunScope(1L, summaryUpToId = 3L)
        )

        val texts: List<String> = assembled.wireHistory.mapNotNull { item ->
            (item.wire.content as? kotlinx.serialization.json.JsonPrimitive)?.content
        }
        assertFalse("水位之内（含）的消息已被摘要覆盖，不得再逐条回灌", texts.any { it.startsWith("MSG-1") })
        assertFalse(texts.any { it.startsWith("MSG-3") })
        assertTrue("水位之后的消息必须仍在", texts.any { it.startsWith("MSG-4") })
        assertTrue(texts.any { it.startsWith("MSG-6") })
    }

    // ---- 3. 压缩写入时机 ----

    @Test
    fun `压缩成功后前移水位并落库`() = runBlocking {
        val dao = GoldenSessionDao()
        dao.insert(session())
        val good = validSummary()
        val summaryManager = RecordingSummaryManager(listOf(good))
        val assembly = assembly(summaryManager, dao)
        val runScope = RunScope(1L)
        val history = longHistory()

        val assembled = assembly.assemble(
            allHistory = history,
            sessionId = 1L,
            settings = AppSettings(autoCompress = true),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = null,
            summaryUpToId = null,
            runScope = runScope
        )

        assertEquals("压缩应只尝试一次（首次就合格）", 1, summaryManager.calls)
        assertEquals(
            "摘要必须被采纳（尾部空行会被归档拼接逻辑规范化，故按 trimEnd 比对）",
            good.trimEnd(),
            assembled.contextSummary?.trimEnd()
        )
        val newUpTo = assembled.summaryUpToId
        assertNotNull("压缩成功必须前移水位，否则下一轮会重复压同一段", newUpTo)
        assertTrue("水位必须落在历史中部（压掉前段、保留尾部）", newUpTo!! > 0L && newUpTo < history.last().id)

        val stored = dao.findById(1L)
        assertEquals(
            "摘要必须落库，否则每轮都要重压一次，成本更高",
            good.trimEnd(),
            stored?.contextSummary?.trimEnd()
        )
        assertEquals("水位要一起落库，否则重启后又从 0 开始", newUpTo, stored?.summaryUpToId)
        assertEquals("会话绑定里的水位要同步，工具据此优先返回更旧的原文", newUpTo, runScope.summaryUpToId)
    }

    @Test
    fun `首次摘要校验不过时带严格提示重试一次`() = runBlocking {
        val dao = GoldenSessionDao()
        dao.insert(session())
        val bad = "太短"
        val good = validSummary()
        val summaryManager = RecordingSummaryManager(listOf(bad, good))
        val assembly = assembly(summaryManager, dao)

        val assembled = assembly.assemble(
            allHistory = longHistory(),
            sessionId = 1L,
            settings = AppSettings(autoCompress = true),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = null,
            summaryUpToId = null,
            runScope = RunScope(1L)
        )

        assertEquals("坏摘要要重试一次，不能直接放弃", 2, summaryManager.calls)
        assertEquals("第一次不该带严格提示", listOf(false, true), summaryManager.strictHints)
        assertEquals("最终采纳的是第二次的合格摘要", good.trimEnd(), assembled.contextSummary?.trimEnd())
        assertEquals("合格摘要才落库", good.trimEnd(), dao.findById(1L)?.contextSummary?.trimEnd())
        assertEquals(
            "两次调用的输入消息应完全一致（只是提示词更严），否则重试会压错范围",
            1,
            summaryManager.messageCounts.distinct().size
        )
    }

    @Test
    fun `两次摘要都不过时不写库也不前移水位`() = runBlocking {
        val dao = GoldenSessionDao()
        dao.insert(session().copy(contextSummary = "原摘要", summaryUpToId = 2L))
        val summaryManager = RecordingSummaryManager(listOf("太短", "还是太短"))
        val assembly = assembly(summaryManager, dao)
        val runScope = RunScope(1L, summaryUpToId = 2L)

        val assembled = assembly.assemble(
            allHistory = longHistory(),
            sessionId = 1L,
            settings = AppSettings(autoCompress = true),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = "原摘要",
            summaryUpToId = 2L,
            runScope = runScope
        )

        assertEquals("失败要重试，但总共两次就够", 2, summaryManager.calls)
        assertEquals("不得把坏摘要写进会话", "原摘要", dao.findById(1L)?.contextSummary)
        assertEquals("不得前移水位", 2L, dao.findById(1L)?.summaryUpToId)
        assertEquals("会话绑定里的水位同样不得动", 2L, runScope.summaryUpToId)
        assertEquals("返回值也保持原值", "原摘要", assembled.contextSummary)
        assertEquals(2L, assembled.summaryUpToId)
        assertTrue(
            "摘要失败时本轮要把原文继续回灌（宁膨胀不丢失），历史不得被清空",
            assembled.wireHistory.isNotEmpty()
        )
    }

    @Test
    fun `历史不足保留窗口时不触发压缩`() = runBlocking {
        val summaryManager = RecordingSummaryManager(listOf(validSummary()))
        val assembly = assembly(summaryManager)

        val assembled = assembly.assemble(
            allHistory = (1L..5L).map { userMessage(it, "短消息 $it") },
            sessionId = 1L,
            settings = AppSettings(autoCompress = true),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = null,
            summaryUpToId = null,
            runScope = RunScope(1L)
        )

        assertEquals(
            "条数不超过 KEEP_RECENT 时没有可压的前段，调一次就是白花钱",
            0,
            summaryManager.calls
        )
        assertNull("没压缩就不该有水位", assembled.summaryUpToId)
    }

    // ---- 4. 已知暂无稳定构造手段的口径 ----

    @Ignore(
        "压缩边界跳过孤儿 tool 消息这条需要构造真实的 toolCallsJson + ROLE_TOOL 配对，" +
            "格式由 ToolCallEntity 的序列化细节决定；用假 JSON 会让用例在格式演进时假红。" +
            "该口径目前由 golden 端到端（压缩后不 400）覆盖，待有稳定构造器再补。"
    )
    @Test
    fun `压缩边界不留在 assistant 工具调用与结果之间`() = runBlocking {
        // 见 @Ignore 说明。
    }

    @Ignore(
        "归档摘要的可见化需要构造 NativeToolTraceArchive 的真实归档段（server tool trace JSON），" +
            "无法用简短字面量稳定表达；目前由 ContextCompressor 自己的用例覆盖 visibleSummary 行为。"
    )
    @Test
    fun `传给摘要器的是去掉归档段后的可见摘要`() = runBlocking {
        // 见 @Ignore 说明。
    }

    // ---- 5. 摘要旁路的开关（P2 第 2 步）----

    @Test
    fun `摘要开关关闭时不调用摘要器且历史原样回灌`() = runBlocking {
        val summaryManager = RecordingSummaryManager(listOf(validSummary()))
        val assembly = assembly(summaryManager)

        val assembled = assembly.assemble(
            allHistory = longHistory(),
            sessionId = 1L,
            settings = AppSettings(autoCompress = true, sidecarEnabled = mapOf("summary" to false)),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = null,
            summaryUpToId = null,
            runScope = RunScope(1L)
        )

        assertEquals(
            "摘要旁路被关掉时一次都不该调摘要器（每次调用都是一次真实计费请求）",
            0,
            summaryManager.calls
        )
        assertNull("关摘要不该凭空产生摘要", assembled.contextSummary)
        assertNull("关摘要不得前移水位", assembled.summaryUpToId)
        assertTrue(
            "关摘要走「宁可历史膨胀也不写坏摘要」，原文必须继续回灌",
            assembled.wireHistory.isNotEmpty()
        )
    }

    // ---- 辅助 ----

    /**
     * 60 条 × 每条 10k 字符：远超任何模型窗口派生的压缩阈值。
     *
     * 不能只按 `ContextCompressor.DEFAULT_THRESHOLD_CHARS`（40k）估——预算计划会按
     * 模型能力算出窗口，阈值通常远高于 40k，历史太小就永远压不起来。
     */
    private fun longHistory(count: Int = 60, charsPerMessage: Int = 10_000): List<MessageEntity> {
        val filler = "内容".repeat(charsPerMessage / 2)
        return (1..count).map { index ->
            val id = index.toLong()
            val text = "MSG-$id $filler"
            if (index % 2 == 1) userMessage(id, text) else assistantMessage(id, text)
        }
    }

    @Test
    fun `大批次压缩首次返回 null 时自动对半缩批重试并按缩批边界推进水位`() = runBlocking {
        val dao = GoldenSessionDao()
        dao.insert(session())
        val good = validSummary("按缩批边界推进摘要")
        val summaryManager = RecordingSummaryManager(listOf(null, good))
        val assembly = assembly(summaryManager, dao)
        val runScope = RunScope(1L)
        // 40 条短消息（前 20 条可压，>4 条，总字符超过压缩阈值）
        val history = longHistory(count = 40, charsPerMessage = 4_000)

        val assembled = assembly.assemble(
            allHistory = history,
            sessionId = 1L,
            settings = AppSettings(autoCompress = true),
            personaPrompt = null,
            outputLanguageInstruction = null,
            memories = emptyList(),
            contextSummary = null,
            summaryUpToId = null,
            runScope = runScope
        )

        assertEquals("首次返回 null 后应对半缩批重试一次", 2, summaryManager.calls)
        assertTrue(
            "第二次缩批后的消息数必须严格小于首次批次",
            summaryManager.messageCounts[1] < summaryManager.messageCounts[0]
        )
        assertEquals(good.trimEnd(), assembled.contextSummary?.trimEnd())
        assertEquals(
            "summaryUpToId 应精确落在缩批后的末条消息 id",
            summaryManager.messageCounts[1].toLong(),
            assembled.summaryUpToId
        )
        assertFalse("缩批重试成功后不应标记 compressFailed", assembled.compressFailed)
    }
}
