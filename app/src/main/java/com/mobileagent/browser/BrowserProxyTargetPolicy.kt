package com.mobileagent.browser

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * DNS policy for the future loopback WebView proxy.
 *
 * The proxy must connect to one of the returned InetAddress instances directly (not resolve the
 * hostname again). Rejecting the whole answer set when any address is non-public prevents a
 * mixed public/private DNS response from being used as a fallback path.
 */
internal object BrowserProxyTargetPolicy {
    internal data class Decision(
        val allowed: Boolean,
        val addresses: List<InetAddress> = emptyList(),
        val reason: String = ""
    )

    fun resolvePublic(
        host: String,
        resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName
    ): Decision {
        val normalized = host.trim().trimEnd('.').removePrefix("[").removeSuffix("]")
        if (normalized.isBlank() || normalized.any { it.isWhitespace() }) {
            return Decision(false, reason = "无效目标主机名")
        }
        val resolved = runCatching { resolver(normalized) }.getOrElse {
            return Decision(false, reason = "目标域名解析失败")
        }
        if (resolved.isEmpty()) return Decision(false, reason = "目标域名没有解析地址")
        if (resolved.any(::isNonPublic)) {
            return Decision(false, reason = "DNS 返回了非公网地址，拒绝整个目标地址集")
        }
        // Copy the list so callers cannot mutate the resolver's array after validation.
        return Decision(true, resolved.toList())
    }

    /** The proxy must use this exact address for Socket.connect; never resolve host a second time. */
    fun isNonPublic(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return true
        return when (address) {
            is Inet4Address -> {
                val b = address.address.map { it.toInt() and 0xff }
                val a = b[0]
                val second = b[1]
                a == 0 || a == 10 || a == 127 ||
                    (a == 100 && second in 64..127) ||
                    (a == 169 && second == 254) ||
                    (a == 172 && second in 16..31) ||
                    (a == 192 && second == 168) ||
                    (a == 192 && second == 0) ||
                    (a == 192 && second == 2) ||
                    (a == 198 && second in 18..19) ||
                    (a == 198 && second == 51 && b[2] == 100) ||
                    (a == 203 && second == 0 && b[2] == 113) || a >= 224
            }
            is Inet6Address -> {
                val b = address.address
                val first = b[0].toInt() and 0xff
                val mappedV4 = b.size == 16 && b.take(10).all { it == 0.toByte() } &&
                    b[10] == 0xff.toByte() && b[11] == 0xff.toByte()
                if (mappedV4) {
                    isNonPublic(InetAddress.getByAddress(b.copyOfRange(12, 16)))
                } else {
                    // Only global-unicast 2000::/3 is accepted. This rejects ULA, link-local,
                    // unspecified, IPv4-compatible and special-purpose IPv6 ranges by default.
                    first and 0xe0 != 0x20 ||
                        (first == 0x20 && (b[1].toInt() and 0xff) == 0x01 &&
                            (b[2].toInt() and 0xff) == 0x0d && (b[3].toInt() and 0xff) == 0xb8)
                }
            }
            else -> true
        }
    }
}
