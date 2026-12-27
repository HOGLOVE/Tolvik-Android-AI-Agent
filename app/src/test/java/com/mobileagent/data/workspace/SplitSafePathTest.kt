package com.mobileagent.data.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitSafePathTest {

    @Test
    fun `splits normal path into segments`() {
        val segments = splitSafePath("docs/notes/a.txt").getOrThrow()
        assertEquals(listOf("docs", "notes", "a.txt"), segments)
    }

    @Test
    fun `empty and slash-only paths resolve to root`() {
        assertTrue(splitSafePath("").getOrThrow().isEmpty())
        assertTrue(splitSafePath("/").getOrThrow().isEmpty())
        assertTrue(splitSafePath("  ").getOrThrow().isEmpty())
    }

    @Test
    fun `trims leading and trailing slashes`() {
        val segments = splitSafePath("/docs/a.txt/").getOrThrow()
        assertEquals(listOf("docs", "a.txt"), segments)
    }

    @Test
    fun `rejects parent traversal`() {
        assertTrue(splitSafePath("../outside.txt").isFailure)
        assertTrue(splitSafePath("a/../../b").isFailure)
    }

    @Test
    fun `rejects current dir segment`() {
        assertTrue(splitSafePath("./a.txt").isFailure)
    }

    @Test
    fun `rejects empty inner segment`() {
        assertTrue(splitSafePath("a//b.txt").isFailure)
    }
}
