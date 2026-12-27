package com.mobileagent.agent.web

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.35 任务书 3.3.3 / 四.21–25：
 * URL 协议、本机与内网、DNS 重绑定、重定向、内容类型、分页切片。
 */
class WebUrlSafetyTest {

    @Test
    fun `合法公网地址通过校验`() {
        assertEquals("https://example.com/a?b=1", WebUrlSafety.validate(" https://example.com/a?b=1 "))
        assertEquals("http://example.com/", WebUrlSafety.validate("http://example.com/#frag"))
    }

    @Test
    fun `非 http 协议被拒绝`() {
        listOf("ftp://example.com/a", "file:///etc/passwd", "content://x", "javascript:alert(1)")
            .forEach { url ->
                assertThrows(WebAccessException::class.java) { WebUrlSafety.validate(url) }
            }
    }

    @Test
    fun `带凭据的 URL 被拒绝`() {
        assertThrows(WebAccessException::class.java) {
            WebUrlSafety.validate("https://user:pass@example.com/")
        }
    }

    @Test
    fun `本机与内网地址被拒绝`() {
        listOf(
            "http://localhost/",
            "http://foo.localhost/",
            "http://127.0.0.1/",
            "http://127.1.2.3/",
            "http://10.0.0.1/",
            "http://192.168.1.1/",
            "http://172.16.0.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://[::1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://metadata.google.internal/",
            "http://printer.local/"
        ).forEach { url ->
            assertThrows("应拒绝 $url", WebAccessException::class.java) { WebUrlSafety.validate(url) }
        }
    }

    @Test
    fun `数字与十六进制主机形式被拒绝`() {
        listOf(
            "http://2130706433/",
            "http://0x7f000001/",
            "http://0177.0.0.1/"
        ).forEach { url ->
            assertThrows("应拒绝 $url", WebAccessException::class.java) { WebUrlSafety.validate(url) }
        }
    }

    @Test
    fun `相对重定向按当前地址补全`() {
        assertEquals(
            "https://example.com/b",
            WebUrlSafety.resolveRedirect("https://example.com/a/c", "/b")
        )
        assertEquals(
            "https://example.com/a/d",
            WebUrlSafety.resolveRedirect("https://example.com/a/c", "d")
        )
    }

    @Test
    fun `重定向绕过被阻止`() {
        // https → http 降级
        assertThrows(WebAccessException::class.java) {
            WebUrlSafety.resolveRedirect("https://example.com/", "http://example.com/")
        }
        // 跳到本机/内网
        assertThrows(WebAccessException::class.java) {
            WebUrlSafety.resolveRedirect("https://example.com/", "https://127.0.0.1/admin")
        }
        assertThrows(WebAccessException::class.java) {
            WebUrlSafety.resolveRedirect("https://example.com/", "http://169.254.169.254/")
        }
        // 跳到非 http 协议
        assertThrows(WebAccessException::class.java) {
            WebUrlSafety.resolveRedirect("https://example.com/", "file:///etc/passwd")
        }
    }

    @Test
    fun `安全 DNS 拒绝解析到内网`() {
        val dns = SafeDns { listOf(InetAddress.getByName("127.0.0.1")) }
        assertThrows(java.net.UnknownHostException::class.java) { dns.lookup("evil.example") }

        val privateNet = SafeDns { listOf(InetAddress.getByName("192.168.0.10")) }
        assertThrows(java.net.UnknownHostException::class.java) { privateNet.lookup("intranet.example") }

        val public = SafeDns { listOf(InetAddress.getByName("93.184.216.34")) }
        assertEquals(listOf(InetAddress.getByName("93.184.216.34")), public.lookup("example.com"))
    }

    @Test
    fun `安全 DNS 解析失败与空结果都拒绝`() {
        assertThrows(java.net.UnknownHostException::class.java) {
            SafeDns { throw java.net.UnknownHostException("nope") }.lookup("x")
        }
        assertThrows(java.net.UnknownHostException::class.java) {
            SafeDns { emptyList() }.lookup("x")
        }
    }

    @Test
    fun `DNS 重绑定在连接阶段仍被阻断`() {
        // 模拟入口校验时解析到公网、建连前再次解析被换成环回：SafeDns 必须独立阻断第二次。
        var lookups = 0
        val dns = SafeDns {
            if (lookups++ == 0) listOf(InetAddress.getByName("93.184.216.34"))
            else listOf(InetAddress.getByName("127.0.0.1"))
        }
        assertEquals(listOf(InetAddress.getByName("93.184.216.34")), dns.lookup("rebind.example"))
        assertThrows(java.net.UnknownHostException::class.java) { dns.lookup("rebind.example") }
    }

    @Test
    fun `抓取路径默认拒绝 CGNAT 段`() {
        // 内置抓取器面对的是任意网页，没有理由访问运营商级 NAT 段。
        val dns = SafeDns { listOf(InetAddress.getByName("100.64.1.2")) }
        assertThrows(java.net.UnknownHostException::class.java) { dns.lookup("ts.example") }
    }

    @Test
    fun `插件 HTTP 路径放行 CGNAT 但仍拒绝元数据与其他内网段`() {
        // Tailscale MagicDNS（*.ts.net → 100.x）与部分企业内网 DNS 落在该段：
        // 一律拒绝会让这些环境的 http_fetch / 插件 HTTP 直接失效。
        val tailscale = SafeDns(allowCgnat = true) { listOf(InetAddress.getByName("100.101.102.103")) }
        assertEquals(1, tailscale.lookup("box.tailnet.ts.net").size)

        // 放行 CGNAT 不等于放行云元数据：100.100.100.200 必须继续拒绝。
        val metadata = SafeDns(allowCgnat = true) { listOf(InetAddress.getByName("100.100.100.200")) }
        assertThrows(java.net.UnknownHostException::class.java) { metadata.lookup("metadata.example") }

        // 其他内网段不受 allowCgnat 影响。
        val privateNet = SafeDns(allowCgnat = true) { listOf(InetAddress.getByName("10.0.0.5")) }
        assertThrows(java.net.UnknownHostException::class.java) { privateNet.lookup("intranet.example") }
    }

    @Test
    fun `偏移必须对齐到完整码点起点`() {
        val emoji = "a\uD83D\uDE00b"
        assertEquals(0, WebUrlSafety.alignOffset(emoji, 0))
        assertEquals(1, WebUrlSafety.alignOffset(emoji, 1))
        // 低位代理处必须前移到 emoji 起点，否则续读 next_offset 会漏掉后面的字符。
        assertEquals(1, WebUrlSafety.alignOffset(emoji, 2))
        assertEquals(3, WebUrlSafety.alignOffset(emoji, 3))
        assertEquals(emoji.length, WebUrlSafety.alignOffset(emoji, 99))
    }

    @Test
    fun `分页切片不会切断代理对`() {
        assertEquals("cd", WebUrlSafety.slice("abcdef", 2, 2))
        assertEquals("", WebUrlSafety.slice("abcdef", 2, 0))
        assertEquals("", WebUrlSafety.slice("abc", 5, 2))

        val emoji = "a\uD83D\uDE00b"
        // offset=2 落在低位代理上，必须前移到完整 emoji 的起点。
        assertEquals("\uD83D\uDE00", WebUrlSafety.slice(emoji, 2, 2))
        // 正常切到 2 个字符时也不能留下半个 emoji。
        assertEquals("\uD83D\uDE00", WebUrlSafety.slice(emoji, 1, 2))
    }

    @Test
    fun `内容类型与二进制嗅探`() {
        assertTrue(WebUrlSafety.isSupportedContentType("text/html; charset=utf-8"))
        assertTrue(WebUrlSafety.isSupportedContentType(null))
        assertFalse(WebUrlSafety.isSupportedContentType("image/png"))
        assertFalse(WebUrlSafety.isSupportedContentType("application/pdf"))

        assertFalse(WebUrlSafety.looksBinary("正常文本"))
        assertTrue(WebUrlSafety.looksBinary("abc\u0000def"))
        assertTrue(WebUrlSafety.looksBinary("�".repeat(100)))
    }

    @Test
    fun `读取字符数与偏移被安全钳制`() {
        assertEquals(6_000, WebUrlSafety.coerceReadChars(null))
        assertEquals(1, WebUrlSafety.coerceReadChars(0))
        assertEquals(12_000, WebUrlSafety.coerceReadChars(999_999))
        assertEquals(0, WebUrlSafety.coerceOffset(-5))
        assertEquals(42, WebUrlSafety.coerceOffset(42))
    }

    // ---- 公共安全入口（T02）：解析阶段校验 ----

    private val publicAddress: InetAddress = InetAddress.getByName("93.184.216.34")

    @Test
    fun `解析到公网地址的域名放行`() {
        var asked: String? = null
        val safe = WebUrlSafety.validateForAccess("https://example.com/a") { host ->
            asked = host
            listOf(publicAddress)
        }
        assertEquals("https://example.com/a", safe)
        assertEquals("example.com", asked)
    }

    @Test
    fun `解析到内网或环回地址时拒绝`() {
        listOf("10.0.0.7", "192.168.1.9", "172.16.4.4", "127.0.0.1", "169.254.169.254", "::1")
            .forEach { literal ->
                val address = InetAddress.getByName(literal)
                assertThrows("应拒绝解析到 $literal", WebAccessException::class.java) {
                    WebUrlSafety.validateForAccess("https://rebind.example/") { listOf(address) }
                }
            }
    }

    @Test
    fun `多个解析结果中只要有一个内网地址就拒绝`() {
        val mixed = listOf(publicAddress, InetAddress.getByName("192.168.0.10"))
        assertThrows(WebAccessException::class.java) {
            WebUrlSafety.validateForAccess("https://mixed.example/") { mixed }
        }
    }

    @Test
    fun `解析失败或空结果给出明确错误`() {
        assertThrows(WebAccessException::class.java) {
            WebUrlSafety.validateForAccess("https://nx.example/") { throw java.net.UnknownHostException("nx") }
        }
        assertThrows(WebAccessException::class.java) {
            WebUrlSafety.validateForAccess("https://empty.example/") { emptyList() }
        }
    }

    @Test
    fun `IP 字面量不再触发 DNS 解析`() {
        var calls = 0
        val safe = WebUrlSafety.validateForAccess("https://93.184.216.34/a") {
            calls++
            listOf(publicAddress)
        }
        assertEquals("https://93.184.216.34/a", safe)
        assertEquals("IP 字面量已在字面校验阶段判定，不应重复解析", 0, calls)
    }

    @Test
    fun `解析阶段仍先做字面校验`() {
        var calls = 0
        assertThrows(WebAccessException::class.java) {
            WebUrlSafety.validateForAccess("file:///etc/passwd") {
                calls++
                listOf(publicAddress)
            }
        }
        assertEquals("非法协议不得进入 DNS 解析", 0, calls)
    }

    @Test
    fun `插件自报的最终地址不可信时回落到请求地址`() {
        assertEquals(
            "https://example.com/doc",
            WebUrlSafety.sanitizeReportedUrl("http://127.0.0.1:8080/internal", "https://example.com/doc")
        )
        assertEquals(
            "https://example.com/doc",
            WebUrlSafety.sanitizeReportedUrl("javascript:alert(1)", "https://example.com/doc")
        )
        assertEquals(
            "https://example.com/doc",
            WebUrlSafety.sanitizeReportedUrl("   ", "https://example.com/doc")
        )
        assertEquals(
            "https://example.com/real",
            WebUrlSafety.sanitizeReportedUrl("https://example.com/real", "https://example.com/doc")
        )
    }

    @Test
    fun `主机解析超出时限时按超时失败而不是等到解析完成`() {
        // 阻塞式 DNS 无法被协程取消：若只在调用方套 withTimeout，
        // 慢解析会先把整段时间等完，再把「其实成功」的解析报成超时。
        val started = System.nanoTime()
        val error = runCatching {
            WebUrlSafety.validateForAccess(
                raw = "https://slow.example/doc",
                resolver = {
                    Thread.sleep(400)
                    listOf(publicAddress)
                },
                timeoutMs = 50
            )
        }.exceptionOrNull()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("应抛出 WebAccessException，实际：$error", error is WebAccessException)
        assertTrue("必须说明超时：${error?.message}", error?.message?.contains("超时") == true)
        assertTrue("必须在时限附近返回，实际耗时 ${elapsedMs}ms", elapsedMs < 300)
    }

    @Test
    fun `解析在时限内完成时正常放行`() {
        assertEquals(
            "https://example.com/doc",
            WebUrlSafety.validateForAccess(
                raw = "https://example.com/doc",
                resolver = { listOf(publicAddress) },
                timeoutMs = 2_000
            )
        )
    }
}
