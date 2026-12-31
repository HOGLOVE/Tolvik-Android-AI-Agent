package com.mobileagent.ui.settings.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderDetailUiHelpersTest {

    @Test
    fun resolveVisualPreviewUrlJoinsBaseAndRelativePathCleanly() {
        assertEquals(
            "https://api.example.com/v1/images/generations",
            resolveVisualPreviewUrl("https://api.example.com/v1/", "", "/images/generations")
        )
        assertEquals(
            "https://api.example.com/v1/custom/img",
            resolveVisualPreviewUrl("https://api.example.com/v1", "custom/img", "/images/generations")
        )
        assertEquals(
            "https://cdn.other.com/gen",
            resolveVisualPreviewUrl("https://api.example.com/v1", "https://cdn.other.com/gen", "/images/generations")
        )
    }

    @Test
    fun resolveVideoResultPreviewUrlHandlesBlankRelativeAndAbsolutePaths() {
        assertEquals(
            "https://api.example.com/v1/videos/generations/{id}",
            resolveVideoResultPreviewUrl("https://api.example.com/v1", "", "")
        )
        assertEquals(
            "https://api.example.com/v1/async-result/{id}",
            resolveVideoResultPreviewUrl("https://api.example.com/v1/", "/videos/submit", "/async-result/{id}")
        )
        assertEquals(
            "https://poll.example.com/tasks/{id}",
            resolveVideoResultPreviewUrl("https://api.example.com/v1", "", "https://poll.example.com/tasks/{id}")
        )
    }

    @Test
    fun analyzeCustomHeadersCountsValidAndReportsExactInvalidLineNumbers() {
        val raw = """
            Authorization: Bearer demo
            
            BrokenLineWithoutColon
            X-Custom-Org: tolvik
            : missing-key
        """.trimIndent()
        val result = analyzeCustomHeaders(raw)
        assertEquals(2, result.validCount)
        assertEquals(listOf(3, 5), result.invalidLineNumbers)
    }

    @Test
    fun matchesModelCategoryFiltersReasoningAndVisionKeywords() {
        assertTrue(matchesModelCategory("deepseek-reasoner", FetchedModelFilter.REASONING))
        assertTrue(matchesModelCategory("o3-mini", FetchedModelFilter.REASONING))
        assertFalse(matchesModelCategory("wan2.1-t2v-plus", FetchedModelFilter.REASONING))

        assertTrue(matchesModelCategory("veo-3.0-generate", FetchedModelFilter.VISION))
        assertTrue(matchesModelCategory("gemini-2.5-pro", FetchedModelFilter.VISION))
        assertTrue(matchesModelCategory("anything", FetchedModelFilter.ALL))
    }
}
