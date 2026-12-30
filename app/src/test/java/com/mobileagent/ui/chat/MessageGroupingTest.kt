package com.mobileagent.ui.chat

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageGroupingTest {

    private fun msg(
        id: Long,
        role: String,
        toolCalls: String? = null,
        toolCallId: String? = null,
        content: String = "c$id",
        promptTokens: Int? = null,
        completionTokens: Int? = null,
        durationMs: Long? = null,
        firstTokenMs: Long? = null,
        cachedTokens: Int? = null,
        model: String? = null
    ) = MessageEntity(
        id = id,
        sessionId = 1,
        role = role,
        content = content,
        toolCallsJson = toolCalls,
        toolCallId = toolCallId,
        name = null,
        model = model,
        status = STATUS_OK,
        createdAt = id,
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        cachedTokens = cachedTokens,
        durationMs = durationMs,
        firstTokenMs = firstTokenMs
    )

    private fun toolCalls(vararg names: String): String =
        names.joinToString(prefix = "[", postfix = "]") { name ->
            """{"id":"call_$name","function":{"name":"$name","arguments":"{}"}}"""
        }

    private fun user(id: Long) = msg(id, ROLE_USER)
    private fun final(id: Long) = msg(id, ROLE_ASSISTANT)
    private fun run(id: Long, vararg tools: String) =
        msg(id, ROLE_ASSISTANT, toolCalls = toolCalls(*tools))
    private fun tool(id: Long, callId: String) = msg(id, ROLE_TOOL, toolCallId = callId)

    private fun ids(items: List<ChatItem>) = items.map { it.anchorId }

    private fun runOf(items: List<ChatItem>, index: Int): AssistantRun =
        items[index] as AssistantRun

    @Test
    fun skipsToolMessages() {
        val items = MessageGrouping.group(
            listOf(user(1), run(2, "http_fetch"), tool(3, "call_http_fetch"), final(4))
        )

        assertEquals(listOf(1L, 2L), ids(items))
        assertTrue(items[0] is UserItem)
        assertTrue(items[1] is AssistantRun)
    }

    @Test
    fun consecutiveAssistantRoundsMergeIntoOneItem() {
        // 中间轮不再各自占一个大气泡：收进同一个 AssistantRun
        val items = MessageGrouping.group(listOf(user(1), run(2, "a"), run(3, "b"), final(4)))

        assertEquals(listOf(1L, 2L), ids(items))
        val group = runOf(items, 1)
        assertEquals(listOf(2L, 3L, 4L), group.messages.map { it.id })
        assertEquals(4L, group.finalMessage?.id)
        assertEquals(listOf(2L, 3L), group.intermediateRounds.map { it.id })
        assertFalse(group.isSingle)
    }

    @Test
    fun singleAssistantMessageIsItsOwnRun() {
        // 单轮问答：合并后退化成单条 AssistantRun，视觉与逐条气泡一致
        val items = MessageGrouping.group(listOf(user(1), final(2)))

        assertEquals(listOf(1L, 2L), ids(items))
        val group = runOf(items, 1)
        assertTrue(group.isSingle)
        assertEquals(listOf(2L), group.messages.map { it.id })
        assertEquals(2L, group.finalMessage?.id)
        assertTrue(group.intermediateRounds.isEmpty())
    }

    @Test
    fun userMessageStartsANewGroup() {
        val items = MessageGrouping.group(
            listOf(run(1, "a"), user(2), run(3, "b"), final(4), user(5), final(6))
        )

        assertEquals(listOf(1L, 2L, 3L, 5L, 6L), ids(items))
        assertEquals(listOf(1L), runOf(items, 0).messages.map { it.id })
        assertEquals(listOf(3L, 4L), runOf(items, 2).messages.map { it.id })
        assertEquals(listOf(6L), runOf(items, 4).messages.map { it.id })
    }

    @Test
    fun trailingIntermediateRoundsAreKept() {
        // 没有最终回答（中断/异常终止）时，中间轮也要留在列表里
        val items = MessageGrouping.group(listOf(run(1, "a"), run(2, "b")))

        assertEquals(listOf(1L), ids(items))
        val group = runOf(items, 0)
        assertEquals(listOf(1L, 2L), group.messages.map { it.id })
        assertNull(group.finalMessage)
        assertEquals(listOf(1L, 2L), group.intermediateRounds.map { it.id })
        // 没有最终回答时，长按菜单等操作落到最后一条
        assertEquals(2L, group.actionTarget.id)
    }

    @Test
    fun emptyInputProducesNoItems() {
        assertTrue(MessageGrouping.group(emptyList()).isEmpty())
    }

    @Test
    fun keysAndContainsId() {
        val items = MessageGrouping.group(
            listOf(user(1), run(2, "a"), final(3), tool(4, "call_a"))
        )

        assertEquals("u-1", items[0].key)
        assertEquals("a-2", items[1].key)
        assertTrue(items[0].containsId(1L))
        assertFalse(items[0].containsId(2L))
        assertTrue(items[1].containsId(2L))
        assertTrue(items[1].containsId(3L))
        assertFalse(items[1].containsId(1L))
        // 工具消息不参与分组（只在气泡内的工具行展开），不属于任何显示项
        assertFalse(items[1].containsId(4L))
        // 条数不变时 key 稳定（Compose 列表不重建）
        val again = MessageGrouping.group(
            listOf(user(1), run(2, "a"), final(3), tool(4, "call_a"))
        )
        assertEquals(items.map { it.key }, again.map { it.key })
    }

    @Test
    fun lastContentLengthFollowsLastMessage() {
        val items = MessageGrouping.group(listOf(user(1), run(2, "a"), final(3)))

        assertEquals(2, items[0].lastContentLength) // "c1"
        assertEquals(2, items[1].lastContentLength) // 末条 final(3) = "c3"
    }

    @Test
    fun modelNameTakesLastNonBlank() {
        val items = MessageGrouping.group(
            listOf(
                msg(1, ROLE_ASSISTANT, toolCalls = toolCalls("a"), model = "gpt-4o"),
                msg(2, ROLE_ASSISTANT, model = ""),
                msg(3, ROLE_ASSISTANT, model = null),
                msg(4, ROLE_ASSISTANT, model = "gpt-4o-mini")
            )
        )

        assertEquals("gpt-4o-mini", runOf(items, 0).model)
    }

    @Test
    fun runMetaSumsAcrossRounds() {
        val messages = listOf(
            msg(1, ROLE_ASSISTANT, toolCalls = toolCalls("a"),
                promptTokens = 100, completionTokens = 10, durationMs = 1000, firstTokenMs = 200, cachedTokens = 40),
            msg(2, ROLE_ASSISTANT, toolCalls = toolCalls("b"),
                promptTokens = 200, completionTokens = 20, durationMs = 2000, firstTokenMs = 300, cachedTokens = 60),
            msg(3, ROLE_ASSISTANT,
                promptTokens = 300, completionTokens = 30, durationMs = 3000, firstTokenMs = 400)
        )
        val meta = MessageGrouping.runMeta(messages)

        assertEquals(600, meta.promptTokens)
        assertEquals(60, meta.completionTokens)
        assertEquals(6000L, meta.durationMs)
        assertEquals(900L, meta.firstTokenMs)
        assertEquals(100, meta.cachedTokens)
    }

    @Test
    fun runMetaTreatsMissingFieldsAsZero() {
        val meta = MessageGrouping.runMeta(
            listOf(msg(1, ROLE_ASSISTANT, promptTokens = 5, completionTokens = 1))
        )

        assertEquals(5, meta.promptTokens)
        assertEquals(1, meta.completionTokens)
        assertEquals(0L, meta.durationMs)
        assertEquals(0L, meta.firstTokenMs)
        assertEquals(0, meta.cachedTokens)
    }

    @Test
    fun preservesOriginalOrderAndIdentity() {
        val messages = listOf(user(5), run(2, "a"), final(9))
        val items = MessageGrouping.group(messages)

        assertEquals(2, items.size)
        assertTrue(items[1] is AssistantRun)
        // 分组不改顺序、不复制消息对象
        assertEquals(
            listOf<MessageEntity>(messages[0], messages[1], messages[2]),
            listOf((items[0] as UserItem).message) + runOf(items, 1).messages
        )
    }

    @Test
    fun blankOrMalformedToolCallsMeanFinalAnswer() {
        assertFalse(MessageGrouping.isIntermediate(final(1)))
        assertFalse(MessageGrouping.isIntermediate(msg(2, ROLE_ASSISTANT, toolCalls = "")))
        assertFalse(MessageGrouping.isIntermediate(msg(3, ROLE_ASSISTANT, toolCalls = "[]")))
        assertFalse(MessageGrouping.isIntermediate(msg(4, ROLE_ASSISTANT, toolCalls = "not json")))
        assertTrue(MessageGrouping.isIntermediate(run(5, "a")))
        // 用户消息带 toolCallsJson 也不算中间轮（按角色判定）
        assertFalse(MessageGrouping.isIntermediate(msg(6, ROLE_USER, toolCalls = toolCalls("a"))))
    }

    @Test
    fun placeholderNarrationIsNotRendered() {
        // AgentRunner 在模型这轮只发工具调用时会写死占位符，不能显示给用户
        assertNull(MessageGrouping.narrationText(RUN_PLACEHOLDER_CONTENT))
        assertNull(MessageGrouping.narrationText(""))
        assertNull(MessageGrouping.narrationText("   "))
        assertNull(MessageGrouping.narrationText("${RUN_PLACEHOLDER_CONTENT}\n"))
    }

    @Test
    fun realNarrationIsRendered() {
        assertEquals("我先看一下工作区结构。", MessageGrouping.narrationText("我先看一下工作区结构。"))
        // 前后空白被 trim 掉
        assertEquals("先查文件", MessageGrouping.narrationText("\n  先查文件 \t"))
        // 占位符只是内容的一部分时仍算有话要说
        assertEquals(
            "${RUN_PLACEHOLDER_CONTENT}，我先查一下文件。",
            MessageGrouping.narrationText("${RUN_PLACEHOLDER_CONTENT}，我先查一下文件。")
        )
    }

    @Test
    fun activeTrailingAssistantIgnoresCompletedTurnBehindNewUserMessage() {
        val completed = listOf(user(1), run(2, "a"), tool(3, "a"), final(4), user(5))
        assertNull(MessageGrouping.activeTrailingAssistant(completed))

        val abortedThenNewUser = listOf(user(1), run(2, "a"), tool(3, "a"), user(4))
        assertNull(MessageGrouping.activeTrailingAssistant(abortedThenNewUser))

        val activeWithToolReceipt = listOf(user(1), run(2, "a"), tool(3, "a"))
        assertEquals(2L, MessageGrouping.activeTrailingAssistant(activeWithToolReceipt)?.id)

        val activeFinal = listOf(user(1), final(2))
        assertEquals(2L, MessageGrouping.activeTrailingAssistant(activeFinal)?.id)
    }

    @Test
    fun earlierNonToolRoundIsNotPromotedToFinalWhenLaterToolRoundExists() {
        val items = MessageGrouping.group(listOf(user(1), run(2, "a"), final(3), run(4, "b")))
        val group = runOf(items, 1)
        assertNull(group.finalMessage)
        assertEquals(listOf(2L, 3L, 4L), group.intermediateRounds.map { it.id })
    }
}
