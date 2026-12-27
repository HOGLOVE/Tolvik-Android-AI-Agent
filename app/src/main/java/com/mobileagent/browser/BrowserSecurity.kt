package com.mobileagent.browser

import android.webkit.WebSettings
import java.net.URI
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/** 地址闸门的一次判定结果。 */
internal data class UrlVerdict(
    val allowed: Boolean,
    /** 规范化后的地址（只允许时有效）。 */
    val url: String = "",
    /** 拒绝原因（只读时有效），会原样出现在工具返回里给模型看。 */
    val reason: String = ""
)

/**
 * 浏览器安全基线（1.21.24）。
 *
 * 与 [com.mobileagent.ui.common.WebViewSecurity] 的区别：那边是「不可信 HTML 的静态渲染器」，
 * JS 全关、网络全禁；这里是真浏览器，必须开 JS 才能跑 React/SPA。所以不能复用那边的配置，
 * 只能把「能不开的一律不开」逐条写死在本文件里，并加一道 URL 闸门。
 *
 * 闸门分两处落：本文件的 [check] 管工具入口（browser_read 传进来的 url），
 * [BrowserEngine] 的 WebViewClient 管页面内点击跳转。两处都过才放行。
 */
internal object BrowserSecurity {

    private val ALLOWED_SCHEMES = setOf("http", "https")

    /** 本机与内网前缀：拦掉，避免模型被页面上的一句话骗去访问 127.0.0.1 上的管理接口。 */
    private val BLOCKED_HOSTS = setOf(
        "localhost", "localhost.localdomain", "127.0.0.1", "0.0.0.0", "::1", "[::1]"
    )

    private const val DNS_CACHE_TTL_MS = 10_000L
    private const val DNS_CACHE_MAX_ENTRIES = 128
    private data class DnsCacheEntry(val blockedReason: String?, val expiresAtMs: Long)
    private val dnsCache = ConcurrentHashMap<String, DnsCacheEntry>()

    /**
     * 判定一个待打开地址。
     *
     * 补全策略：没写 scheme 的裸域名补 `https://`（模型常给 `example.com`）；
     * 一旦带了 scheme 就严格白名单，不做「file:// 偷偷降级成 https」这种猜测。
     */
    fun check(rawUrl: String): UrlVerdict {
        val input = rawUrl.trim()
        if (input.isEmpty()) return UrlVerdict(false, reason = "地址为空")

        val withScheme = when {
            input.startsWith("//") -> "https:$input"
            hasScheme(input) -> input
            else -> "https://$input"
        }

        val scheme = withScheme.substringBefore("://").lowercase()
        if (scheme !in ALLOWED_SCHEMES) {
            return UrlVerdict(
                false,
                reason = "只支持 http/https（收到 $scheme://）；file:// 与 content:// 一律拒绝"
            )
        }

        val host = runCatching { URI(withScheme).host }.getOrNull()?.lowercase()
            ?: return UrlVerdict(false, reason = "地址解析失败：无法从 $input 里取出主机名")

        if (host.isEmpty()) return UrlVerdict(false, reason = "地址里没有主机名")

        blockedHostReason(host)?.let { return UrlVerdict(false, reason = it) }

        return UrlVerdict(true, url = withScheme)
    }

    /**
     * 网络请求入口使用的 DNS 预检：拒绝解析到任意本机/私网地址的域名。
     * 注意：WebView 随后会自行解析并连接，预检与连接之间仍存在 TOCTOU 窗口，
     * 因此这是纵深防御，不是 IP pinning，也不能宣称彻底消除 DNS rebinding。
     */
    fun checkResolved(rawUrl: String): UrlVerdict {
        val verdict = check(rawUrl)
        if (!verdict.allowed) return verdict
        val host = runCatching { URI(verdict.url).host }.getOrNull()
            ?: return UrlVerdict(false, reason = "地址解析失败")
        val normalized = host.removePrefix("[").removeSuffix("]")
        val isIpLiteral = normalized.contains(':') || normalized.all { it.isDigit() || it == '.' }
        if (isIpLiteral) return verdict
        val cacheKey = normalized.lowercase()
        val now = System.currentTimeMillis()
        val cached = dnsCache[cacheKey]
        if (cached != null && now < cached.expiresAtMs) {
            return if (cached.blockedReason == null) verdict else UrlVerdict(false, reason = cached.blockedReason)
        }
        val addresses = runCatching { InetAddress.getAllByName(normalized) }.getOrElse {
            return UrlVerdict(false, reason = "无法安全解析目标域名：$host")
        }
        if (addresses.isEmpty()) return UrlVerdict(false, reason = "目标域名没有可用地址：$host")
        val blocked = if (addresses.any(::isPrivateAddress)) {
            "域名解析到了本机或内网地址，已拒绝访问：$host"
        } else {
            null
        }
        if (dnsCache.size >= DNS_CACHE_MAX_ENTRIES) {
            dnsCache.entries.removeIf { it.value.expiresAtMs <= now }
            if (dnsCache.size >= DNS_CACHE_MAX_ENTRIES) dnsCache.clear()
        }
        dnsCache[cacheKey] = DnsCacheEntry(blocked, now + DNS_CACHE_TTL_MS)
        return if (blocked == null) verdict else UrlVerdict(false, reason = blocked)
    }

    /** 主机名命中本机/内网时返回拒绝原因，否则 null。 */
    private fun blockedHostReason(host: String): String? {
        val normalized = host.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()
        if (normalized in BLOCKED_HOSTS || normalized == "::1") {
            return "拒绝访问本机地址：$host（防被页面诱导访问本机服务）"
        }
        if (normalized.endsWith(".localhost")) return "拒绝访问本机地址：$host"
        if (normalized.endsWith(".local") || normalized.endsWith(".internal") ||
            normalized.endsWith(".home.arpa")
        ) return "拒绝访问内网地址：$host"

        // 拒绝所有非标准数字 IPv4 写法（2130706433 / 0x7f000001 / 0177.1），
        // WebView/系统网络栈可能把它们解析为环回地址。
        if (isNumericHostForm(normalized)) return "拒绝访问数字形式的主机地址：$host"

        val looksLikeIp = normalized.contains(':') ||
            (normalized.contains('.') && normalized.all { it.isDigit() || it == '.' })
        if (looksLikeIp) {
            val address = runCatching { InetAddress.getByName(normalized) }.getOrNull()
                ?: return "拒绝访问无法识别的 IP 地址：$host"
            if (isPrivateAddress(address)) return "拒绝访问内网/本机 IP：$host"
        }
        return null
    }

    internal fun isPrivateAddress(address: InetAddress): Boolean {
        if (BrowserProxyTargetPolicy.isNonPublic(address)) return true
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return true
        return when (address) {
            is Inet4Address -> {
                val bytes = address.address
                val first = bytes[0].toInt() and 0xff
                val second = bytes[1].toInt() and 0xff
                first == 0 || (first == 100 && second in 64..127)
            }
            is Inet6Address -> {
                val bytes = address.address
                val isIpv4Mapped = bytes.size == 16 && bytes.take(10).all { it == 0.toByte() } &&
                    bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
                val isNat64 = bytes.size == 16 &&
                    bytes[0] == 0x00.toByte() && bytes[1] == 0x64.toByte() &&
                    bytes[2] == 0xff.toByte() && bytes[3] == 0x9b.toByte() &&
                    (4..11).all { bytes[it] == 0.toByte() }
                if (isIpv4Mapped || isNat64) {
                    val mapped = InetAddress.getByAddress(bytes.copyOfRange(12, 16))
                    isPrivateAddress(mapped)
                } else {
                    val first = bytes[0].toInt() and 0xff
                    first == 0xfc || first == 0xfd
                }
            }
            else -> false
        }
    }

    private fun isNumericHostForm(host: String): Boolean {
        val parts = host.split('.')
        if (parts.isEmpty() || !parts.all { part ->
                val isHex = part.startsWith("0x", ignoreCase = true)
                val value = if (isHex) part.drop(2) else part
                value.isNotEmpty() && value.all { it.isDigit() || (isHex && it.lowercaseChar() in 'a'..'f') }
            }
        ) return false
        // 标准四段十进制 IPv4 留给 InetAddress 做网段判断；只拦非标准数字别写。
        val standardIpv4 = parts.size == 4 && parts.all { part ->
            part.length == 1 || !part.startsWith('0')
        } && parts.all { it.toIntOrNull()?.let { octet -> octet in 0..255 } == true }
        return !standardIpv4
    }

    private fun hasScheme(value: String): Boolean {
        val idx = value.indexOf("://")
        if (idx <= 0) return false
        val scheme = value.substring(0, idx)
        return scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
    }

    /**
     * 加固 WebSettings。**开 JS 是有意的**（浏览器要跑 SPA），其余全部收到最紧：
     * 不给文件访问、不给 content 访问、不混合内容、不要多窗口、媒体需手势。
     */
    fun harden(settings: WebSettings) {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        @Suppress("DEPRECATION")
        settings.databaseEnabled = true

        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false

        settings.setGeolocationEnabled(false)
        settings.setSupportMultipleWindows(false)
        settings.setSupportZoom(true)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.mediaPlaybackRequiresUserGesture = true
        settings.loadsImagesAutomatically = true
        settings.blockNetworkLoads = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.cacheMode = WebSettings.LOAD_DEFAULT
    }
}
