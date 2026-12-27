package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_TOOL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompressorAdditionsTest {

    private fun toolMsg(content: String) = MessageEntity(
        sessionId = 1, role = ROLE_TOOL, content = content, toolCallsJson = null,
        toolCallId = "t1", name = "run_shell", model = null, status = "ok", createdAt = 0
    )

    @Test
    fun `messageText preserves error lines from long tool output`() {
        val junk = "log line\n".repeat(3000)
        val content = junk + "error: cannot find symbol Foo\n" + junk
        val text = ContextCompressor.messageText(toolMsg(content))
        assertTrue(text.contains("error: cannot find symbol"))
        assertTrue(text.length < content.length)
    }

    @Test
    fun `summary transcript preserves tool names and JSON arguments`() {
        val callJson = """[{"id":"call_1","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"src/A.kt\",\"startLine\":20}"}}]"""
        val assistant = MessageEntity(
            sessionId = 1, role = "assistant", content = "", toolCallsJson = callJson,
            toolCallId = null, name = null, model = null, status = "ok", createdAt = 0
        )
        val prompt = ContextCompressor.buildPrompt(null, listOf(assistant))
        assertTrue(prompt.contains("read_file"))
        assertTrue(prompt.contains("src/A.kt"))
        assertTrue(prompt.contains("startLine"))
    }

    @Test
    fun `validateSummary accepts well formed and rejects broken`() {
        val sections = ContextCompressor.SUMMARY_SECTIONS
        val good = buildString {
            sections.forEachIndexed { i, s ->
                append("## ").append(s).append('\n')
                when (s) {
                    "用户目标" -> append("把搜索页崩溃修好")
                    else -> append("小节内容填充内容填充")
                }
                append('\n')
            }
        }
        assertTrue(ContextCompressor.validateSummary(good))
        assertFalse(ContextCompressor.validateSummary(null))
        assertFalse(ContextCompressor.validateSummary("太短"))
        val missingSection = good.replace("## 错误与解决\n", "\n")
        assertFalse(ContextCompressor.validateSummary(missingSection))
        val emptyGoal = good.replace("把搜索页崩溃修好", "无")
        assertFalse(ContextCompressor.validateSummary(emptyGoal))
    }

    @Test
    fun `validateSummary accepts short goal and h3 subheading inside goal section`() {
        val summary = """
            ## 用户目标
            ### 细节
            修复登录bug
            ## 关键背景
            用户在弱网环境下点击登录后偶现超时，服务端日志显示连接重置。
            ## 决定与结论
            将请求超时调整为 15 秒，并增加一次幂等重试逻辑。
            ## 工具结果与产物
            已定位到 AuthClient.kt 第 42 行超时配置过短。
            ## 错误与解决
            原超时 3 秒导致频繁报错，已改为可配置常量。
            ## 待办事项
            补充弱网重试单元测试并在真机回归验证。
            ## 当前状态
            已完成代码修改，等待本地构建与测试通过。
        """.trimIndent()
        assertTrue(ContextCompressor.validateSummary(summary))
    }

    @Test
    fun `acceptSummary normalizes code fence heading variants and missing empty sections`() {
        val messy = """
            ```markdown
            ### 1. 用户目标
            把上下文压缩稳定性彻底修好
            ##关键背景
            长会话下频繁压缩失败导致历史越积越多，最终触发超长截断。
            **决定与结论：**
            引入分批压缩、提高 maxTokens、并规范化标题变体。
            ## 工具结果与产物
            已修改 ContextCompressor.kt 与 SummaryManager.kt。
            ## 当前状态
            正在补充回归单元测试并准备打包验收。
            ```
        """.trimIndent()
        val accepted = ContextCompressor.acceptSummary(messy)
        assertTrue("应自动修复围栏、标题变体与缺失空小节", accepted != null)
        assertTrue(ContextCompressor.validateSummary(accepted))
        assertTrue(accepted!!.contains("## 错误与解决\n无"))
        assertTrue(accepted.contains("## 待办事项\n无"))
    }

    @Test
    fun `acceptSummary allows custom summary prompt without default Chinese headings`() {
        val customOut = "Goal: refactor the build pipeline and migrate tests to JUnit 5.\nStatus: core module migrated, UI tests pending."
        assertTrue(ContextCompressor.acceptSummary(customOut, isCustomPrompt = true) != null)
        assertFalse(ContextCompressor.acceptSummary("too short", isCustomPrompt = true) != null)
    }

    @Test
    fun `selectCompressBatch caps oversized history and keeps tool call pairs intact`() {
        val msgs = (1L..20L).map { id ->
            MessageEntity(
                id = id,
                sessionId = 1,
                role = if (id == 3L) ROLE_TOOL else "user",
                content = "x".repeat(5000),
                toolCallsJson = null,
                toolCallId = if (id == 3L) "c1" else null,
                name = if (id == 3L) "run_shell" else null,
                model = null,
                status = "ok",
                createdAt = id
            )
        }
        // budget = 14_000 - 2_000 = 12_000；每条 5000+32=5032，前 2 条=10_064 <= 12_000，
        // 第 3 条为 ROLE_TOOL 应一并纳入避免拆散工具调用对。
        val batch = ContextCompressor.selectCompressBatch(
            older = msgs,
            previousSummaryChars = 2_000,
            maxInputChars = 14_000
        )
        assertTrue("应只切出前段批次而非全部 20 条", batch.size == 3)
        assertEquals("切点若紧跟 tool 消息应一并纳入", 3L, batch.last().id)
    }

    @Test
    fun `selectCompressBatch maxMessages keeps trailing tool messages paired`() {
        val msgs = (1L..10L).map { id ->
            MessageEntity(
                id = id,
                sessionId = 1,
                role = if (id in 4L..5L) ROLE_TOOL else if (id == 3L) "assistant" else "user",
                content = "short-$id",
                toolCallsJson = null,
                toolCallId = if (id in 4L..5L) "c$id" else null,
                name = if (id in 4L..5L) "run_shell" else null,
                model = null,
                status = "ok",
                createdAt = id
            )
        }
        val batch = ContextCompressor.selectCompressBatch(
            older = msgs,
            maxMessages = 3
        )
        assertEquals("截断点在 id=3 后紧跟两条 ROLE_TOOL，应一并纳入至 id=5", 5, batch.size)
        assertEquals(5L, batch.last().id)
    }
}
