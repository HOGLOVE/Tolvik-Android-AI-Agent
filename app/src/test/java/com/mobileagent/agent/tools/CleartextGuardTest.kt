package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 明文 HTTP 收紧的判定表：https 恒放行，http 只认白名单里逐字相同的主机。
 *
 * 这里只测纯函数（不建连、不发请求）：拦截器本身只是「判定 + 抛 IOException」的薄壳，
 * 判定错了才是真问题。
 */
class CleartextGuardTest {

    @Test
    fun `https 一律允许_白名单为空也允许`() {
        assertTrue(isCleartextAllowed("https://api.openai.com/v1/chat/completions", emptyList()))
        assertTrue(isCleartextAllowed("https://192.168.1.10:8443/v1", emptyList()))
        assertTrue(isCleartextAllowed("https://self-hosted.lan/x", listOf("other.host")))
    }

    @Test
    fun `http 命中白名单才允许`() {
        val hosts = listOf("192.168.1.10", "ollama.lan")
        assertTrue(isCleartextAllowed("http://192.168.1.10:11434/api/tags", hosts))
        assertTrue(isCleartextAllowed("http://ollama.lan/v1/models", hosts))
        assertFalse(isCleartextAllowed("http://192.168.1.11:11434/api/tags", hosts))
    }

    @Test
    fun `主机名大小写不敏感`() {
        assertTrue(isCleartextAllowed("http://OLLAMA.LAN/v1", listOf("ollama.lan")))
        assertTrue(isCleartextAllowed("http://ollama.lan/v1", listOf("OLLAMA.Lan")))
        assertTrue(isCleartextAllowed("http://Example.COM/x", listOf("example.com")))
    }

    @Test
    fun `端口不参与比较_两边带不带端口都算同一主机`() {
        assertTrue(isCleartextAllowed("http://example.com:8080/x", listOf("example.com")))
        assertTrue(isCleartextAllowed("http://example.com/x", listOf("example.com:8080")))
        assertTrue(isCleartextAllowed("http://192.168.1.10:11434/v1", listOf("http://192.168.1.10:11434/v1")))
        // 端口不同但主机相同 → 仍放行（端口不在判定范围内）
        assertTrue(isCleartextAllowed("http://example.com:9090/x", listOf("example.com:8080")))
    }

    @Test
    fun `未命中白名单则拒绝`() {
        assertFalse(isCleartextAllowed("http://evil.example.net/steal", listOf("example.com")))
        assertFalse(isCleartextAllowed("http://example.com/ok", listOf("example.org", "example.net")))
    }

    @Test
    fun `白名单为空时 http 一律拒绝`() {
        assertFalse(isCleartextAllowed("http://example.com/x", emptyList()))
        assertFalse(isCleartextAllowed("http://127.0.0.1:8080/x", emptyList()))
        assertFalse(isCleartextAllowed("http://localhost/x", emptyList()))
    }

    @Test
    fun `非法 URL 一律拒绝`() {
        assertFalse(isCleartextAllowed("", listOf("example.com")))
        assertFalse(isCleartextAllowed("   ", listOf("example.com")))
        assertFalse(isCleartextAllowed("not a url", listOf("example.com")))
        assertFalse(isCleartextAllowed("example.com/x", listOf("example.com")))
        // OkHttp 只认 http/https：其它协议解析失败即拒绝
        assertFalse(isCleartextAllowed("file:///etc/passwd", listOf("example.com")))
        assertFalse(isCleartextAllowed("ftp://example.com/x", listOf("example.com")))
        assertFalse(isCleartextAllowed("http://", listOf("example.com")))
    }

    @Test
    fun `子域名不自动放行_反之亦然`() {
        // 白名单写 example.com 不放行 a.example.com
        assertFalse(isCleartextAllowed("http://a.example.com/x", listOf("example.com")))
        // 白名单写 a.example.com 也不放行 example.com
        assertFalse(isCleartextAllowed("http://example.com/x", listOf("a.example.com")))
        // 显式写上子域名才放行
        assertTrue(isCleartextAllowed("http://a.example.com/x", listOf("a.example.com")))
        // 尾部点（FQDN 写法）不会被子串比较蒙混过关
        assertFalse(isCleartextAllowed("http://example.com./x", listOf("example.com")))
    }

    @Test
    fun `白名单条目归一化_去协议去路径去端口`() {
        assertEquals("192.168.1.10", normalizeHostEntry(" http://192.168.1.10:11434/v1/chat "))
        assertEquals("example.com", normalizeHostEntry("HTTPS://Example.com/path?q=1"))
        assertEquals("::1", normalizeHostEntry("[::1]:8080"))
        assertEquals("::1", normalizeHostEntry("::1"))
        assertEquals("", normalizeHostEntry("   "))
    }

    @Test
    fun `拒绝文案带上主机名并指向供应商设置`() {
        val message = cleartextBlockedMessage("192.168.1.10")
        assertTrue(message.contains("明文 HTTP 已被禁用"))
        assertTrue(message.contains("192.168.1.10"))
        assertTrue(message.contains("供应商设置"))
    }
}
