package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import com.mobileagent.net.ChatRequest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.flow.toList
import java.io.File

/**
 * golden 回放的共享支撑：场景装配、快照渲染、基线比对。
 *
 * 拆出来是因为 `AgentRunnerGoldenTest` 与 `AgentRunnerGoldenExtraTest` 要用同一套
 * 渲染规则——渲染规则一旦分叉，两边的基线就没法互相印证，golden 的意义就废了。
 */
internal object GoldenSupport {

    /** 一次 golden 运行的全部可观测产物。 */
    data class Run(
        val events: List<AgentEvent>,
        val requests: List<ChatRequest>,
        val messages: List<MessageEntity>,
        /** 取消场景下被抛出的 CancellationException 消息；未取消为 null。 */
        val cancelled: String? = null
    )

    private val goldenDir = File("src/test/resources/golden")

    fun settings(
        vararg enabled: String,
        maxRounds: Int = 4,
        contextWindowTokens: Int = 0,
        dailyTokenLimit: Long = 0,
        sessionTokenLimit: Long = 0,
        dailyCostLimitUsd: Double = 0.0,
        inputPricePerM: Double = 0.0,
        outputPricePerM: Double = 0.0,
        fallbackModel: String = ""
    ) = AppSettings(
        baseUrl = "https://api.openai.com/v1",
        apiKey = "golden-key",
        providerId = "openai",
        enabledTools = enabled.toSet(),
        maxToolRounds = maxRounds,
        contextWindowTokens = contextWindowTokens,
        dailyTokenLimit = dailyTokenLimit,
        sessionTokenLimit = sessionTokenLimit,
        dailyCostLimitUsd = dailyCostLimitUsd,
        inputPricePerM = inputPricePerM,
        outputPricePerM = outputPricePerM,
        fallbackModel = fallbackModel
    )

    /**
     * 装配 runner 并跑一轮，保留 DAO 引用（不用反射掏私有字段）。
     *
     * @param seedHistory 预置到会话里的历史文本（用于逼出上下文压缩路径）
     */
    suspend fun runScenario(
        client: com.mobileagent.net.OpenAiClient,
        tool: GoldenTool,
        userText: String,
        settings: AppSettings,
        wrapUpAfterMs: Long? = null,
        summaryManager: SummaryManager? = null,
        taskPlanner: TaskPlanner? = null,
        seedHistory: List<String> = emptyList(),
        /** 预置今日已用 token（触发预算/费用闸门必需——不预置时 usedToday 恒为 0）。 */
        seedTokenUsage: Long = 0,
        /** 预置一个 RUNNING 任务状态（触发任务规划旁路必需）。 */
        seedTaskState: Boolean = false,
        /** 子任务预算等场景注入的限额；null = 主会话（旧行为）。 */
        runLimits: com.mobileagent.agent.RunLimits? = null
    ): Run {
        val messageDao = GoldenMessageDao()
        val tokenStatDao = GoldenTokenStatDao()
        val taskStateDao = GoldenTaskStateDao()
        val clock = FixedClock()

        // 预算闸门读的是 tokenStatDao 的今日汇总，不是消息表——必须往这里预置。
        if (seedTokenUsage > 0) {
            tokenStatDao.insert(
                TokenStatEntity(
                    id = 0,
                    providerId = "openai",
                    providerName = "openai",
                    model = "gpt-4o-mini",
                    promptTokens = seedTokenUsage.toInt(),
                    completionTokens = 0,
                    createdAt = clock()
                )
            )
        }

        // 预置历史：先落一批 user/assistant 交替消息，让压缩路径有料可压。
        seedHistory.forEachIndexed { i, text ->
            messageDao.insert(
                MessageEntity(
                    sessionId = 1L,
                    role = if (i % 2 == 0) ROLE_USER else ROLE_ASSISTANT,
                    content = text,
                    toolCallsJson = null,
                    toolCallId = null,
                    name = null,
                    model = null,
                    status = STATUS_OK,
                    createdAt = clock()
                )
            )
        }

        val runner = AgentRunner(
            sessionDao = GoldenSessionDao(),
            messageDao = messageDao,
            toolCallDao = GoldenToolCallDao(),
            toolRegistry = ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
            tokenStatDao = tokenStatDao,
            clock = clock,
            taskStateDaoOrNull = taskStateDao.takeIf { seedTaskState },
            clientFactory = { _, _, _, _ -> client }
        )
        if (seedTaskState) {
            taskStateDao.insert(
                TaskStateEntity(
                    sessionId = 1L,
                    goal = userText,
                    status = com.mobileagent.model.TASK_RUNNING,
                    createdAt = clock(),
                    updatedAt = clock()
                )
            )
        }
        summaryManager?.let { runner.summaryManager = it }
        taskPlanner?.let { runner.taskPlanner = it }

        val events = mutableListOf<AgentEvent>()
        var cancelled: String? = null
        try {
            runner.run(
                sessionId = 1L,
                userText = userText,
                settings = settings,
                personaPrompt = null,
                wrapUpAfterMs = wrapUpAfterMs,
                runLimits = runLimits
            ).collect { events.add(it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 取消必须原样抛出（结构化并发契约），这里只做记录，不吞掉。
            cancelled = e.message
        }

        return Run(events.toList(), clientRequests(client), messageDao.messages.toList(), cancelled)
    }

    /** 从两种 client 里取出请求记录（都是 mutableList，但类型不同）。 */
    private fun clientRequests(client: com.mobileagent.net.OpenAiClient): List<ChatRequest> =
        when (client) {
            is GoldenClient -> client.requests.toList()
            is FlakyGoldenClient -> client.requests.toList()
            is CancellingGoldenClient -> client.requests.toList()
            else -> emptyList()
        }

    // ---------- 快照渲染 ----------

    fun snapshot(run: Run): String = buildJsonObject {
        put("events", renderEvents(run.events))
        put("requests", renderRequests(run.requests))
        put("messages", renderMessages(run.messages))
        put("cancelled", run.cancelled ?: "-")
    }.toString()

    /**
     * 事件序列化。`ConfirmTool.respond` 是 lambda 无法序列化，降级成 name/perCallOnly；
     * `elapsedMs` 与 `createdAt` 由 FixedClock 固定；`Finished.messageId` 由 Fake DAO 递增固定。
     */
    private fun renderEvents(events: List<AgentEvent>): String = events.joinToString("\n") { e ->
        when (e) {
            is AgentEvent.Delta -> "Delta(${e.text})"
            is AgentEvent.ReasoningDelta -> "ReasoningDelta(${e.text})"
            is AgentEvent.Round -> "Round(${e.index}/${e.max})"
            is AgentEvent.ToolStart -> "ToolStart(${e.name}, ${e.argsJson})"
            is AgentEvent.ToolEnd -> "ToolEnd(${e.name}, ok=${e.ok}, elapsed=${e.elapsedMs})"
            is AgentEvent.ProviderToolProgress -> "ProviderToolProgress(${e.progress})"
            is AgentEvent.ConfirmTool -> "ConfirmTool(${e.name}, perCallOnly=${e.perCallOnly})"
            is AgentEvent.AskUser -> "AskUser(${e.request.question}, options=${e.request.options.size})"
            is AgentEvent.Error -> "Error(${e.message})"
            is AgentEvent.Finished -> "Finished(${e.messageId})"
            is AgentEvent.Usage -> "Usage(${e.promptTokens}+${e.completionTokens})"
        }
    }

    /** 请求摘要只留稳定语义特征，不记整段 JSON（系统提示词带易变量会变噪声）。 */
    private fun renderRequests(requests: List<ChatRequest>): String =
        requests.mapIndexed { i, r ->
            val roles = r.messages.joinToString(",") { it.role }
            val tools = if (r.tools.isNullOrEmpty()) "no-tools" else "tools=${r.tools.size}"
            "req[$i] model=${r.model} stream=${r.stream} $tools roles=[$roles]"
        }.joinToString("\n")

    private fun renderMessages(messages: List<MessageEntity>): String =
        messages.joinToString("\n") { m ->
            "msg(${m.id}) ${m.role} status=${m.status} createdAt=${m.createdAt} " +
                "content=${m.content.replace("\n", "\\n")}"
        }

    // ---------- 基线比对 ----------

    /**
     * 基线不存在 → 写入并 fail（提示重跑）；存在 → 严格比对，不一致打印逐行 diff。
     *
     * 更新基线的正确姿势：确认行为变化**是有意的**，删掉对应 json 重跑生成新的，
     * 并在提交信息里说明为什么变。不要为了让测试变绿就盲删。
     */
    fun assertGolden(name: String, actual: String) {
        goldenDir.mkdirs()
        val file = File(goldenDir, "$name.json")
        if (!file.exists()) {
            file.writeText(actual)
            throw AssertionError(
                "已生成 golden 基线 $name.json，请重跑本用例确认比对通过。\n生成内容：\n$actual"
            )
        }
        val expected = file.readText()
        if (expected != actual) throw AssertionError(buildDiff(name, expected, actual))
    }

    private fun buildDiff(name: String, expected: String, actual: String): String {
        val e = expected.lines()
        val a = actual.lines()
        val sb = StringBuilder("golden 不一致：$name\n")
        var shown = 0
        for (i in 0 until maxOf(e.size, a.size)) {
            val le = e.getOrNull(i) ?: "<缺失>"
            val la = a.getOrNull(i) ?: "<缺失>"
            if (le != la) {
                sb.append("  行 ${i + 1}:\n    期望: $le\n    实际: $la\n")
                if (++shown >= 20) {
                    sb.append("  ...（差异过多，已截断）\n")
                    break
                }
            }
        }
        return sb.toString()
    }
}
