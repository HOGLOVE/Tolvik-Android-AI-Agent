package com.mobileagent.agent.web

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 重定向链路的真实抓取循环测试（T02 / 计划书 6.1）。
 *
 * 纯函数 `resolveRedirect` 只能证明单跳规则；这里用拦截器合成 3xx 响应，
 * 验证 `SafeHttpWebPageFetcher` 确实「逐跳重新校验、拒绝降级、限制跳数」，
 * 而不是只把校验写在校验函数里。
 */
class SafeHttpWebPageFetcherTest {

    private fun client(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain -> handler(chain.request()) }
            .build()

    private fun redirect(request: Request, location: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(302)
            .message("Found")
            .header("Location", location)
            .body("".toResponseBody("text/plain".toMediaType()))
            .build()

    private fun ok(request: Request, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "text/plain; charset=utf-8")
            .body(body.toResponseBody("text/plain".toMediaType()))
            .build()

    @Test
    fun `重定向到内网在第二跳前被拒绝`() = runBlocking {
        val fetcher = SafeHttpWebPageFetcher(
            client { request ->
                if (request.url.encodedPath == "/start") {
                    redirect(request, "http://127.0.0.1:8080/admin")
                } else {
                    ok(request, "不该到达")
                }
            }
        )
        // 从 http 起步，避免先命中「HTTPS 降级」规则，确保断言的是内网校验本身。
        val error = runCatching { fetcher.fetch("http://example.com/start") }.exceptionOrNull()
        assertTrue("必须是明确的安全错误，实际：$error", error is WebAccessException)
        assertTrue(error!!.message.orEmpty().contains("内网") || error.message.orEmpty().contains("本机"))
    }

    @Test
    fun `HTTPS 降级到 HTTP 被拒绝`() = runBlocking {
        val fetcher = SafeHttpWebPageFetcher(
            client { request -> redirect(request, "http://example.com/plain") }
        )
        val error = runCatching { fetcher.fetch("https://example.com/start") }.exceptionOrNull()
        assertTrue(error is WebAccessException)
        assertTrue(error!!.message.orEmpty().contains("降级"))
    }

    @Test
    fun `重定向超过上限被拒绝`() = runBlocking {
        var hop = 0
        val fetcher = SafeHttpWebPageFetcher(
            client { request ->
                hop++
                redirect(request, "https://example.com/hop$hop")
            }
        )
        val error = runCatching { fetcher.fetch("https://example.com/start") }.exceptionOrNull()
        assertTrue(error is WebAccessException)
        assertTrue(error!!.message.orEmpty().contains("超过上限"))
        assertEquals("最多跟随 3 跳", 4, hop)
    }

    @Test
    fun `公网重定向到公网正常返回最终地址`() = runBlocking {
        val fetcher = SafeHttpWebPageFetcher(
            client { request ->
                if (request.url.host == "start.example") {
                    redirect(request, "https://end.example/doc")
                } else {
                    ok(request, "最终正文")
                }
            }
        )
        val page = fetcher.fetch("https://start.example/a")
        assertEquals("https://end.example/doc", page.finalUrl)
        assertEquals("最终正文", page.body)
        assertEquals(200, page.statusCode)
    }
}
