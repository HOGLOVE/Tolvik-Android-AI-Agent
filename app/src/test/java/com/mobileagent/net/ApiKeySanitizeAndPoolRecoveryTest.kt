package com.mobileagent.net

import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.ProviderDraft
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.model.applyProviderDraft
import com.mobileagent.model.hasInvalidApiKeyChars
import com.mobileagent.model.sanitizeApiKeyField
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * API Key 清洗、非法字符可读报错与运行时池整体替换回归测试。
 */
class ApiKeySanitizeAndPoolRecoveryTest {

    private val cleanKey = "sk-proj-abc123_XYZ-789"

    @Test
    fun `sanitizeApiKey keeps clean key untouched`() {
        assertEquals(cleanKey, sanitizeApiKey(cleanKey))
        assertEquals(cleanKey, sanitizeApiKeyField(cleanKey))
    }

    @Test
    fun `sanitizeApiKey strips whitespace newlines full-width space and zero-width chars`() {
        val dirty = "  \uFEFFsk-proj-\nabc\t123\u200B_\u3000XYZ\u00A0-789\r\n "
        assertEquals(cleanKey, sanitizeApiKey(dirty))
        assertEquals(cleanKey, sanitizeApiKeyField(dirty))
    }

    @Test
    fun `sanitizeApiKey strips accidental Bearer prefix case-insensitively`() {
        assertEquals(cleanKey, sanitizeApiKey("Bearer $cleanKey"))
        assertEquals(cleanKey, sanitizeApiKey("  bearer   $cleanKey\n"))
        assertEquals(cleanKey, sanitizeApiKeyField("BEARER\t$cleanKey"))
    }

    @Test
    fun `sanitizeApiKey handles empty and whitespace-only input`() {
        assertEquals("", sanitizeApiKey(""))
        assertEquals("", sanitizeApiKey("   \n\t\u200B "))
        assertEquals("", sanitizeApiKeyField("   \u3000 "))
    }

    @Test
    fun `findInvalidApiKeyChar and hasInvalidApiKeyChars detect non-ASCII chars`() {
        assertNull(findInvalidApiKeyChar(cleanKey))
        assertFalse(hasInvalidApiKeyChars("Bearer $cleanKey\n"))

        val bad = findInvalidApiKeyChar("sk-测试123")
        assertEquals('测', bad)
        assertTrue(hasInvalidApiKeyChars("sk-测试123"))
        assertTrue(hasInvalidApiKeyChars("sk-“abc”"))
    }

    @Test
    fun `OpenAiClient rejects non-ASCII apiKey with actionable IOException instead of OkHttp crash`() {
        val client = OpenAiClient(
            baseUrl = "https://api.example.com/v1",
            apiKey = "sk-密钥-123"
        )
        val error = runCatching {
            client.chat(
                ChatRequest(
                    model = "gpt-4o",
                    messages = listOf(WireMessage(role = "user", content = JsonPrimitive("hi")))
                )
            )
        }.exceptionOrNull()

        assertTrue("Expected IOException, got ${error?.javaClass?.name}", error is IOException)
        assertTrue(error?.message.orEmpty().contains("API Key 包含非法字符"))
    }

    @Test
    fun `AnthropicClient rejects non-ASCII apiKey with actionable IOException instead of OkHttp crash`() {
        val client = AnthropicClient(
            baseUrl = "https://api.anthropic.com",
            apiKey = "sk-ant-密钥"
        )
        val error = runCatching {
            client.chat(
                ChatRequest(
                    model = "claude-sonnet-4-5",
                    messages = listOf(WireMessage(role = "user", content = JsonPrimitive("hi")))
                )
            )
        }.exceptionOrNull()

        assertTrue("Expected IOException, got ${error?.javaClass?.name}", error is IOException)
        assertTrue(error?.message.orEmpty().contains("API Key 包含非法字符"))
    }

    @Test
    fun `applyProviderDraft sanitizes apiKey including Bearer prefix and full-width spaces`() {
        val updated = applyProviderDraft(
            configs = listOf(ProviderConfig(providerId = "openai")),
            providerId = "openai",
            draft = ProviderDraft(
                apiKey = "  Bearer sk-abc\u3000def\u200B\n",
                baseUrl = "https://api.openai.com/v1"
            )
        )
        assertEquals("sk-abcdef", updated.first().apiKey)
    }

    @Test
    fun `replaceAllPools clears stale pools and installs restored pools`() {
        val manager = ApiKeyPoolManager()
        manager.replacePool(
            ProviderKeyPool(
                providerId = "old_provider",
                entries = listOf(ApiKeyEntry(id = "k1", label = "old", secret = "sk-old"))
            )
        )
        assertTrue(manager.hasConfiguredPool("old_provider"))

        manager.replaceAllPools(
            listOf(
                ProviderKeyPool(
                    providerId = "deepseek",
                    entries = listOf(ApiKeyEntry(id = "k2", label = "new", secret = "sk-new"))
                )
            )
        )

        assertFalse(manager.hasConfiguredPool("old_provider"))
        assertTrue(manager.hasConfiguredPool("deepseek"))
        val lease = manager.acquire("deepseek")
        assertNotNull(lease)
        assertEquals("sk-new", lease?.secret)
    }
}
