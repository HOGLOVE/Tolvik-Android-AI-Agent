package com.mobileagent.model

import org.junit.Assert.*
import org.junit.Test

/** WP-3.2 模型参数预设纯函数测试。 */
class ChatParamPresetTest {

    @Test
    fun `encode decode round trip`() {
        val presets = listOf(
            ChatParamPreset("param-1", "写作", temperature = 0.9, thinkingLevel = "HIGH"),
            ChatParamPreset("param-2", "代码", temperature = 0.2, perfMode = "SLOW")
        )
        val decoded = decodeChatParamPresets(encodeChatParamPresets(presets))
        assertEquals(presets, decoded)
    }

    @Test
    fun `blank and malformed decode to empty`() {
        assertEquals(emptyList<ChatParamPreset>(), decodeChatParamPresets(null))
        assertEquals(emptyList<ChatParamPreset>(), decodeChatParamPresets("{broken"))
    }

    @Test
    fun `unusable presets are filtered`() {
        val raw = encodeChatParamPresets(listOf(ChatParamPreset("", "no id"), ChatParamPreset("ok", "")))
        assertTrue(decodeChatParamPresets(raw).isEmpty())
    }

    @Test
    fun `upsert replaces same id and same name`() {
        val base = listOf(ChatParamPreset("a", "写作", 0.5), ChatParamPreset("b", "代码", 0.2))
        val byId = upsertChatParamPreset(base, ChatParamPreset("a", "写作新", 0.9))
        assertEquals(2, byId.size)
        assertEquals("写作新", byId.first { it.id == "a" }.name)
        val byName = upsertChatParamPreset(base, ChatParamPreset("c", "写作", 0.7))
        assertEquals(2, byName.size)
        assertTrue(byName.none { it.id == "a" })
    }

    @Test
    fun `next id avoids collisions`() {
        val presets = listOf(ChatParamPreset("param-1", "a"), ChatParamPreset("param-2", "b"))
        assertEquals("param-3", nextChatParamPresetId(presets))
    }

    @Test
    fun `bindings round trip and persona key is string id`() {
        val bindings = ChatParamBindings(mapOf("-1" to "param-1", "5" to "param-2"))
        assertEquals(bindings, decodeChatParamBindings(encodeChatParamBindings(bindings)))
        assertEquals("param-1", bindingForPersona(bindings, -1))
        assertEquals("param-2", bindingForPersona(bindings, 5))
        assertNull(bindingForPersona(bindings, 99))
    }

    @Test
    fun `set and clear binding`() {
        var b = ChatParamBindings()
        b = setPersonaBinding(b, 3, "param-x")
        assertEquals("param-x", bindingForPersona(b, 3))
        b = setPersonaBinding(b, 3, null)
        assertNull(bindingForPersona(b, 3))
    }

    @Test
    fun `effective temperature drops for locked family`() {
        val preset = ChatParamPreset("a", "locked", temperature = 0.7)
        assertNull(effectiveTemperature(preset, "kimi-k3"))
        assertEquals(0.7, effectiveTemperature(preset, "gpt-4o")!!, 0.0001)
    }
}
