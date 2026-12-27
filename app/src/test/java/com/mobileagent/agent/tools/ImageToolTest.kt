package com.mobileagent.agent.tools

import com.mobileagent.agent.RunScope
import com.mobileagent.agent.RunScopeElement
import com.mobileagent.model.AppSettings
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2②：文生图工具的「双基准 + 三条边界 + 产物会话前缀」。
 *
 * 本类只测被抽出来的 internal 纯函数（[chooseImageModelSettings] / [chooseRoleModelSettings] /
 * [needsSwitchLog] / [imageArtifactPath]），**不构造 ImageTool**：这样既没有 Android `Context`
 * 依赖，也不需要伪造 final class 的 `WorkspaceProvider`（早期版本用
 * `Context::class.java.cast(null)` 骗构造，被 Kotlin 的空检查在构造阶段打断）。
 *
 * 语义：模型名看 run 快照（含会话覆盖），供应商槽看 run 启动时的全局快照；两者永不互换。
 */
class ImageToolTest {

    // ------------------------------------------------------------ 辅助

    /** 取 Ok 分支；不是 Ok 就直接失败，并带上实际结果方便定位。 */
    private fun ok(choice: RoleModelChoice): RoleModelChoice.Ok =
        choice as? RoleModelChoice.Ok ?: throw AssertionError("期望 Ok，实际是 $choice")

    /** 取 Invalid 分支并返回错误文案。 */
    private fun invalid(choice: RoleModelChoice): String =
        (choice as? RoleModelChoice.Invalid)?.message
            ?: throw AssertionError("期望 Invalid，实际是 $choice")

    // ------------------------------------------------------------ 边界①

    /** 边界①：run 与 base 的图像模型都空白 → Invalid，且文案就是那条常量（不拼接角色前缀）。 */
    @Test
    fun `边界① 双基准图像模型都为空时报未配置`() {
        val run = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "  ")
        val base = imageRunSettings(providerId = "openai", model = "gpt-4o-mini", imageModel = "")

        val message = invalid(chooseImageModelSettings(run, base))

        assertEquals(IMAGE_MODEL_NOT_CONFIGURED, message)
        assertTrue("文案要说清未配置：$message", message.contains("未配置图像模型"))
    }

    // ------------------------------------------------------------ 边界②

    /** 边界②：未知供应商前缀 → 明确报错，绝不把 `unknown@dall-e-3` 当模型名发出去。 */
    @Test
    fun `边界② 未知供应商前缀报引用无效`() {
        val run = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "unknown@dall-e-3")
        val base = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "sora-2")

        val message = invalid(chooseImageModelSettings(run, base))

        assertTrue("必须说清引用无效：$message", message.contains("供应商引用无效"))
        assertTrue("报错要带上原始引用：$message", message.contains("unknown@dall-e-3"))
    }

    // ------------------------------------------------------------ 边界③

    /**
     * 边界③：`openai@` 与 `@dall-e-3` 都必须是错误。
     *
     * 注明：`parseModelRef`（model/ModelRef.kt）对「@ 在首尾」直接返回 null，所以这两个串
     * 实际是被**边界②** 拦下的；边界③（引用不完整）是不可达的纵深防御，这里只断言「是错误」，
     * 不锁死由哪一条报出来。
     */
    @Test
    fun `边界③ 引用残缺都报错`() {
        listOf("openai@", "@dall-e-3").forEach { bad ->
            val run = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = bad)
            val base = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "sora-2")

            val choice = chooseImageModelSettings(run, base)

            assertTrue("[$bad] 必须是 Invalid，实际是 $choice", choice is RoleModelChoice.Invalid)
            assertTrue("[$bad] 文案要说清引用问题：${invalid(choice)}", invalid(choice).contains("引用"))
        }
    }

    // ------------------------------------------------------------ 双基准

    /**
     * 双基准（专挡槽错配）：run 的图像模型是无前缀的 `sora-2`，run 自己的 providerId 是 openai，
     * 而 base（启动快照）槽是 kimi → 必须落在 kimi 的槽上、只把模型名改成 sora-2；
     * 若实现误用 run 的 providerId，这里就会看到 openai，用例立刻红。
     */
    @Test
    fun `无前缀图像模型沿用启动槽而不是 run 的供应商`() {
        val run = imageRunSettings(providerId = "openai", model = "gpt-4o-mini", imageModel = "sora-2")
        val base = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "dall-e-3")

        val result = ok(chooseImageModelSettings(run, base))

        assertEquals("槽来自启动快照", "kimi", result.settings.providerId)
        assertEquals("模型名来自 run 快照", "sora-2", result.settings.model)
        assertNull("无前缀 = 不切槽，解析结果应为 null", result.ref)
    }

    /** 显式切槽：覆盖值带 `openai@` 前缀 → 槽切到 openai、模型名是前缀后的那段，且值得记一条日志。 */
    @Test
    fun `显式切槽按覆盖里的前缀换槽`() {
        val run = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "openai@gpt-image-1")
        val base = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "sora-2")

        val result = ok(chooseImageModelSettings(run, base))

        assertEquals("openai", result.settings.providerId)
        assertEquals("gpt-image-1", result.settings.model)
        assertEquals("openai", result.ref?.providerId)
        assertTrue("切了槽就该记日志", needsSwitchLog(result.ref, base.providerId))
    }

    /** 同槽不记日志：base 槽本来就是 openai，前缀也是 openai → 不该每张图刷一行。 */
    @Test
    fun `同槽引用不记切槽日志`() {
        val run = imageRunSettings(providerId = "openai", model = "gpt-4o-mini", imageModel = "openai@gpt-image-1")
        val base = imageRunSettings(providerId = "openai", model = "gpt-4o-mini", imageModel = "sora-2")

        val result = ok(chooseImageModelSettings(run, base))

        assertEquals("openai", result.settings.providerId)
        assertEquals("gpt-image-1", result.settings.model)
        assertFalse("同槽不记日志", needsSwitchLog(result.ref, base.providerId))
    }

    /**
     * 两会话并发出图：A 有覆盖（切到 openai）、B 无覆盖（打全局槽）。
     *
     * 两条结果必须互不相等；再倒序求一次，结论也必须一致——判定里没有跨调用共享的可变状态，
     * 结果只取决于入参（这正是「多会话并行不串槽」的纯函数形态）。
     */
    @Test
    fun `会话覆盖与无覆盖并行求解互不交叉`() {
        val base = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "sora-2")
        val runA = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "openai@gpt-image-1")
        val runB = imageRunSettings(providerId = "kimi", model = "kimi-k2", imageModel = "") // 无覆盖

        val a1 = ok(chooseImageModelSettings(runA, base))
        val b1 = ok(chooseImageModelSettings(runB, base))

        assertEquals("A 覆盖 → 打 openai", "openai", a1.settings.providerId)
        assertEquals("gpt-image-1", a1.settings.model)
        assertEquals("B 无覆盖 → 打全局图像槽", "kimi", b1.settings.providerId)
        assertEquals("sora-2", b1.settings.model)
        assertNotEquals("两会话的求解结果必须互不相等", a1.settings, b1.settings)

        // 倒序再求一遍：顺序无关
        val b2 = ok(chooseImageModelSettings(runB, base))
        val a2 = ok(chooseImageModelSettings(runA, base))
        assertEquals("倒序后 A 结论一致", a1.settings, a2.settings)
        assertEquals("倒序后 B 结论一致", b1.settings, b2.settings)
    }

    // ------------------------------------------------------------ 产物命名

    /**
     * 产物路径：run 内以 `images/<sessionId>-` 开头，两会话各自的文件互不覆盖；
     * 非 run 上下文（插件桥 / 直调）拿不到 sessionId，退化成 0 前缀。
     */
    @Test
    fun `产物路径带 run 的 sessionId 前缀`() = runTest {
        val inRun = withContext(RunScopeElement(RunScope(sessionId = 42L))) {
            imageArtifactPath(now = 1_000L)
        }
        val outside = imageArtifactPath(now = 1_000L)

        assertEquals("images/42-1000.png", inRun)
        assertEquals("images/0-1000.png", outside)
    }

    // ------------------------------------------------------------ 非 run 回归

    /**
     * 非 run 回归：两个入参是同一份设置（老构造不传 globalSettingsProvider 的等价形态）时，
     * 行为与改动前一致：无前缀的 `dall-e-3` 只换模型名，槽与连接字段原样不动。
     */
    @Test
    fun `非 run 直调行为与改动前一致`() {
        val same = imageRunSettings(providerId = "openai", model = "gpt-4o-mini", imageModel = "dall-e-3")

        val result = ok(chooseImageModelSettings(same, same))

        assertEquals("openai", result.settings.providerId)
        assertEquals("dall-e-3", result.settings.model)
        assertNull(result.ref)
        assertEquals("连接槽字段不该被动过", "test-key", result.settings.apiKey)
        assertEquals("连接槽字段不该被动过", "https://x/v1", result.settings.baseUrl)
    }
}

/** 只在测试里用的设置构造：具名参数写全，避免漏字段导致语义漂移。 */
private fun imageRunSettings(
    providerId: String,
    model: String,
    imageModel: String = "",
    translateModel: String = "",
    ocrModel: String = ""
): AppSettings = AppSettings(
    providerId = providerId,
    apiKey = "test-key",
    baseUrl = "https://x/v1",
    model = model,
    imageModel = imageModel,
    translateModel = translateModel,
    ocrModel = ocrModel
)