package com.mobileagent.net

import com.mobileagent.agent.tools.DeclarativeHttpTool
import com.mobileagent.agent.tools.HttpFetchTool
import com.mobileagent.agent.web.SafeHttpWebPageFetcher
import com.mobileagent.data.github.GitHubAuth
import com.mobileagent.model.PluginToolSpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * 锁住 OkHttp 收敛约定（1.23.43）。
 *
 * 项目里的客户端原本各自 `OkHttpClient.Builder().build()`，连接池与线程池互不复用：
 * 同一 host 的 TLS 会话要重做，线程池数量随客户端数量翻倍。收敛后所有客户端都从
 * [HttpClients.base] `newBuilder()` 派生——OkHttp 的浅拷贝保证 ConnectionPool 与
 * Dispatcher 是同一份。
 *
 * 断言用 `assertSame` 而不是相等：要挡的是「又起了一个独立 Builder」这类回归，
 * 而独立 Builder 必然带来新的 ConnectionPool 实例。
 */
class HttpClientsTest {

    @Test
    fun `派生 client 与地基共享连接池与线程池`() {
        val derived = HttpClients.newBuilder()
            .readTimeout(1, TimeUnit.SECONDS)
            .build()
        assertSame(HttpClients.base.connectionPool, derived.connectionPool)
        assertSame(HttpClients.base.dispatcher, derived.dispatcher)
    }

    @Test
    fun `派生 client 覆写超时不回流到地基`() {
        val derived = HttpClients.newBuilder().connectTimeout(1, TimeUnit.SECONDS).build()
        assertTrue(derived.connectTimeoutMillis == 1_000)
        // 地基仍保留自己的 connect 兜底，后续派生不会捡到别人改过的值。
        assertTrue(HttpClients.base.connectTimeoutMillis >= 30_000)
    }

    @Test
    fun `对话与流式客户端共用同一连接池`() {
        assertSame(HttpClients.base.connectionPool, OpenAiClient.defaultClient().connectionPool)
        assertSame(HttpClients.base.connectionPool, OpenAiClient.streaming.connectionPool)
    }

    @Test
    fun `OAuth 与网页抓取共用同一连接池`() {
        assertSame(HttpClients.base.connectionPool, GitHubAuth.defaultClient().connectionPool)
        assertSame(HttpClients.base.connectionPool, SafeHttpWebPageFetcher.defaultClient().connectionPool)
    }

    @Test
    fun `网页抓取保留独立的重定向与 DNS 策略`() {
        val client = SafeHttpWebPageFetcher.defaultClient()
        // 手动逐跳校验的前提：不自动跟随重定向。
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertTrue(client.networkInterceptors.isNotEmpty())
    }

    @Test
    fun `共享连接池不等于共享安全策略`() {
        // http_fetch 与声明式插件工具在共享地基之上仍各自挂 SSRF/明文守卫。
        assertTrue(HttpFetchTool().client.networkInterceptors.isNotEmpty())
        assertTrue(HttpFetchTool().client.dns.javaClass.simpleName.contains("SafeDns"))

        val declarative = DeclarativeHttpTool(
            pluginId = "test",
            spec = PluginToolSpec(name = "demo", url = "https://example.com/{q}")
        )
        assertTrue(declarative.guarded.networkInterceptors.isNotEmpty())
        assertTrue(declarative.guarded.dns.javaClass.simpleName.contains("SafeDns"))
        assertSame(HttpClients.base.connectionPool, declarative.guarded.connectionPool)
    }

    @Test
    fun `共享地基开启 HTTP2 心跳与断连自动重试`() {
        assertTrue(HttpClients.base.pingIntervalMillis == 25_000)
        assertTrue(HttpClients.base.retryOnConnectionFailure)
    }

    @Test
    fun `清空共享连接池空闲连接不抛异常且仍共享池实例`() {
        val poolBefore = HttpClients.base.connectionPool
        HttpClients.evictIdleConnections()
        assertSame(poolBefore, HttpClients.base.connectionPool)
        assertTrue(HttpClients.base.connectionPool.idleConnectionCount() == 0)
    }
}
