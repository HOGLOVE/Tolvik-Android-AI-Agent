package com.mobileagent.ui.chat

import com.mobileagent.model.ThinkingLevel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 错误横幅「降档重试」的判据与降档规则（1.23.118 UI 入口）。
 *
 * 判据与降档规则直接测纯函数；[ChatViewModel.retryLowerThinking] 的时序不变量
 * （降档覆盖随本次派发显式传下去 / 先删旧提问再派发 / 写库失败不派发）藏在协程里，
 * 项目无 Robolectric 无法实例化 AndroidViewModel，故按 `TaskProgressTerminalTest` 的
 * 既有做法用源码级护栏断言锁定。
 */
class ChatRetryLowerThinkingTest {

    @Test
    fun `budget error text is recognized`() {
        val msg = "本轮请求估算约 130000 tokens，超过模型输入预算 128000 tokens（上下文 131072，" +
            "预留输出 4096，安全余量 2048）。已尝试自动降档（思考档位 high→low）并压缩最老历史仍不足。" +
            "可依次尝试：① 把思考档位调低一档后重发；② 停用部分插件；③ 在设置里确认上下文窗口与最大输出 tokens；④ 新建会话。"
        assertTrue(isInputBudgetExceededError(msg))
    }

    @Test
    fun `other errors are not treated as budget errors`() {
        assertFalse(isInputBudgetExceededError("HTTP 401: Unauthorized"))
        assertFalse(isInputBudgetExceededError("HTTP 429: rate limit exceeded"))
        assertFalse(isInputBudgetExceededError("网络连接超时"))
        assertFalse(isInputBudgetExceededError(""))
        assertFalse(isInputBudgetExceededError(null))
    }

    @Test
    fun `truncated humanized budget error still recognized`() {
        // humanizeError 会在 200 字符处截断，关键词必须在截断前保留
        val full = "本轮请求估算约 130000 tokens，超过模型输入预算 128000 tokens（上下文 131072，" +
            "预留输出 4096，安全余量 2048）。" + "x".repeat(300)
        assertTrue(isInputBudgetExceededError(full.take(200)))
    }

    @Test
    fun `lower thinking walks down one step at a time`() {
        assertEquals(ThinkingLevel.HIGH, lowerThinkingLevel(ThinkingLevel.MAX))
        assertEquals(ThinkingLevel.MEDIUM, lowerThinkingLevel(ThinkingLevel.HIGH))
        assertEquals(ThinkingLevel.LOW, lowerThinkingLevel(ThinkingLevel.MEDIUM))
    }

    @Test
    fun `lowest levels cannot go lower`() {
        assertNull(lowerThinkingLevel(ThinkingLevel.LOW))
        assertNull(lowerThinkingLevel(ThinkingLevel.OFF))
        assertNull(lowerThinkingLevel(null))
    }

    @Test
    fun `chain from max reaches low in three steps`() {
        var level: ThinkingLevel? = ThinkingLevel.MAX
        val visited = mutableListOf<ThinkingLevel>()
        while (level != null) {
            visited += level
            level = lowerThinkingLevel(level)
        }
        assertEquals(
            listOf(ThinkingLevel.MAX, ThinkingLevel.HIGH, ThinkingLevel.MEDIUM, ThinkingLevel.LOW),
            visited
        )
    }

    /** 读出 `fun retryLowerThinking()` 到下一个成员函数之前的源码段（缩进 4 空格的 `fun `）。 */
    private fun retryLowerThinkingSource(): String {
        val relative = "app/src/main/java/com/mobileagent/ui/chat/ChatViewModel.kt"
        // Gradle 单测的 user.dir 是模块目录（/workspace/app）：向上逐级找项目根，不硬编码绝对路径。
        val source = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
            .map { File(it, relative) }
            .firstOrNull { it.exists() }
            ?: File(relative)
        assertTrue(
            "找不到 ChatViewModel.kt（user.dir=${System.getProperty("user.dir")}）：" +
                source.absolutePath,
            source.exists()
        )
        val lines = source.readLines()
        val start = lines.indexOfFirst { it.trim() == "fun retryLowerThinking() {" }
        assertTrue("ChatViewModel 里找不到 fun retryLowerThinking()", start >= 0)
        // 函数体到下一个 4 空格缩进的成员声明（`fun ` / `private fun `）为止
        val end = (start + 1 until lines.size).firstOrNull { i ->
            lines[i].startsWith("    fun ") || lines[i].startsWith("    private fun ")
        } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    @Test
    fun `降档覆盖随本次派发显式传下去`() {
        // resolveDispatchConfig 优先读 Room 会话行，刚写完库的 Flow 刷新还没到：
        // 不显式把降档后的覆盖塞进 payload，派发会拿旧档位重跑一次（按钮点了等于没点）。
        val src = retryLowerThinkingSource()
        assertTrue(
            "retryLowerThinking 必须用 merge(thinkingLevel = next) 保留模型/节奏，只换思考档",
            src.contains("val override = config.override.merge(thinkingLevel = next)")
        )
        assertTrue(
            "降档后的 override 必须写回会话覆盖并随 payload 派发",
            src.contains("_state.update { it.copy(sessionOverride = override, error = null) }")
        )
        val payloadBlock = src.substringAfter("val payload = buildSendPayload(", "")
        assertTrue(
            "buildSendPayload 必须收到 override = override",
            payloadBlock.contains("override = override")
        )
    }

    @Test
    fun `先删旧提问再派发`() {
        // 重发会再落一条用户消息；不先删旧的那条，历史里会出现两条一模一样的提问。
        val src = retryLowerThinkingSource()
        val deleteAt = src.indexOf("deleteMessagesFrom(sessionId, lastUser.id)")
        val dispatchAt = src.indexOf("launchDispatch(payload, fromInput = false)")
        assertTrue("缺少 deleteMessagesFrom(sessionId, lastUser.id)", deleteAt >= 0)
        assertTrue("缺少 launchDispatch(payload, fromInput = false)", dispatchAt >= 0)
        assertTrue("删除旧提问必须发生在派发之前", deleteAt < dispatchAt)
    }

    @Test
    fun `写库失败不派发`() {
        // updateRunOverrides 抛错时只提示 chat_retry_write_failed 并 return@launch：
        // 否则界面显示降档了、实际派发还是旧档位（state 与库不一致）。
        val src = retryLowerThinkingSource()
        val failAt = src.indexOf("str(R.string.chat_retry_write_failed)")
        assertTrue("缺少写库失败提示 chat_retry_write_failed", failAt >= 0)
        val afterFail = src.substring(failAt)
        val returnAt = afterFail.indexOf("return@launch")
        assertTrue("写库失败分支必须 return@launch", returnAt >= 0)
        assertTrue(
            "写库失败分支在 return@launch 之前不能派发",
            !afterFail.substring(0, returnAt).contains("launchDispatch")
        )
    }
}
