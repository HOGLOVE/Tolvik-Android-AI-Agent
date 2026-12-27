package com.mobileagent.agent

import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive as JP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务锚点契约（1.21.7 建立；1.21.12 重做判定与措辞）。
 *
 * 长任务几十轮后预算裁剪会把本轮任务原文裁出历史，模型随即「忘了任务/声称没收到任务」。
 * 锚点职责 = 任务原文确实不在历史时，注入一条 system 把它钉回上下文。
 *
 * 1.21.12 修的两类问题：
 * - 误报：旧判定要求 content 与 userText 严格相等，带附件（正文拼了渲染块）与带图
 *   （content 是 JsonArray）两种形态必落空 → 每条带附件追问都会注入，模型还以为丢了任务。
 * - 空锚点：锚定对象是本轮这条消息，而用户常用「好，开工」推进，锚点等于什么都没说。
 */
class TaskAnchorTest {

    private fun userMsg(text: String) = WireMessage(role = ROLE_USER, content = JP(text))
    private fun toolMsg(text: String) = WireMessage(role = ROLE_TOOL, content = JP(text))
    private fun assistantMsg(text: String) = WireMessage(role = ROLE_ASSISTANT, content = JP(text))

    private fun multimodal(text: String) = WireMessage(
        role = ROLE_USER,
        content = buildJsonArray {
            add(buildJsonObject { put("type", "text"); put("text", text) })
            add(buildJsonObject { put("type", "image_url"); put("image_url", "data:image/png;base64,AA") })
        }
    )

    // ---- 不注入的分支 ----

    @Test
    fun `任务原文还在历史里_不注入`() {
        val history = listOf(userMsg("修复登录页"), toolMsg("结果"), userMsg("继续"))
        assertNull(taskAnchorText("修复登录页", history))
    }

    @Test
    fun `带附件追问不再误报_正文是任务原文加渲染块`() {
        // 1.21.12 修复点：正文 = userText + 附件渲染块，旧实现严格相等必落空 →
        // 带附件追问每次都注入锚点，模型因此以为历史被裁、去翻旧会话
        val history = listOf(
            userMsg("修复登录页"),
            assistantMsg("已定位"),
            userMsg("看这个日志\n\n[附件文件 log.txt]\n```\nE/NPE\n```")
        )
        assertNull(taskAnchorText("看这个日志", history))
    }

    @Test
    fun `带图追问不再误报_content是多模态数组`() {
        // 1.21.12 修复点：多模态 content 是 JsonArray，旧实现 (content as? JsonPrimitive) 为 null
        val history = listOf(multimodal("这个界面哪里有问题"), assistantMsg("看着像间距"))
        assertNull(taskAnchorText("这个界面哪里有问题", history))
    }

    @Test
    fun `空白任务不注入`() {
        assertNull(taskAnchorText("", emptyList()))
        assertNull(taskAnchorText("   ", emptyList()))
    }

    // ---- 注入的分支 ----

    @Test
    fun `任务原文被裁掉_注入锚点且含任务原文`() {
        val history = listOf(toolMsg("工具结果A"), toolMsg("工具结果B"))
        val anchor = taskAnchorText("修复登录页并加上注册功能", history)
        assertTrue(anchor != null)
        assertTrue(anchor!!.contains("修复登录页并加上注册功能"))
        assertTrue(anchor.contains("任务锚点"))
    }

    @Test
    fun `锚点措辞不提历史被裁`() {
        // 模型不该知道自己被裁过：写明「因长度裁剪」会让它先去翻会话找任务，而不是继续干活
        val anchor = taskAnchorText("修复登录页", listOf(toolMsg("结果")))!!
        listOf("裁剪", "被裁", "不包含原始任务", "没收到任务").forEach {
            assertFalse("锚点不应含元信息「$it」：$anchor", anchor.contains(it))
        }
    }

    @Test
    fun `推进式短指令_锚点带上文assistant结论`() {
        val prior = "下一步建议：先修 TaskAnchorTest 的误报，再补多模态判据的单测。"
        val seed = taskSeedOf("好，开工", prior)
        val anchor = taskAnchorText("好，开工", listOf(toolMsg("结果")), seed)!!
        assertTrue(anchor.contains("TaskAnchorTest 的误报"))
        assertTrue(anchor.contains("好，开工"))
    }

    @Test
    fun `推进式短指令但上文为空_退回本轮原文`() {
        assertEquals("好，开工", taskSeedOf("好，开工", null))
        assertEquals("好，开工", taskSeedOf("好，开工", "   "))
    }

    @Test
    fun `长任务本身已带目标_不拼接上文assistant`() {
        val task = "把首页的历史卡片改成折叠列表，并补一条空态文案"
        val prior = "无关的上一轮结论"
        assertEquals(task, taskSeedOf(task, prior))
    }

    @Test
    fun `超长任务截断并注明`() {
        val longTask = "任务".repeat(2000) // 4000 字符
        val anchor = taskAnchorText(longTask, emptyList())!!
        assertTrue(anchor.length < longTask.length + 300)
        assertTrue(anchor.contains("原文更长"))
    }

    // ---- 纯函数契约 ----

    @Test
    fun `推进式指令识别`() {
        assertTrue(isContinuationPrompt("开工"))
        assertTrue(isContinuationPrompt("继续"))
        assertTrue(isContinuationPrompt("  Ok  "))
        assertTrue(isContinuationPrompt("好，做完自动发下一版"))
        assertFalse(isContinuationPrompt("把首页的历史卡片改成折叠列表，并补一条空态文案"))
        assertFalse(isContinuationPrompt(""))
        // 超长一律按「自带任务」处理，避免把长正文再拼一遍
        assertFalse(isContinuationPrompt("继续" + "很长的补充说明".repeat(10)))
    }

    @Test
    fun `用户消息文本视图_普通_多模态_空`() {
        assertEquals("hi", userMessageText(JP("hi")))
        assertEquals("hi", userMessageText(multimodal("hi").content))
        assertNull(userMessageText(null))
    }

    @Test
    fun `锚点正文是给system段的纯文本`() {
        // 1.21.12 起函数只产出正文，system 包装交给 buildMessages，便于单测直接断言语义
        val anchor = taskAnchorText("修复登录页", emptyList())!!
        assertTrue(anchor.startsWith("【任务锚点】"))
    }

    // ---- 任务目标行判据（1.21.44）----
    //
    // 病根：旧实现拿「本轮 userText」去 wireHistory 里找自己。本轮消息此刻必然刚插进去，
    // 判定恒为 true，于是 TaskStateBlock.render 永远省略「【任务目标】」行。长任务几十轮后
    // 原文被预算裁出窗口时，模型视野里只剩工具结果与记忆块，目标彻底消失。

    @Test
    fun `本轮消息不能当作任务目标仍在历史里的证据`() {
        // 本轮追问「1234四条，你建议修哪些」必然在历史里（isUserTaskInHistory 恒 true）……
        val history = listOf(userMsg("1234四条，你建议修哪些"))
        assertTrue(isUserTaskInHistory("1234四条，你建议修哪些", history))
        // ……但真正的任务目标「按 1234 四条修代码」早已被裁出窗口 → 必须判 false，
        // 才能让「【任务目标】」行重新出现。这两行判据的分歧就是这个 bug 的全部。
        assertFalse(isTaskGoalInHistory("按 1234 四条修代码并跑单测", history))
    }

    @Test
    fun `任务目标仍在历史里_判true_不再重复注入`() {
        val history = listOf(userMsg("按 1234 四条修代码并跑单测"), toolMsg("结果"))
        assertTrue(isTaskGoalInHistory("按 1234 四条修代码并跑单测", history))
    }

    @Test
    fun `任务目标带附件渲染块在前_仍判在历史里`() {
        // 历史里的 user 正文可能是「任务原文 + 附件渲染块」，用包含比对才不会误报
        val history = listOf(userMsg("按 1234 四条修代码并跑单测\n\n[附件文件 a.log]\n```\nx\n```"))
        assertTrue(isTaskGoalInHistory("按 1234 四条修代码并跑单测", history))
    }

    @Test
    fun `空目标判true_不注入空行`() {
        assertTrue(isTaskGoalInHistory(null, listOf(userMsg("随便说说"))))
        assertTrue(isTaskGoalInHistory("   ", listOf(userMsg("随便说说"))))
    }

    @Test
    fun `目标只出现在assistant或tool消息里_不算在历史里`() {
        // 模型自己复述目标 ≠ 用户原文还在：判定只看 ROLE_USER，否则模型自问自答就能骗过判据
        val history = listOf(assistantMsg("按 1234 四条修代码并跑单测"), toolMsg("按 1234 四条修代码并跑单测"))
        assertFalse(isTaskGoalInHistory("按 1234 四条修代码并跑单测", history))
    }
}
