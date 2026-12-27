package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/** SSRF 守卫：拦本机/内网，放行公网。 */
class UrlGuardTest {

    private fun blocked(url: String): Boolean = checkOutboundHost(url) is UrlCheck.Blocked

    private fun allowed(url: String): Boolean = checkOutboundHost(url) == UrlCheck.Allowed

    @Test
    fun blocksLoopbackAndLocalhost() {
        assertTrue(blocked("http://127.0.0.1:8080/admin"))
        assertTrue(blocked("https://127.0.0.1/"))
        assertTrue(blocked("http://localhost:9000/"))
        assertTrue(blocked("http://LOCALHOST/"))          // 大小写不敏感
        assertTrue(blocked("http://api.localhost/"))
        assertTrue(blocked("http://[::1]/"))
    }

    @Test
    fun blocksPrivateRanges() {
        assertTrue(blocked("http://192.168.1.1/"))
        assertTrue(blocked("http://10.0.0.5:22/"))
        assertTrue(blocked("http://172.16.0.1/"))
        assertTrue(blocked("http://169.254.169.254/latest/meta-data/")) // 云元数据
        assertTrue(blocked("http://100.64.1.1/"))                       // CGNAT
        assertTrue(blocked("http://0.0.0.0/"))
        assertTrue(blocked("http://[fd00::1]/"))                        // 唯一本地 v6
        assertTrue(blocked("http://[::ffff:127.0.0.1]/"))               // v4-mapped
        // 带 zone-id 的链路本地字面量：JVM 解析失败时绝不能按“公网”放行。
        assertTrue(blocked("http://[fe80::1%25wlan0]/"))
        assertTrue(blocked("http://[fe80::1%wlan0]/"))
    }

    @Test
    fun blocksInternalHostNames() {
        assertTrue(blocked("http://printer.local/"))
        assertTrue(blocked("http://db.internal/"))
        assertTrue(blocked("http://router.home.arpa/"))
    }

    @Test
    fun blocksObfuscatedLoopbackForms() {
        // 下面两种写法 OkHttp 会解析成 127.0.0.1，必须也拦住
        assertTrue(blocked("http://2130706433/"))
        assertTrue(blocked("http://0x7f000001/"))
    }

    @Test
    fun blocksObfuscatedFormsRegardlessOfCase() {
        // 主机在校验前统一小写，数字/十六进制判定必须与大小写无关；
        // `0X7F.1` 这类 Java URI 解析器直接判为无主机（host=null），同样按失败关闭处理。
        assertTrue(blocked("http://0X7f000001/"))
        assertTrue(blocked("http://0X7F.1/"))
        assertTrue(blocked("http://0177.0.0.1/"))
    }

    @Test
    fun blocksLoopbackHostFormsWithTrailingDot() {
        // 结尾的点是 DNS 绝对域名写法，`localhost.` 与 `localhost` 等价（都解析到 127.0.0.1）。
        // 字符串比较不归一化就会漏过，而 http_fetch / 声明式插件 / JS host.http 只有这一层字面校验。
        assertTrue(blocked("http://localhost./"))
        assertTrue(blocked("http://localhost.:8080/admin"))
        assertTrue(blocked("http://api.localhost./"))
        assertTrue(blocked("http://printer.local./"))
        assertTrue(blocked("http://127.0.0.1./"))
        // 公网域名的绝对写法不应被误伤
        assertTrue(allowed("https://example.com./"))
    }

    @Test
    fun allowsPublicAddresses() {
        assertTrue(allowed("https://api.github.com/user"))
        assertTrue(allowed("http://example.com/path?q=1"))
        assertTrue(allowed("https://8.8.8.8/"))
        assertTrue(allowed("https://1.1.1.1"))
    }

    @Test
    fun rejectsNonHttpSchemesAndBadUrls() {
        assertTrue(blocked("file:///etc/passwd"))
        assertTrue(blocked("ftp://example.com/x"))
        assertTrue(blocked("content://com.android.providers/x"))
        assertTrue(blocked("not a url"))
        assertTrue(blocked("http://"))
    }

    @Test
    fun blockedReasonIsUserReadable() {
        val result = checkOutboundHost("http://127.0.0.1:8080/")
        assertTrue(result is UrlCheck.Blocked)
        val reason = (result as UrlCheck.Blocked).reason
        assertTrue("原因应含 IP，便于用户判断：$reason", reason.contains("127.0.0.1"))
    }

    @Test
    fun privateAddressClassificationCoversEdgeCases() {
        assertTrue(isPrivateAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(isPrivateAddress(InetAddress.getByName("10.1.2.3")))
        assertTrue(isPrivateAddress(InetAddress.getByName("172.31.255.255")))
        assertTrue(isPrivateAddress(InetAddress.getByName("192.168.0.1")))
        assertTrue(isPrivateAddress(InetAddress.getByName("224.0.0.1")))   // 组播
        assertEquals(false, isPrivateAddress(InetAddress.getByName("172.32.0.1")))
        assertEquals(false, isPrivateAddress(InetAddress.getByName("93.184.216.34")))
    }

    @Test
    fun nat64WellKnownPrefixEmbedsPrivateIpv4() {
        // NAT64 64:ff9b::/96 把内嵌 IPv4 放在末 4 字节；必须递归判定，否则
        // localhost / 云元数据可经 NAT64 写法绕过字面校验（SSRF）。
        assertTrue(blocked("http://[64:ff9b::127.0.0.1]/"))
        assertTrue(blocked("http://[64:ff9b::169.254.169.254]/"))  // 云元数据
        assertTrue(blocked("http://[64:ff9b::10.0.0.1]/"))          // 私网
        // 直接对内嵌地址判定也应命中
        assertTrue(isPrivateAddress(InetAddress.getByName("64:ff9b::127.0.0.1")))
        assertTrue(isPrivateAddress(InetAddress.getByName("64:ff9b::169.254.169.254")))
    }

    @Test
    fun nat64WellKnownPrefixAllowsPublicIpv4() {
        // 内嵌公网 IPv4 不应被误拦
        assertTrue(allowed("http://[64:ff9b::8.8.8.8]/"))
        assertEquals(false, isPrivateAddress(InetAddress.getByName("64:ff9b::8.8.8.8")))
    }

    @Test
    fun nat64NonWellKnownPrefixStillUsesStandardV6Rules() {
        // 非 well-known 前缀不按 NAT64 处理：普通公网 IPv6 放行，唯一本地地址仍拦。
        assertTrue(allowed("http://[2001:4860:4860::8888]/"))
        assertTrue(blocked("http://[fd00::1]/"))
    }
}
