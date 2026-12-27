package com.mobileagent.agent

import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.data.task.TaskStep
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.NonStreamChoice
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.WireMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TaskPlanner（P2-7②）单测：纯 JVM、不连网。
 *
 * 覆盖：解析、坏数据、CancellationException、模型取值链，
 * 以及**写入后 render 断言**（写入侧与渲染侧必须对得上，否则模型第一轮看不到步骤）。
 */
class TaskPlannerTest {

    /** 记录请求并回放固定回复的假客户端。 */
    private class FakePlannerClient(private val reply: String) :
        OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {

        var lastRequest: ChatRequest? = null

        override fun chat(request: ChatRequest): NonStreamResponse {
            lastRequest = request
            return NonStreamResponse(
                choices = listOf(
                    NonStreamChoice(message = WireMessage(role = "assistant", content = JsonPrimitive(reply)))
                )
            )
        }

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    /** 抛指定异常的假客户端。 */
    private class ThrowingClient(private val error: Throwable) :
        OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        override fun chat(request: ChatRequest): NonStreamResponse = throw error
        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private fun settings(
        model: String = "chat-model",
        quickModel: String = "",
        compressModel: String = ""
    ) = AppSettings(
        baseUrl = "https://api.openai.com/v1",
        apiKey = "test-key",
        model = model,
        quickModel = quickModel,
        compressModel = compressModel
    )

    private fun plannerFor(client: OpenAiClient): TaskPlanner =
        TaskPlanner(clientFactory = { _, _, _, _ -> client })

    @Test
    fun `valid json array is parsed into steps`() = runTest {
        val client = FakePlannerClient("""["读取配置文件","修改构建脚本","跑一次构建"]""")
        val steps = plannerFor(client).plan(
            userText = "帮我改一下构建脚本",
            texts = AgentTexts.Default,
            settings = settings()
        )
        assertNotNull(steps)
        assertEquals(listOf("读取配置文件", "修改构建脚本", "跑一次构建"), steps)
    }

    @Test
    fun `首条消息必须是 system 否则上游回 400 code=11128`() = runTest {
        // 部分上游对 messages[0].role != "system" 直接回 400 code=11128
        // 「first message is not system prompt」，表现为「任务规划一直静默失败」。
        val client = FakePlannerClient("""["A"]""")
        plannerFor(client).plan("任务", AgentTexts.Default, settings())

        val messages = client.lastRequest?.messages.orEmpty()
        assertEquals("必须是 system + user 两条", 2, messages.size)
        assertEquals(
            "首条必须是 system，否则整条规划链路被上游 400 拒绝",
            ROLE_SYSTEM,
            messages.first().role
        )
        assertEquals("指令与素材仍在 user 段，用户覆盖不受影响", ROLE_USER, messages.last().role)
    }

    @Test
    fun `json object with steps key is parsed`() = runTest {
        val client = FakePlannerClient("""{"steps":["第一步","第二步"]}""")
        val steps = plannerFor(client).plan("任务", AgentTexts.Default, settings())
        assertEquals(listOf("第一步", "第二步"), steps)
    }

    @Test
    fun `fenced json is parsed`() = runTest {
        val client = FakePlannerClient("```json\n[\"A\",\"B\"]\n```")
        val steps = plannerFor(client).plan("任务", AgentTexts.Default, settings())
        assertEquals(listOf("A", "B"), steps)
    }

    @Test
    fun `invalid json returns null without throwing`() = runTest {
        val client = FakePlannerClient("这不是 JSON，只是一段解释文字")
        val steps = plannerFor(client).plan("任务", AgentTexts.Default, settings())
        assertNull(steps)
    }

    @Test
    fun `empty reply returns null without throwing`() = runTest {
        val client = FakePlannerClient("")
        val steps = plannerFor(client).plan("任务", AgentTexts.Default, settings())
        assertNull(steps)
    }

    @Test
    fun `empty array returns null`() = runTest {
        val client = FakePlannerClient("[]")
        val steps = plannerFor(client).plan("任务", AgentTexts.Default, settings())
        assertNull(steps)
    }

    @Test
    fun `cancellation exception is rethrown as is`() = runTest {
        val boom = CancellationException("cancelled")
        val client = ThrowingClient(boom)
        var caught: Throwable? = null
        try {
            plannerFor(client).plan("任务", AgentTexts.Default, settings())
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue(caught is CancellationException)
        assertEquals("cancelled", caught?.message)
    }

    @Test
    fun `network failure returns null and does not throw`() = runTest {
        val client = ThrowingClient(IllegalStateException("boom"))
        val steps = plannerFor(client).plan("任务", AgentTexts.Default, settings())
        assertNull(steps)
    }

    @Test
    fun `compress model wins over quick model and chat model`() = runTest {
        val client = FakePlannerClient("""["A"]""")
        plannerFor(client).plan(
            "任务",
            AgentTexts.Default,
            settings(model = "chat-model", quickModel = "quick-model", compressModel = "compress-model")
        )
        assertEquals("compress-model", client.lastRequest?.model)
    }

    @Test
    fun `chat model is used when compress model is blank (planning no longer borrows quick model)`() = runTest {
        val client = FakePlannerClient("""["A"]""")
        plannerFor(client).plan(
            "任务",
            AgentTexts.Default,
            settings(model = "chat-model", quickModel = "quick-model", compressModel = "")
        )
        // 规划不再拿快速模型兜底：compressModel 空白时直接回退对话模型，
        // 否则「只想给标题配个小模型」会把重推理的拆步骤任务一起降级。
        assertEquals("chat-model", client.lastRequest?.model)
    }

    @Test
    fun `per-task override beats compress model for planning`() = runTest {
        val client = FakePlannerClient("""["A"]""")
        plannerFor(client).plan(
            "任务",
            AgentTexts.Default,
            settings(model = "chat-model", quickModel = "quick-model", compressModel = "compress-model")
                .copy(taskModelOverrides = mapOf("plan" to "plan-model"))
        )
        assertEquals("plan-model", client.lastRequest?.model)
    }

    @Test
    fun `chat model is used when both compress and quick models are blank`() = runTest {
        val client = FakePlannerClient("""["A"]""")
        plannerFor(client).plan(
            "任务",
            AgentTexts.Default,
            settings(model = "chat-model", quickModel = "", compressModel = "")
        )
        assertEquals("chat-model", client.lastRequest?.model)
    }

    @Test
    fun `planner prompt carries the task text and is injected via AgentTexts`() = runTest {
        val client = FakePlannerClient("""["A"]""")
        var seenPrompt = ""
        val texts = AgentTexts.Default.copy(
            plannerPrompt = { goal ->
                seenPrompt = goal
                "PROMPT:$goal"
            }
        )
        plannerFor(client).plan("把台灯打开", texts, settings())
        assertEquals("把台灯打开", seenPrompt)
        // 首条是 system（上游要求，见 `首条消息必须是 system` 用例），
        // 提示词正文在 user 段，取 last 而不是 first。
        val content = client.lastRequest?.messages?.lastOrNull()?.content as? JsonPrimitive
        assertEquals("PROMPT:把台灯打开", content?.content)
    }

    /**
     * 写入后渲染断言：planner 产出的步骤经 [TaskStateBlock.encodeSteps] 落进 planJson 后，
     * [TaskStateBlock.render] 的输出里必须出现步骤内容。
     * 只测写入侧发现不了「写进去了但渲染不出来」的失配。
     */
    @Test
    fun `planned steps written to planJson show up in rendered state block`() = runTest {
        val client = FakePlannerClient("""["读取 pom 依赖","补一个单测","跑 gradle 验证"]""")
        val planned = plannerFor(client).plan("修一个编译错误", AgentTexts.Default, settings())
        assertNotNull(planned)

        val steps = planned!!.mapIndexed { index, desc -> TaskStep(id = index + 1, desc = desc) }
        val planJson = TaskStateBlock.encodeSteps(steps)
        val state = TaskStateEntity(
            sessionId = 1L,
            goal = "修一个编译错误",
            status = "RUNNING",
            planJson = planJson,
            createdAt = 0L,
            updatedAt = 0L
        )

        // 写入侧：planJson 能被解析回来
        assertEquals(3, TaskStateBlock.parseSteps(planJson).size)

        // 渲染侧：步骤内容必须出现在状态块里
        val rendered = TaskStateBlock.render(state, taskStillInHistory = false, round = 1)
        assertTrue("渲染结果里应出现步骤内容，实际为：\n$rendered", rendered.contains("读取 pom 依赖"))
        assertTrue(rendered.contains("补一个单测"))
        assertTrue(rendered.contains("跑 gradle 验证"))
        assertTrue(rendered.contains("【任务进度】"))
        assertFalse(rendered.contains("模型未提交步骤清单"))
    }
}
