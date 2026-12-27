package com.mobileagent.data.repo

import com.mobileagent.model.PERSONA_MEMORY_ALL
import com.mobileagent.model.PERSONA_MEMORY_GLOBAL_ONLY
import com.mobileagent.model.PERSONA_MEMORY_OFF
import com.mobileagent.model.PersonaEntity
import com.mobileagent.ui.settings.screens.splitMemoryPreview
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonaMemoryPolicyTest {

    private val compatJson = Json { ignoreUnknownKeys = true }

    private fun persona(
        memoryMode: String = PERSONA_MEMORY_ALL,
        autoMemoryEnabled: Boolean = true
    ) = PersonaEntity(
        id = 1L,
        name = "Test",
        systemPrompt = "",
        createdAt = 1L,
        updatedAt = 1L,
        memoryMode = memoryMode,
        autoMemoryEnabled = autoMemoryEnabled
    )

    @Test
    fun `normalizedMemoryMode falls back unknown values to all`() {
        assertEquals(PERSONA_MEMORY_ALL, persona(PERSONA_MEMORY_ALL).normalizedMemoryMode())
        assertEquals(PERSONA_MEMORY_GLOBAL_ONLY, persona(PERSONA_MEMORY_GLOBAL_ONLY).normalizedMemoryMode())
        assertEquals(PERSONA_MEMORY_OFF, persona(PERSONA_MEMORY_OFF).normalizedMemoryMode())
        assertEquals(PERSONA_MEMORY_ALL, persona("unexpected").normalizedMemoryMode())
    }

    @Test
    fun `allowsAutoMemory requires all mode and autoMemoryEnabled true`() {
        assertTrue(persona(PERSONA_MEMORY_ALL, autoMemoryEnabled = true).allowsAutoMemory())
        assertFalse(persona(PERSONA_MEMORY_ALL, autoMemoryEnabled = false).allowsAutoMemory())
        assertFalse(persona(PERSONA_MEMORY_GLOBAL_ONLY, autoMemoryEnabled = true).allowsAutoMemory())
        assertFalse(persona(PERSONA_MEMORY_OFF, autoMemoryEnabled = true).allowsAutoMemory())
    }

    @Test
    fun `splitMemoryPreview avoids duplicating first sentence in body`() {
        val (title1, rest1) = splitMemoryPreview("第一句总结。第二句补充细节。")
        assertEquals("第一句总结。", title1)
        assertEquals("第二句补充细节。", rest1)

        val (title2, rest2) = splitMemoryPreview("首行标题\n第二行内容")
        assertEquals("首行标题", title2)
        assertEquals("第二行内容", rest2)

        val (title3, rest3) = splitMemoryPreview("短记忆")
        assertEquals("短记忆", title3)
        assertEquals("", rest3)
    }

    @Test
    fun `legacy PersonaEntity json without memory fields defaults to all and auto true`() {
        val legacyJson = """{"id":3,"name":"Old","systemPrompt":"hi","createdAt":10,"updatedAt":20}"""
        val decoded = compatJson.decodeFromString(PersonaEntity.serializer(), legacyJson)
        assertEquals(PERSONA_MEMORY_ALL, decoded.memoryMode)
        assertTrue(decoded.autoMemoryEnabled)
        assertTrue(decoded.allowsAutoMemory())
    }
}
