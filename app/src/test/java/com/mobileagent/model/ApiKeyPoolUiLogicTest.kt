package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ApiKeyPoolUiLogicTest {
    private fun entries() = listOf(
        ApiKeyEntry("a", "A", "secret-a", priority = 10, createdAtEpochMs = 1),
        ApiKeyEntry("b", "B", "secret-b", priority = 20, createdAtEpochMs = 2),
        ApiKeyEntry("c", "C", "secret-c", priority = 30, createdAtEpochMs = 3)
    )

    @Test fun `moving a key down changes actual priority order`() {
        val moved = reorderApiKeyPriority(entries(), fromIndex = 0, toIndex = 2)
        assertEquals(listOf("b", "c", "a"), moved.map { it.id })
        assertEquals(listOf(0, 1, 2), moved.map { it.priority })
    }

    @Test fun `moving a key up changes actual priority order`() {
        val moved = reorderApiKeyPriority(entries(), fromIndex = 2, toIndex = 0)
        assertEquals(listOf("c", "a", "b"), moved.map { it.id })
        assertEquals(listOf(0, 1, 2), moved.map { it.priority })
    }

    @Test fun `invalid move leaves the original entries intact`() {
        val original = entries()
        assertSame(original, reorderApiKeyPriority(original, fromIndex = -1, toIndex = 1))
        assertSame(original, reorderApiKeyPriority(original, fromIndex = 0, toIndex = 3))
    }
}
