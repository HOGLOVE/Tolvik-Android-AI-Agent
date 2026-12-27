package com.mobileagent.agent.tools

import com.mobileagent.model.AppSettings
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.NonStreamChoice
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.WireMessage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2②：翻译 / OCR 两个角色工具的「双基准 + 边界」判定。
 *
 * 断言的只有被抽出来的 internal 纯函数 [chooseRoleModelSettings] / [needsSwitchLog]：
 * 不构造 [TranslateTextTool] / [OcrImageTool]，因此没有任何 Android 依赖、不伪造
 * `WorkspaceProvider`（那是 final class，构造要 `Context`，早期用 `cast(null)` 会撞空检查）。
 *
 * 语义（与 ImageTool 同一套，见 `agent/tools/RoleModelTools.kt` 里 [chooseRoleModelSettings] 的 KDoc）：
 * - 模型名取 run 快照（含会话覆盖）；
 * - 供应商槽基准取 run 启动时的全局快照；
 * - 两者永不互换。角色模型名为空时**回退本轮对话模型**（既有行为），因此边界①（未配置就报错）
 *   对这两个工具不适用；边界②（未知前缀 / @ 在首尾）与边界③（引用不完整）照样拦。
 */
class RoleModelToolsTest {

    /** 记录请求并回放固定回复的假客户端（只为断言请求体结构）。 */
    private class RecordingChatClient(private val reply: String) :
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

    // ------------------------------------------------------------ 辅助

    private fun ok(choice: RoleModelChoice): RoleModelChoice.Ok =
        choice as? RoleModelChoice.Ok ?: throw AssertionError("期望 Ok，实际是 $choice")

    private fun invalid(choice: RoleModelChoice): String =
        (choice as? RoleModelChoice.Invalid)?.message
            ?: throw AssertionError("期望 Invalid，实际是 $choice")

    // ------------------------------------------------------------ 翻译

    /** 翻译角色模型名为空 → 跟随本轮对话模型：模型名与槽都取 run（同一份对象，原样返回）。 */
    @Test
    fun `翻译 空模型名回退本轮对话模型`() {
        val run = roleSettings(providerId = "openai", model = "gpt-4o-mini", translateModel = "")
        val base = roleSettings(providerId = "kimi", model = "kimi-k2", translateModel = "openai@gpt-4o")

        val result = ok(chooseRoleModelSettings(run, base, run.translateModel))

        assertSame("空配置必须原样回 run（槽也是 run 的）", run, result.settings)
        assertNull("没有引用可解析", result.ref)
        assertEquals("openai", result.settings.providerId)
        assertEquals("gpt-4o-mini", result.settings.model)
    }

    /** 边界②：未知供应商前缀 → Invalid，文案说清引用无效。 */
    @Test
    fun `翻译 未知供应商前缀报引用无效`() {
        val run = roleSettings(providerId = "kimi", model = "kimi-k2", translateModel = "unknown@x")
        val base = roleSettings(providerId = "kimi", model = "kimi-k2")

        val message = invalid(chooseRoleModelSettings(run, base, run.translateModel))

        assertTrue("必须说清引用无效：$message", message.contains("供应商引用无效"))
        assertTrue("报错要带上原始引用：$message", message.contains("unknown@x"))
    }

    /**
     * 边界③：`openai@` / `@gpt-4o` 都必须是错误。
     *
     * 注明：`parseModelRef` 对「@ 在首尾」直接返回 null，实际由**边界②** 拦下；
     * 边界③（引用不完整）是纵深防御，这里只断言「是 Invalid」，不锁死由哪一条报出来。
     */
    @Test
    fun `翻译 引用残缺都报错`() {
        listOf("openai@", "@gpt-4o").forEach { bad ->
            val run = roleSettings(providerId = "kimi", model = "kimi-k2", translateModel = bad)
            val base = roleSettings(providerId = "kimi", model = "kimi-k2")

            val choice = chooseRoleModelSettings(run, base, run.translateModel)

            assertTrue("[$bad] 必须是 Invalid，实际是 $choice", choice is RoleModelChoice.Invalid)
            assertTrue("[$bad] 文案要说清引用问题：${invalid(choice)}", invalid(choice).contains("引用"))
        }
    }

    /** 槽来自启动快照：无前缀的翻译模型名只换模型名，槽仍是 base 的 kimi。 */
    @Test
    fun `翻译 无前缀模型名沿用启动槽`() {
        val run = roleSettings(providerId = "openai", model = "gpt-4o-mini", translateModel = "qwen-max")
        val base = roleSettings(providerId = "kimi", model = "kimi-k2")

        val result = ok(chooseRoleModelSettings(run, base, run.translateModel))

        assertEquals("槽来自启动快照", base.providerId, result.settings.providerId)
        assertEquals("模型名来自 run 快照", "qwen-max", result.settings.model)
        assertNull("无前缀 = 不切槽", result.ref)
    }

    /** 显式切槽：`openai@gpt-4o` → 槽切到 openai，且这次切换值得记一条日志。 */
    @Test
    fun `翻译 显式切槽换到目标供应商`() {
        val run = roleSettings(providerId = "kimi", model = "kimi-k2", translateModel = "openai@gpt-4o")
        val base = roleSettings(providerId = "kimi", model = "kimi-k2")

        val result = ok(chooseRoleModelSettings(run, base, run.translateModel))

        assertEquals("openai", result.settings.providerId)
        assertEquals("gpt-4o", result.settings.model)
        assertEquals("openai", result.ref?.providerId)
        assertTrue("切了槽就该记日志", needsSwitchLog(result.ref, base.providerId))
    }

    /** 同槽不记日志：base 槽本来就是 openai，引用前缀也是 openai。 */
    @Test
    fun `翻译 同槽引用不记切槽日志`() {
        val run = roleSettings(providerId = "openai", model = "gpt-4o-mini", translateModel = "openai@gpt-4o")
        val base = roleSettings(providerId = "openai", model = "gpt-4o-mini")

        val result = ok(chooseRoleModelSettings(run, base, run.translateModel))

        assertEquals("gpt-4o", result.settings.model)
        assertFalse("同槽不记日志", needsSwitchLog(result.ref, base.providerId))
    }

    /**
     * 请求体契约：翻译请求的 `messages[0].role` 必须是 `system`。
     *
     * 部分上游对首条非 system 直接回 400 `code=11128`，而 [TranslateTextTool] 会把异常
     * 包成「翻译失败：…」返回，看起来像模型不支持翻译——真实原因是请求体结构错了。
     * 这条断言守的是协议结构，与提示词质量无关。
     */
    @Test
    fun `翻译 请求首条必须是 system 否则上游回 400 code=11128`() = runBlocking {
        val settings = roleSettings(providerId = "openai", model = "gpt-4o-mini")
        val client = RecordingChatClient("译文")
        val tool = TranslateTextTool(
            settingsProvider = { settings },
            clientFactory = { client }
        )

        val result = tool.invoke(
            buildJsonObject {
                put("text", "hello")
                put("target_language", "简体中文")
            }
        )

        assertFalse("翻译应成功：${result.text}", result.isError)
        val messages = client.lastRequest?.messages.orEmpty()
        assertEquals("必须是 system + user 两条", 2, messages.size)
        assertEquals(
            "首条必须是 system，否则整条翻译被上游 400 拒绝",
            ROLE_SYSTEM,
            messages.first().role
        )
        assertEquals("语言方向与原文仍在 user 段", ROLE_USER, messages.last().role)
    }

    // ------------------------------------------------------------ OCR

    /** OCR 角色模型名为空 → 跟随本轮对话模型（既有行为不变，槽也是 run 的）。 */    @Test
    fun `OCR 空模型名回退本轮对话模型`() {
        val run = roleSettings(providerId = "openai", model = "gpt-4o-mini", ocrModel = "")
        val base = roleSettings(providerId = "kimi", model = "kimi-k2", ocrModel = "openai@gpt-4o")

        val result = ok(chooseRoleModelSettings(run, base, run.ocrModel))

        assertSame("空配置必须原样回 run", run, result.settings)
        assertNull(result.ref)
        assertEquals("openai", result.settings.providerId)
        assertEquals("gpt-4o-mini", result.settings.model)
    }

    /** 边界②：OCR 的未知前缀同样拦下（配置错误不回退成请求，也不当模型名发出去）。 */
    @Test
    fun `OCR 未知供应商前缀报引用无效`() {
        val run = roleSettings(providerId = "kimi", model = "kimi-k2", ocrModel = "unknown@x")
        val base = roleSettings(providerId = "kimi", model = "kimi-k2")

        val message = invalid(chooseRoleModelSettings(run, base, run.ocrModel))

        assertTrue("必须说清引用无效：$message", message.contains("供应商引用无效"))
        assertTrue("报错要带上原始引用：$message", message.contains("unknown@x"))
    }

    /** 槽来自启动快照：无前缀 OCR 模型名只换模型名。 */
    @Test
    fun `OCR 无前缀模型名沿用启动槽`() {
        val run = roleSettings(providerId = "openai", model = "gpt-4o-mini", ocrModel = "glm-4v-flash")
        val base = roleSettings(providerId = "kimi", model = "kimi-k2")

        val result = ok(chooseRoleModelSettings(run, base, run.ocrModel))

        assertEquals("槽来自启动快照", base.providerId, result.settings.providerId)
        assertEquals("glm-4v-flash", result.settings.model)
        assertNull(result.ref)
    }

    /** 显式切槽：`openai@gpt-4o-mini` → OCR 请求打 openai，并记一条切槽日志。 */
    @Test
    fun `OCR 显式切槽换到目标供应商`() {
        val run = roleSettings(providerId = "kimi", model = "kimi-k2", ocrModel = "openai@gpt-4o-mini")
        val base = roleSettings(providerId = "kimi", model = "kimi-k2")

        val result = ok(chooseRoleModelSettings(run, base, run.ocrModel))

        assertEquals("openai", result.settings.providerId)
        assertEquals("gpt-4o-mini", result.settings.model)
        assertTrue("切了槽就该记日志", needsSwitchLog(result.ref, base.providerId))
    }

    /**
     * 1.23.111：OCR 请求体抽为纯函数 [buildOcrMessages]，JVM 单测直接测。
     *
     * 三条契约：首条必须是 system（否则 400 code=11128）；图片必须留在 user 段；
     * 语言线索进 user 的 text 段（逐次变化，不进 system 以保持前缀稳定）。
     */
    @Test
    fun `OCR 请求体首条是 system 纯文本 图片留在 user 段`() {
        val messages = buildOcrMessages("data:image/png;base64,AAAA", "简体中文")

        assertEquals("必须是 system + user 两条", 2, messages.size)
        assertEquals(ROLE_SYSTEM, messages.first().role)
        assertEquals(ROLE_USER, messages.last().role)

        // system 是纯文本（JsonPrimitive），不能把多模态数组塞进 system。
        val systemContent = messages.first().content
        assertTrue("system 必须是 JsonPrimitive", systemContent is JsonPrimitive)
        assertEquals(OCR_SYSTEM_PROMPT, (systemContent as JsonPrimitive).content)

        // user 段是多模态数组：text 在前、image_url 在后。
        val parts = messages.last().content as kotlinx.serialization.json.JsonArray
        assertEquals(2, parts.size)
        val textPart = parts[0] as kotlinx.serialization.json.JsonObject
        assertEquals("text", (textPart["type"] as JsonPrimitive).content)
        assertTrue(
            "语言线索必须进 user 的 text 段",
            (textPart["text"] as JsonPrimitive).content.contains("语言线索：简体中文")
        )
        val imagePart = parts[1] as kotlinx.serialization.json.JsonObject
        assertEquals("image_url", (imagePart["type"] as JsonPrimitive).content)
        assertEquals(
            "data:image/png;base64,AAAA",
            ((imagePart["image_url"] as kotlinx.serialization.json.JsonObject)["url"] as JsonPrimitive).content
        )
    }

    @Test
    fun `OCR 默认语言线索是自动识别`() {
        assertEquals("自动识别", DEFAULT_OCR_LANGUAGE)
        val messages = buildOcrMessages("data:image/png;base64,AAAA", DEFAULT_OCR_LANGUAGE)
        val textPart = (messages.last().content as kotlinx.serialization.json.JsonArray)[0]
        val text = ((textPart as kotlinx.serialization.json.JsonObject)["text"] as JsonPrimitive).content
        assertTrue(text.contains("语言线索：自动识别"))
    }
}

/** 只在测试里用的设置构造（翻译 / OCR 两角色都写全，避免漏字段）。 */
private fun roleSettings(
    providerId: String,
    model: String,
    translateModel: String = "",
    ocrModel: String = ""
): AppSettings = AppSettings(
    providerId = providerId,
    apiKey = "test-key",
    baseUrl = "https://x/v1",
    model = model,
    imageModel = "",
    translateModel = translateModel,
    ocrModel = ocrModel
)