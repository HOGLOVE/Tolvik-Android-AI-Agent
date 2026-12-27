package com.mobileagent.agent.tools

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * [checkOutboundHost] 的判定结果。
 *
 * [Blocked] 带一条用户可读的原因，直接透给模型/插件，别让它只看到「失败」。
 */
sealed interface UrlCheck {
    data object Allowed : UrlCheck
    data class Blocked(val reason: String) : UrlCheck
}

/**
 * 出站 URL 守卫：拦掉指向本机与内网的地址。
 *
 * 为什么要拦：`http_fetch` 与 JS 插件的 `host.http` 都是「让模型/插件决定访问哪里」的工具，
 * 不加限制就构成 SSRF——模型被提示注入后可以读 `http://127.0.0.1:8080` 上的管理接口，
 * 或扫 192.168.x.x / 10.x 的内网设备，结果会原样回到对话里。
 *
 * 判定只做**字面与字面解析**（IP 字面量 + 常见内网主机名 + `.local`），
 * **不做 DNS 解析**：本函数要能在纯 JVM 单测里跑，且解析结果会随时间变化（DNS rebinding
 * 也拦不住）；需要更强保证时应在真正建连那一层固定 IP 后再校验一次。
 *
 * 单测见 `UrlGuardTest`。
 */
internal fun checkOutboundHost(rawUrl: String): UrlCheck {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull()
        ?: return UrlCheck.Blocked("URL 格式不合法")
    val scheme = uri.scheme?.lowercase() ?: return UrlCheck.Blocked("URL 缺少协议")
    if (scheme != "http" && scheme != "https") {
        return UrlCheck.Blocked("只允许 http/https，收到 $scheme")
    }
    if (uri.rawUserInfo != null) {
        return UrlCheck.Blocked("URL 不得包含用户名或密码等凭据")
    }
    // IPv6 字面量在 URI 里可能带方括号（如 [::1]）；不剥掉会解析失败而漏过内网判定。
    val rawHost = uri.host?.trim()?.lowercase()?.removeSurrounding("[", "]")
        ?: return UrlCheck.Blocked("URL 缺少主机名")
    // 结尾的点是 DNS 绝对域名写法：`localhost.` / `printer.local.` 与不带点完全等价，
    // 但会让所有字符串比较失效（`localhost.` != `localhost`）。`http_fetch`、声明式插件与
    // JS `host.http` 只有这一层字面校验，不归一化就是一个可直连 127.0.0.1 的 SSRF 缺口。
    val host = rawHost.trimEnd('.')
    if (host.isEmpty()) return UrlCheck.Blocked("URL 缺少主机名")

    if (host == "localhost" || host.endsWith(".localhost")) {
        return UrlCheck.Blocked("禁止访问本机地址: $host")
    }
    if (host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".home.arpa")) {
        return UrlCheck.Blocked("禁止访问内网主机名: $host")
    }

    // 点分数字里的前导零（如 0177.0.0.1）：不同 URL 解析器会按八进制/十进制得到不同地址，
    // 属于歧义写法，直接拒绝，避免「入口判成公网、OkHttp 连到本机」的绕过。
    val dotted = host.split('.')
    if (dotted.size > 1 && dotted.all { part -> part.isNotEmpty() && part.all { it.isDigit() } } &&
        dotted.any { part -> part.length > 1 && part[0] == '0' }
    ) {
        return UrlCheck.Blocked("禁止访问带前导零的数字主机: $host")
    }

    // URI 在主机名是 IP 字面量时原样保留（含 IPv6 的方括号已由 URI 去掉），
    // 但 0x7f.1 / 2130706433 这类别写不会走 InetAddress 解析，所以下面单独处理数字主机。
    val literal = parseIpLiteral(host)
    if (literal != null) {
        return if (isPrivateAddress(literal)) {
            UrlCheck.Blocked("禁止访问内网/本机 IP: $host")
        } else {
            UrlCheck.Allowed
        }
    }
    // 含冒号只能是 IPv6 字面量；解析不出来（如带 zone-id 的 `[fe80::1%25wlan0]`）
    // 必须按失败关闭处理。否则入口会把它当“已校验的 IP 字面量”跳过 DNS 检查，
    // 而不同 HTTP 栈对 zone-id 的解析差异可能把请求送到链路本地地址。
    if (host.contains(':')) {
        return UrlCheck.Blocked("无法解析的 IPv6 地址: $host")
    }

    // 纯数字单段主机（如 http://2130706433/ = 127.0.0.1）与十六进制写法
    if (isNumericHostForm(host)) {
        return UrlCheck.Blocked("禁止访问数字形式的主机地址: $host")
    }

    return UrlCheck.Allowed
}

/**
 * 网络拦截器：对**每一跳**请求（含 3xx 重定向的后续请求）重新做 [checkOutboundHost]。
 *
 * 为什么用 network interceptor 而不是 application interceptor：后者只看到最初那一次请求，
 * 重定向由 OkHttp 内部的 follow-up 完成，公网地址 302 到 `http://127.0.0.1/` 就能绕过入口处的检查。
 * 本拦截器与入口检查共用同一份判定，不做 DNS 解析（避免误伤 VPN/fake-ip/Tailscale 环境）。
 */
internal val ssrfGuardInterceptor = okhttp3.Interceptor { chain ->
    val request = chain.request()
    (checkOutboundHost(request.url.toString()) as? UrlCheck.Blocked)?.let {
        throw java.io.IOException(it.reason)
    }
    chain.proceed(request)
}

/** `localhost` / 内网 / 环回判定；[parseIpLiteral] 解析不了时返回 null，交给调用方决定。 */
private fun parseIpLiteral(host: String): InetAddress? {
    // 只认「看起来像 IP」的字面量，避免把普通域名送去解析（那会产生真实 DNS 查询）
    val looksLikeIpv4 = host.all { it.isDigit() || it == '.' } && host.contains('.')
    val looksLikeIpv6 = host.contains(':')
    if (!looksLikeIpv4 && !looksLikeIpv6) return null
    return runCatching { InetAddress.getByName(host) }.getOrNull()
}

/** 环回 / 私有 / 链路本地 / 组播 / 通配 / CGNAT 等一律视为内网。 */
internal fun isPrivateAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress ||
        address.isLinkLocalAddress || address.isSiteLocalAddress ||
        address.isMulticastAddress
    ) {
        return true
    }
    return when (address) {
        is Inet4Address -> {
            val bytes = address.address
            val b0 = bytes[0].toInt() and 0xFF
            // 100.64.0.0/10 运营商级 NAT
            if (isCgnatAddress(address)) return true
            // 0.0.0.0/8
            if (b0 == 0) return true
            false
        }

        is Inet6Address -> {
            // ::ffff:127.0.0.1 这类 v4-mapped 也要判到，不能只看 v6 前缀
            val bytes = address.address
            if (bytes.size == 16 && bytes.take(10).all { it == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
            ) {
                val v4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
                return runCatching { isPrivateAddress(InetAddress.getByAddress(v4)) }.getOrDefault(true)
            }
            // SIIT IPv4-translated IPv6（::ffff:0:0:0/96，RFC 2765，如 ::ffff:0:127.0.0.1）
            if (bytes.size == 16 && (0..7).all { bytes[it] == 0.toByte() } &&
                bytes[8] == 0xFF.toByte() && bytes[9] == 0xFF.toByte() &&
                bytes[10] == 0.toByte() && bytes[11] == 0.toByte()
            ) {
                val v4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
                return runCatching { isPrivateAddress(InetAddress.getByAddress(v4)) }.getOrDefault(true)
            }
            // IPv4-compatible IPv6（::/96，如 ::127.0.0.1）：前 12 字节全 0，末 4 字节为内嵌 IPv4
            if (bytes.size == 16 && (0..11).all { bytes[it] == 0.toByte() }) {
                val v4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
                return runCatching { isPrivateAddress(InetAddress.getByAddress(v4)) }.getOrDefault(true)
            }
            // NAT64 well-known 前缀 64:ff9b::/96（RFC 6052）：末 4 字节是内嵌 IPv4。
            // 不递归判定的话，localhost / 云元数据可经 `64:ff9b::7f00:1` 等写法绕过字面校验。
            if (bytes.size == 16 && isNat64WellKnown(bytes)) {
                val v4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
                return runCatching { isPrivateAddress(InetAddress.getByAddress(v4)) }.getOrDefault(true)
            }
            // 6to4 前缀 2002::/16（RFC 3056）：第 2..5 字节为内嵌 IPv4
            if (bytes.size == 16 && bytes[0] == 0x20.toByte() && bytes[1] == 0x02.toByte()) {
                val v4 = byteArrayOf(bytes[2], bytes[3], bytes[4], bytes[5])
                return runCatching { isPrivateAddress(InetAddress.getByAddress(v4)) }.getOrDefault(true)
            }
            // Teredo 隧道前缀 2001:0000::/32（RFC 4380）：内嵌混淆 IPv4，一律按非公网直连拦截
            if (bytes.size == 16 && bytes[0] == 0x20.toByte() && bytes[1] == 0x01.toByte() &&
                bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte()
            ) {
                return true
            }
            // 唯一本地地址 fc00::/7
            val b0 = bytes[0].toInt() and 0xFF
            b0 == 0xFC || b0 == 0xFD
        }

        else -> false
    }
}

/**
 * 是否为 NAT64 well-known 前缀 `64:ff9b::/96`（RFC 6052）内的地址。
 *
 * 布局（16 字节）：`00 64 ff 9b` + 8 字节全 0 + 末 4 字节内嵌 IPv4。
 * 只认 well-known 前缀（不认网络特定前缀），避免误伤正常 IPv6。
 */
private fun isNat64WellKnown(bytes: ByteArray): Boolean {
    val expected = byteArrayOf(0x00, 0x64, 0xFF.toByte(), 0x9B.toByte())
    for (i in expected.indices) {
        if (bytes[i] != expected[i]) return false
    }
    // 第 4..11 字节必须为 0（/96 前缀 remainder）
    for (i in 4..11) {
        if (bytes[i] != 0.toByte()) return false
    }
    return true
}

/**
 * 100.64.0.0/10（运营商级 NAT，RFC 6598）。
 *
 * 单独暴露的原因：Android 上该段基本只出现在 VPN 场景（Tailscale MagicDNS `*.ts.net` → 100.x、
 * 部分企业内网 DNS）。`http_fetch` / 插件 HTTP 若一律拒绝，会让这些环境的联网能力直接失效，
 * 属于行为回退，所以只有「用户可预期的抓取路径」才采用更严格的默认判定。
 */
internal fun isCgnatAddress(address: InetAddress): Boolean {
    if (address !is Inet4Address) return false
    val bytes = address.address
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    return b0 == 100 && b1 in 64..127
}

/**
 * 云厂商元数据地址 100.100.100.200（阿里云）。
 *
 * 它在 CGNAT 段内，一旦允许 CGNAT 就失去了 `isPrivateAddress` 这层保护；
 * 云手机/模拟器里被模型读到实例凭据的后果太重，所以单独再拦一次。
 * 链路本地元数据 169.254.169.254 已由 `isLinkLocalAddress` 覆盖。
 */
internal fun isCloudMetadataAddress(address: InetAddress): Boolean {
    val v4 = when (address) {
        is Inet4Address -> address
        is Inet6Address -> {
            val bytes = address.address
            if (bytes.size == 16 && bytes.take(10).all { it == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
            ) {
                runCatching {
                    InetAddress.getByAddress(byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15]))
                }.getOrNull() as? Inet4Address
            } else {
                null
            }
        }
        else -> null
    } ?: return false
    val b = v4.address
    return (b[0].toInt() and 0xFF) == 100 &&
        (b[1].toInt() and 0xFF) == 100 &&
        (b[2].toInt() and 0xFF) == 100 &&
        (b[3].toInt() and 0xFF) == 200
}

/**
 * 纯数字 / 十六进制的 IPv4 变体（`2130706433`、`0x7f000001`、`0177.0.0.1`）。
 *
 * 这些写法在 OkHttp 里会被当作 IPv4 解析成 127.0.0.1，但不会经过 [parseIpLiteral] 的
 * `a.b.c.d` 形态判断，所以单独拦。
 */
private fun isNumericHostForm(host: String): Boolean {
    val parts = host.split('.')
    if (parts.isEmpty()) return false
    return parts.all { part ->
        part.isNotEmpty() && (
            // 纯十进制段（`2130706433`、`127.1`）
            part.all { it.isDigit() } ||
                // 0x 前缀段：前缀大小写都要认（`0X7F.0.0.1` 与 `0x7f.0.0.1` 等价）。
                // 只对带 0x 的段放宽十六进制判定，避免把 `abc.de` 这类合法域名误判成数字形式。
                (part.startsWith("0x", ignoreCase = true) && part.length > 2 &&
                    part.substring(2).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' })
            )
    }
}
