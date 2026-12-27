package com.mobileagent.agent.sidecar

import com.mobileagent.agent.ContextCompressor
import com.mobileagent.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 旁路能力的**生效判定**回归网：`effectiveSidecarPrompts()` 与 `isSidecarEnabled()`。
 *
 * 这两处是「用户设置 → 实际请求」的唯一收口，坏掉的形态都很隐蔽：
 * - 回退漏判空白 → 旁路请求只剩一句空白指令，模型凭空编标题/摘要；
 * - 覆盖连素材一起顶掉 → 有指令没材料，输出照样「成功」但内容是幻觉；
 * - 开关语义漂移 → 用户在设置页关掉、程序还在跑（白花钱）。
 *
 * 全部纯 JVM：只构造 [AppSettings] 并调纯函数，不发任何请求。
 */
class SidecarSettingsTest {

    private val defaults = SidecarPrompts.Default

    @Test
    fun `全空覆盖时返回内置实现本体`() {
        val settings = AppSettings()

        assertSame(
            "没有任何覆盖时必须返回 [SidecarPrompts.Default] 本体（引用相同），" +
                "复制一份会让调用点行为悄悄偏离内置实现",
            defaults,
            settings.effectiveSidecarPrompts()
        )

        // 引用相同还不够：四个 lambda 的实际产物也要逐字节一致。
        val effective = settings.effectiveSidecarPrompts()
        assertEquals(
            defaults.title("用户问题", "助手回答"),
            effective.title("用户问题", "助手回答")
        )
        assertEquals(defaults.memory("", "用户: 你好"), effective.memory("", "用户: 你好"))
        assertEquals(defaults.summary(null, "用户: 你好", false), effective.summary(null, "用户: 你好", false))
        assertEquals(defaults.summary("旧摘要", "用户: 你好", true), effective.summary("旧摘要", "用户: 你好", true))
        assertEquals(defaults.plan("把台灯打开"), effective.plan("把台灯打开"))
    }

    @Test
    fun `title 覆盖以覆盖文本开头且素材照旧追加`() {
        val override = "只输出一个不超过六个字的标题"
        val settings = AppSettings(sidecarPrompts = mapOf("title" to override))

        val prompt = settings.effectiveSidecarPrompts().title("首轮用户问题", "首轮助手回答")

        assertTrue("覆盖文本必须在开头（它是指令正文）：\n$prompt", prompt.startsWith(override))
        assertTrue("素材被顶掉就只剩指令，模型只能编一个标题：\n$prompt", prompt.contains("首轮用户问题"))
        assertTrue("助手回答同样要保留", prompt.contains("首轮助手回答"))
        assertFalse(
            "既然用覆盖文本，就不该再混进默认指令的措辞：\n$prompt",
            prompt.contains("中文不超过 32 个汉字")
        )
    }

    @Test
    fun `纯空白覆盖值回退默认`() {
        val settings = AppSettings(
            sidecarPrompts = mapOf("title" to "   ", "summary" to "\n\t ", "plan" to "")
        )

        assertSame(
            "空白覆盖不是覆盖：四条都空白等于什么都没配",
            defaults,
            settings.effectiveSidecarPrompts()
        )
    }

    @Test
    fun `summary 覆盖在 strict 时仍在末尾追加一次重试措辞`() {
        val hint = ContextCompressor.STRICT_HINT
        val override = "按七个小节重写摘要，缺一节算失败"
        val settings = AppSettings(sidecarPrompts = mapOf("summary" to override))

        val strict = settings.effectiveSidecarPrompts().summary(null, "用户: 继续", true)
        assertTrue("覆盖文本必须在开头：\n$strict", strict.startsWith(override))
        assertTrue("新增转录必须仍进产物", strict.contains("用户: 继续"))
        assertTrue(
            "strict 措辞是「上次没通过校验」的补救，覆盖文案不能把它顶掉：\n$strict",
            strict.endsWith(hint)
        )
        assertEquals("末尾只追加一次", 1, strict.split(hint).size - 1)

        val loose = settings.effectiveSidecarPrompts().summary(null, "用户: 继续", false)
        assertEquals("非 strict 不得追加", 0, loose.split(hint).size - 1)
    }

    @Test
    fun `开关缺键视为启用而 memory 只认 autoMemory`() {
        assertTrue(
            "缺键 = 沿用加新开关之前的行为（启用），否则老用户升级后四项全静默失效",
            AppSettings(sidecarEnabled = emptyMap()).isSidecarEnabled(SidecarKind.TITLE)
        )

        assertFalse(
            "显式关掉必须生效",
            AppSettings(sidecarEnabled = mapOf("title" to false)).isSidecarEnabled(SidecarKind.TITLE)
        )

        assertTrue(
            "autoMemory 是记忆抽取的老开关，开着且没配新键时应当启用",
            AppSettings(autoMemory = true, sidecarEnabled = emptyMap()).isSidecarEnabled(SidecarKind.MEMORY)
        )

        assertFalse(
            "记忆抽取只认 autoMemory：sidecarEnabled 里就算写了 memory=true 也不能把它顶起来，" +
                "否则同一个能力有两个开关，用户在设置页关掉一个、另一个仍在跑",
            AppSettings(autoMemory = false, sidecarEnabled = mapOf("memory" to true))
                .isSidecarEnabled(SidecarKind.MEMORY)
        )
    }
}