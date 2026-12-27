package com.mobileagent.agent.tools

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditFileTest {

    @Test
    fun `replaces unique occurrence`() {
        val result = applyEdit("hello world", "world", "there", replaceAll = false)
        assertEquals("hello there", result.getOrThrow())
    }

    @Test
    fun `fails when not found`() {
        val result = applyEdit("hello", "xyz", "y", replaceAll = false)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.contains("未在文件中找到"))
    }

    @Test
    fun `fails when multiple and replace_all not set`() {
        val result = applyEdit("a a a", "a", "b", replaceAll = false)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.contains("不唯一"))
    }

    @Test
    fun `replaces all when requested`() {
        val result = applyEdit("a a a", "a", "b", replaceAll = true)
        assertEquals("b b b", result.getOrThrow())
    }

    @Test
    fun `replaces only first when multiple but unique context`() {
        val result = applyEdit("line1\nline2\nline1", "line1", "X", replaceAll = false)
        assertTrue(result.isFailure) // two occurrences -> not unique
    }

    @Test
    fun `empty old string is rejected`() {
        assertTrue(applyEdit("abc", "", "x", replaceAll = false).isFailure)
    }

    @Test
    fun `counts occurrences`() {
        assertEquals(3, countOccurrences("abcabcabc", "abc"))
        assertEquals(0, countOccurrences("abc", "z"))
    }

    @Test
    fun `write_file missing content returns null instead of empty`() {
        val args = buildJsonObject { put("path", "a.txt") }
        assertNull(writeContentArg(args))
    }

    @Test
    fun `write_file explicit empty content is allowed`() {
        val args = buildJsonObject {
            put("path", "a.txt")
            put("content", "")
        }
        assertEquals("", writeContentArg(args))
    }

    @Test
    fun `write_file non string content returns null`() {
        val args = buildJsonObject {
            put("path", "a.txt")
            putJsonObject("content") { put("x", 1) }
        }
        assertNull(writeContentArg(args))
        assertNull(writeContentArg(buildJsonObject { put("content", JsonNull) }))
    }

    @Test
    fun `write_file normal content passes through`() {
        assertEquals("hi\n", writeContentArg(buildJsonObject { put("content", "hi\n") }))
    }
}
