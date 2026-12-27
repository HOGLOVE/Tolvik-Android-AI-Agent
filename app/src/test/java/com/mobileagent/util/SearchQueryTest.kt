package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchQueryTest {
    @Test
    fun `empty stays empty`() {
        assertEquals("", SearchQuery.normalize(""))
    }

    @Test
    fun `plain text untouched`() {
        assertEquals("hello", SearchQuery.normalize("hello"))
        assertEquals("hello world", SearchQuery.normalize("hello world"))
    }

    @Test
    fun `trims leading and trailing spaces`() {
        assertEquals("abc", SearchQuery.normalize("   abc   "))
        assertEquals("abc", SearchQuery.normalize("\tabc\n"))
    }

    @Test
    fun `collapses inner whitespace runs to single space`() {
        assertEquals("a b c", SearchQuery.normalize("a   b \t\n c"))
        assertEquals("a b", SearchQuery.normalize("a\n\nb"))
    }

    @Test
    fun `collapses fullwidth space too`() {
        assertEquals("a b", SearchQuery.normalize("a\u3000\u3000b"))
        assertEquals("abc", SearchQuery.normalize("\u3000abc\u3000"))
    }

    @Test
    fun `whitespace only normalizes to empty`() {
        assertEquals("", SearchQuery.normalize("   "))
        assertEquals("", SearchQuery.normalize("\t \n \r"))
        assertEquals("", SearchQuery.normalize("\u3000 \u3000"))
    }

    @Test
    fun `isSearchable gates empty queries`() {
        assertTrue(SearchQuery.isSearchable("  foo "))
        assertFalse(SearchQuery.isSearchable(""))
        assertFalse(SearchQuery.isSearchable("   "))
        assertFalse(SearchQuery.isSearchable("\u3000"))
    }
}
