package com.mobileagent.data.export

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.SessionEntity
import org.junit.Assert.*
import org.junit.Test

/** WP-3.1 会话导出纯函数测试：不碰 Android，JVM 直跑。 */
class ConversationExporterTest {

    private fun session(title: String = "测试会话") = SessionEntity(
        id = 1, title = title, createdAt = 1000, updatedAt = 2000
    )

    private fun msg(
        id: Long,
        role: String,
        content: String,
        attachments: String? = null,
        reasoning: String? = null,
        toolCalls: String? = null
    ) = MessageEntity(
        id = id, sessionId = 1, role = role, content = content,
        toolCallsJson = toolCalls, toolCallId = null, name = null, model = null,
        status = "ok", createdAt = 1000 + id, attachmentsJson = attachments,
        reasoningContent = reasoning
    )

    @Test
    fun `empty session emits header only`() {
        val md = exportConversationMarkdown(session(), emptyList())
        assertTrue(md.contains("# 测试会话"))
        assertTrue(md.contains("0 messages"))
    }

    @Test
    fun `markdown keeps emoji and unicode intact`() {
        val md = exportConversationMarkdown(session(), listOf(msg(1, "user", "你好🙂 café")))
        assertTrue(md.contains("你好🙂 café"))
    }

    @Test
    fun `secrets are redacted in title content reasoning and tool output`() {
        val fake = "ghp_1234567890abcdefghijklmnopqrstuvwxyz"
        val md = exportConversationMarkdown(
            session("token $fake"),
            listOf(
                msg(1, "assistant", "key=$fake", reasoning = "think $fake", toolCalls = "{\"t\":\"$fake\"}")
            ),
            ExportOptions(includeReasoning = true, includeToolOutput = true)
        )
        assertFalse(md.contains(fake))
        assertTrue(md.contains(EXPORT_REDACTED))
    }

    @Test
    fun `fence grows beyond longest backtick run`() {
        assertEquals("```", fenceFor("plain"))
        val fence = fenceFor("a ``` fence ``` end")
        assertTrue(fence.length >= 4)
        assertTrue(fence.all { it == '`' })
    }

    @Test
    fun `fenced reasoning with triple backticks does not break structure`() {
        // 正文 content 是普通 Markdown（用户可自己写代码块），不加围栏；
        // 只有 reasoning / tool 块用 fenceFor 包动态围栏，正文里有更长反引号串也不能提前闭合。
        val md = exportConversationMarkdown(
            session(),
            listOf(msg(1, "assistant", "reply", reasoning = "```reasoning```")),
            ExportOptions(includeReasoning = true)
        )
        assertTrue("外层围栏必须比 reasoning 的 3 连反引号更长", md.contains("````"))
    }

    @Test
    fun `attachment ref keeps name but drops private absolute path`() {
        val json = "[{\"path\":\"/data/user/0/com.mobileagent/files/secret.txt\",\"name\":\"secret.txt\",\"mime\":\"text/plain\",\"kind\":\"text\"}]"
        val refs = safeAttachmentRefs(json)
        assertEquals(listOf("text:secret.txt"), refs)
        mdHasNoPath(exportConversationMarkdown(session(), listOf(msg(1, "user", "x", attachments = json))))
    }

    private fun mdHasNoPath(md: String) {
        assertFalse(md.contains("/data/user/0"))
    }

    @Test
    fun `tool output and reasoning excluded by default`() {
        val md = exportConversationMarkdown(
            session(), listOf(msg(1, "assistant", "answer", reasoning = "SECRET_THINK", toolCalls = "SECRET_TOOL"))
        )
        assertFalse(md.contains("SECRET_THINK"))
        assertFalse(md.contains("SECRET_TOOL"))
    }

    @Test
    fun `json export is valid and redacts secrets`() {
        val fake = "sk-abcdefghijklmnopqrstuvwxyz012345"
        val json = exportConversationJson(session(), listOf(msg(1, "user", "key $fake")))
        assertFalse(json.contains(fake))
        assertTrue(json.contains(EXPORT_REDACTED))
        assertTrue(json.contains("\"messageCount\":1"))
        assertTrue(json.contains("\"role\":\"user\""))
    }

    @Test
    fun `long session exports every message in order`() {
        val msgs = (1..200L).map { msg(it, "user", "m$it") }
        val md = exportConversationMarkdown(session(), msgs)
        assertTrue(md.contains("200 messages"))
        assertTrue(md.indexOf("m1\n") < md.indexOf("m200"))
    }
}
