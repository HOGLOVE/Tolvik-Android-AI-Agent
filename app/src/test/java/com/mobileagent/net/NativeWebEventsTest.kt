package com.mobileagent.net

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeWebEventsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `stream choice decodes provider native progress event beside delta`() {
        val response = json.decodeFromString(
            StreamResponse.serializer(),
            """{"choices":[{"index":0,"delta":{"content":""},"server_tool_event":{"type":"call_started","step":2,"call":{"index":0,"type":"deepseek_web_search","action":{"type":"search","queries":["current launch date","official release notes"]}}}}]}"""
        )
        val raw = response.choices.single().serverToolEvent
        val progress = raw?.let(DeepSeekNativeToolAdapter::parseProgress)

        assertEquals(NativeToolProgressPhase.STARTED, progress?.phase)
        assertEquals(2, progress?.step)
        assertEquals(NativeToolAction.SEARCH, progress?.action)
        assertEquals("current launch date；official release notes", progress?.target)
        assertNull(progress?.status)
    }

    @Test
    fun `reasoning step completion is normalized without provider event names in the UI model`() {
        val event = json.parseToJsonElement(
            """{"type":"step_reasoning_done","step":3}"""
        )

        val progress = DeepSeekNativeToolAdapter.parseProgress(event)

        assertEquals(NativeToolProgressPhase.THINKING_COMPLETE, progress?.phase)
        assertEquals(3, progress?.step)
        assertNull(progress?.action)
    }

    @Test
    fun `opened page action is normalized and target is bounded`() {
        val event = json.parseToJsonElement(
            """{"type":"call_started","call":{"action":{"type":"open_page","url":"https://example.com/article"}}}"""
        )

        val progress = DeepSeekNativeToolAdapter.parseProgress(event)

        assertEquals(NativeToolAction.OPEN_PAGE, progress?.action)
        assertEquals("https://example.com/article", progress?.target)
    }

    @Test
    fun `completed search event reports source count and status`() {
        val event = json.parseToJsonElement(
            """{"type":"call_completed","step":0,"call":{"status":"completed","sources":[{"url":"https://one.example"},{"url":"https://two.example"}]}}"""
        )
        val progress = DeepSeekNativeToolAdapter.parseProgress(event)

        assertTrue(progress?.isFinished == true)
        assertEquals(2, progress?.resultCount)
    }

    @Test
    fun `completed event without explicit status is still terminal`() {
        val event = json.parseToJsonElement(
            """{"type":"call_completed","call":{"sources":[{"url":"https://example.com"}]}}"""
        )

        val progress = DeepSeekNativeToolAdapter.parseProgress(event)

        assertTrue(progress?.isFinished == true)
        assertNull(progress?.status)
    }

    @Test
    fun `failed call event surfaces bounded error code`() {
        val event = json.parseToJsonElement(
            """{"type":"call_completed","call":{"status":"failed","error":{"code":"url_not_accessible"}}}"""
        )
        val progress = DeepSeekNativeToolAdapter.parseProgress(event)

        assertTrue(progress?.isFailed == true)
        assertEquals("url_not_accessible", progress?.errorCode)
    }

    @Test
    fun `unknown provider progress event is ignored`() {
        assertNull(DeepSeekNativeToolAdapter.parseProgress(json.parseToJsonElement("""{"type":"future_event"}""")))
        assertNull(DeepSeekNativeToolAdapter.parseProgress(json.parseToJsonElement("""{"unexpected":true}""")))
    }

    @Test
    fun `citations use unicode code point offsets`() {
        val content = "🌤 Tokyo has a mild climate."
        val annotation = """[{"type":"url_citation","url_citation":{"url":"https://example.com/weather","title":"Weather source","start_index":2,"end_index":7}}]"""

        val citations = parseUrlCitations(annotation, content)

        assertEquals(1, citations.size)
        assertEquals("Weather source", citations.single().title)
        assertEquals("Tokyo", citations.single().excerpt)
    }

    @Test
    fun `citations reject unsafe schemes and malformed hosts`() {
        val annotation = """[
            {"type":"url_citation","url_citation":{"url":"javascript:alert(1)","title":"bad"}},
            {"type":"url_citation","url_citation":{"url":"https:///missing-host","title":"bad"}},
            {"type":"url_citation","url_citation":{"url":"file:///etc/passwd","title":"bad"}},
            {"type":"url_citation","url_citation":{"url":"https://user:pass@example.com/secret","title":"bad"}}
        ]"""

        assertTrue(parseUrlCitations(annotation, "answer").isEmpty())
    }

    @Test
    fun `citations deduplicate urls and tolerate invalid offsets`() {
        val annotation = """[
            {"type":"url_citation","url_citation":{"url":"https://example.com/a","title":"First","start_index":500,"end_index":520}},
            {"type":"url_citation","url_citation":{"url":"https://example.com/a","title":"Duplicate","start_index":0,"end_index":5}},
            {"type":"url_citation","url_citation":{"url":"http://example.org/b","title":"Second"}}
        ]"""

        val citations = parseUrlCitations(annotation, "short")

        assertEquals(2, citations.size)
        assertEquals("First", citations.first().title)
        assertNull(citations.first().excerpt)
        assertFalse(citations.last().title.isBlank())
    }

    @Test
    fun `citation parser accepts malformed json without crashing`() {
        assertTrue(parseUrlCitations("not-json", "answer").isEmpty())
    }
}
