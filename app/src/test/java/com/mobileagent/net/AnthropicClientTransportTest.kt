package com.mobileagent.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.IOException

class AnthropicClientTransportTest {
    private class CaptureRequestInterceptor : Interceptor {
        var captured: Request? = null
        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            captured = chain.request()
            throw IOException("Captured request for unit test")
        }
    }

    @Test
    fun `custom v1 messages path does not duplicate v1 and native headers are sent`() {
        val capture = CaptureRequestInterceptor()
        val http = OkHttpClient.Builder().addInterceptor(capture).build()
        val client = AnthropicClient(
            baseUrl = "https://proxy.example.test/v1",
            apiKey = "test-key",
            apiPath = "/v1/messages",
            anthropicHttp = http,
            anthropicStreamingHttp = http
        )

        runCatching {
            client.chat(
                ChatRequest(
                    model = "claude-sonnet-5-5",
                    messages = listOf(WireMessage("user", JsonPrimitive("ping"))),
                    temperature = 0.0
                )
            )
        }

        val request = capture.captured ?: throw AssertionError("HTTP request was not captured")
        assertEquals("https://proxy.example.test/v1/messages", request.url.toString())
        assertEquals("test-key", request.header("x-api-key"))
        assertEquals(AnthropicClient.API_VERSION, request.header("anthropic-version"))
        val bodyBuffer = Buffer()
        request.body!!.writeTo(bodyBuffer)
        val body = Json.parseToJsonElement(bodyBuffer.readUtf8()).jsonObject
        assertFalse(body.containsKey("temperature"))
    }

    @Test
    fun `OpenAI chat completions path is not accidentally used for Anthropic host`() {
        val capture = CaptureRequestInterceptor()
        val http = OkHttpClient.Builder().addInterceptor(capture).build()
        val client = AnthropicClient(
            baseUrl = "https://api.anthropic.com/v1",
            apiKey = "test-key",
            apiPath = "/chat/completions",
            anthropicHttp = http,
            anthropicStreamingHttp = http
        )

        runCatching {
            client.chat(ChatRequest("claude-sonnet-5-5", listOf(WireMessage("user", JsonPrimitive("ping")))))
        }

        val request = capture.captured ?: throw AssertionError("HTTP request was not captured")
        assertEquals("https://api.anthropic.com/v1/messages", request.url.toString())
    }
    @Test
    fun `model list preserves custom Anthropic proxy path prefix`() {
        val capture = CaptureRequestInterceptor()
        val http = OkHttpClient.Builder().addInterceptor(capture).build()
        val client = AnthropicClient(
            baseUrl = "https://proxy.example.test",
            apiKey = "test-key",
            apiPath = "/anthropic/v1/messages",
            anthropicHttp = http,
            anthropicStreamingHttp = http
        )

        runCatching { client.listModels() }

        val request = capture.captured ?: throw AssertionError("HTTP request was not captured")
        assertEquals("https://proxy.example.test/anthropic/v1/models?limit=100", request.url.toString())
    }

}
