package com.mobileagent.ui.chat

import com.mobileagent.model.SessionEntity
import com.mobileagent.model.SessionOverride
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同助手多会话并发的派发快照（P0）。
 *
 * 缺陷复现：会话 A 覆盖 Kimi、会话 B 覆盖 DeepSeek，界面停在 B 时 `drainAny` 派发了
 * A 的排队条目 —— 旧实现从 `_state` 读当前会话的覆盖，于是 A 的消息带着 B 的
 * 供应商 / 模型 / Key 发出去。[resolveDispatchConfig] 把采集点前移到入队时刻。
 */
class ChatDispatchSnapshotTest {

    private fun session(
        id: Long,
        personaId: Long = -1,
        provider: String? = null,
        model: String? = null
    ) = SessionEntity(
        id = id,
        title = "s$id",
        createdAt = 0L,
        updatedAt = 0L,
        personaId = personaId,
        providerOverride = provider,
        modelOverride = model
    )

    private val kimi = SessionOverride(providerId = "kimi", model = "kimi-k2")
    private val deepseek = SessionOverride(providerId = "deepseek", model = "deepseek-chat")

    @Test
    fun `派发别的会话的排队条目时用该会话的覆盖`() {
        val config = resolveDispatchConfig(
            sessionId = 1L,
            sessions = listOf(
                session(1L, personaId = 10L, provider = "kimi", model = "kimi-k2"),
                session(2L, personaId = 20L, provider = "deepseek", model = "deepseek-chat")
            ),
            knownPersonaIds = mapOf(1L to 10L, 2L to 20L),
            currentOverride = deepseek // 界面停在会话 B
        )
        assertEquals(kimi, config.override)
        assertEquals(10L, config.personaId)
    }

    @Test
    fun `会话行缺失时回退当前界面覆盖`() {
        val config = resolveDispatchConfig(
            sessionId = 3L,
            sessions = listOf(session(1L, provider = "kimi", model = "kimi-k2")),
            knownPersonaIds = emptyMap(),
            currentOverride = deepseek
        )
        assertEquals(deepseek, config.override)
        assertNull(config.personaId)
    }

    @Test
    fun `助手归属优先取已知映射而不是会话行`() {
        val config = resolveDispatchConfig(
            sessionId = 1L,
            sessions = listOf(session(1L, personaId = 99L)),
            knownPersonaIds = mapOf(1L to 10L),
            currentOverride = SessionOverride.NONE
        )
        assertEquals(10L, config.personaId)
    }

    @Test
    fun `无映射时退回会话行上的助手`() {
        val config = resolveDispatchConfig(
            sessionId = 1L,
            sessions = listOf(session(1L, personaId = 99L)),
            knownPersonaIds = emptyMap(),
            currentOverride = SessionOverride.NONE
        )
        assertEquals(99L, config.personaId)
    }

    @Test
    fun `buildSendPayload 默认不携带覆盖与助手`() {
        val payload = buildSendPayload(1L, "hi", emptyList(), null)
        assertTrue(payload.override.isEmpty)
        assertNull(payload.personaId)
        assertEquals("hi", payload.typedText)
    }

    @Test
    fun `buildSendPayload 固化传入的覆盖与助手`() {
        val payload = buildSendPayload(
            1L, "hi", emptyList(), null,
            override = kimi, personaId = 10L
        )
        assertEquals(kimi, payload.override)
        assertEquals(10L, payload.personaId)
    }

    @Test
    fun `QueuedMessage 旧构造点仍可编译且默认继承全局`() {
        val item = QueuedMessage(1L, "next") // 老写法：只有 sessionId + text
        assertTrue(item.override.isEmpty)
        assertNull(item.personaId)
        assertTrue(item.attachments.isEmpty())
    }
}