package com.mobileagent.net

import kotlinx.serialization.json.Json
import com.mobileagent.model.ToolTransportPreference
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeToolAdapterTest {
    private val wireJson = Json { explicitNulls = false; encodeDefaults = false }
    @Test
    fun `deepseek adapter declares only native web tools for flash`() {
        val declarations = DeepSeekNativeToolAdapter.declarations("deepseek-flash")
        assertEquals(
            listOf("deepseek_web_search", "deepseek_read_url"),
            declarations.map { it.type }
        )
        assertTrue(DeepSeekNativeToolAdapter.declarations("deepseek-chat").isEmpty())
    }


    @Test
    fun `native declarations serialize without function payload`() {
        val encoded = wireJson
            .encodeToString(WireTool.serializer(), DeepSeekNativeToolAdapter.declarations("deepseek-flash").first())
        val objectValue = Json.parseToJsonElement(encoded).jsonObject
        assertEquals("deepseek_web_search", objectValue["type"]?.jsonPrimitive?.content)
        assertTrue("function" !in objectValue)
    }

    @Test
    fun `native transport is rejected when local function tools are also present`() {
        val decision = ToolTransportPolicy.select(
            functionToolCount = 8,
            nativeToolCount = 2,
            nativeExclusiveWithFunctions = true
        )
        assertTrue(decision is ToolTransportDecision.Rejected)
    }

    @Test
    fun `function and native transport selection is generic`() {
        assertEquals(
            ToolTransportDecision.Selected(ToolTransport.LOCAL_FUNCTIONS),
            ToolTransportPolicy.select(3, 0, true)
        )
        assertEquals(
            ToolTransportDecision.Selected(ToolTransport.PROVIDER_NATIVE),
            ToolTransportPolicy.select(0, 2, true)
        )
        assertEquals(
            ToolTransportDecision.Selected(ToolTransport.NONE),
            ToolTransportPolicy.select(0, 0, true)
        )
    }
    @Test
    fun `native adapter owns endpoint compatibility`() {
        assertTrue(DeepSeekNativeToolAdapter.supportsEndpoint("https://api.deepseek.com", ""))
        assertTrue(DeepSeekNativeToolAdapter.supportsEndpoint("https://api.deepseek.com/v1", "/chat/completions"))
        assertEquals(false, DeepSeekNativeToolAdapter.supportsEndpoint("http://api.deepseek.com", ""))
        assertEquals(false, DeepSeekNativeToolAdapter.supportsEndpoint("https://proxy.example/v1", ""))
        assertEquals(false, DeepSeekNativeToolAdapter.supportsEndpoint("https://api.deepseek.com/v1", "/custom/chat"))
        assertEquals(false, DeepSeekNativeToolAdapter.supportsEndpoint("https://user@api.deepseek.com", ""))
        assertEquals(false, DeepSeekNativeToolAdapter.supportsEndpoint("not-a-url", ""))
    }

    @Test
    fun `explicit provider native preference replaces local function declarations`() {
        assertEquals(
            ToolTransportDecision.Selected(ToolTransport.PROVIDER_NATIVE),
            ToolTransportPolicy.select(
                functionToolCount = 12,
                nativeToolCount = 2,
                nativeExclusiveWithFunctions = true,
                preference = ToolTransportPreference.PROVIDER_NATIVE
            )
        )
    }

    @Test
    fun `explicit native preference rejects unsupported model or endpoint`() {
        val decision = ToolTransportPolicy.select(
            functionToolCount = 12,
            nativeToolCount = 0,
            nativeExclusiveWithFunctions = true,
            preference = ToolTransportPreference.PROVIDER_NATIVE
        )
        assertTrue(decision is ToolTransportDecision.Rejected)
    }

    @Test
    fun `local preference never selects provider native tools`() {
        assertEquals(
            ToolTransportDecision.Selected(ToolTransport.LOCAL_FUNCTIONS),
            ToolTransportPolicy.select(
                functionToolCount = 12,
                nativeToolCount = 2,
                nativeExclusiveWithFunctions = true,
                preference = ToolTransportPreference.LOCAL_FUNCTIONS
            )
        )
    }

    @Test
    fun `automatic transport combines declarations only when adapter permits mixing`() {
        assertEquals(
            ToolTransportDecision.Selected(ToolTransport.MIXED),
            ToolTransportPolicy.select(
                functionToolCount = 3,
                nativeToolCount = 2,
                nativeExclusiveWithFunctions = false
            )
        )
    }

}
