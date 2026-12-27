package com.mobileagent.net

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File
import java.io.IOException

/** 所有供应商 API 端点必须共用 Authorization 与用户配置的自定义请求头。 */
class OpenAiClientHeadersTest {
    private class CapturingInterceptor : Interceptor {
        var request: Request? = null

        override fun intercept(chain: Interceptor.Chain): Response {
            request = chain.request()
            throw IOException("测试拦截：不发送真实网络请求")
        }
    }

    private fun client(capture: CapturingInterceptor): OpenAiClient = OpenAiClient(
        baseUrl = "https://provider.example/v1",
        apiKey = "test-secret",
        extraHeaders = mapOf("X-Tenant-ID" to "tenant-123"),
        http = OkHttpClient.Builder().addInterceptor(capture).build()
    )

    private fun assertProviderHeaders(capture: CapturingInterceptor) {
        val request = capture.request
        assertNotNull("请求应通过 OkHttp 拦截器", request)
        assertEquals("Bearer test-secret", request!!.header("Authorization"))
        assertEquals("tenant-123", request.header("X-Tenant-ID"))
    }

    @Test
    fun `embedding request keeps provider custom headers`() {
        val capture = CapturingInterceptor()
        runCatching { client(capture).embed(listOf("hello"), "embed-model") }
        assertProviderHeaders(capture)
    }

    @Test
    fun `model listing keeps provider custom headers`() {
        val capture = CapturingInterceptor()
        runCatching { client(capture).listModels() }
        assertProviderHeaders(capture)
    }

    @Test
    fun `transcription request keeps provider custom headers`() {
        val capture = CapturingInterceptor()
        val audio = File.createTempFile("tolvik-header-test", ".m4a")
        try {
            audio.writeBytes(byteArrayOf(1, 2, 3))
            runCatching { client(capture).transcribe(audio, "whisper") }
        } finally {
            audio.delete()
        }
        assertProviderHeaders(capture)
    }

    @Test
    fun `image generation request keeps provider custom headers`() {
        val capture = CapturingInterceptor()
        runCatching { client(capture).generateImage("a tree", "image-model", "1024x1024") }
        assertProviderHeaders(capture)
    }
}
