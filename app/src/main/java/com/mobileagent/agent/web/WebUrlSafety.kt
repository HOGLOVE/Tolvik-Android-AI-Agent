package com.mobileagent.agent.web

import com.mobileagent.agent.tools.UrlCheck
import com.mobileagent.agent.tools.checkOutboundHost
import com.mobileagent.agent.tools.isCgnatAddress
import com.mobileagent.agent.tools.isCloudMetadataAddress
import com.mobileagent.agent.tools.isPrivateAddress
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import okhttp3.Dns

/**
 * URL 阅读安全策略（纯函数 + DNS 解析器，便于单测）。
 *
 * 任务书 3.3.3 的硬性要求全部在这里落地：
 * - 只允许 http/https，拒绝带凭据的 URL；
 * - 拒绝 localhost / 内网 IP / 内网主机名 / 云元数据地址（复用 [checkOutboundHost]）；
 * - 每一跳重定向都重新校验，且禁止 https→http 降级；
 * - [SafeDns] 在建连解析阶段再次拒绝内网地址，挡住 DNS 重绑定；
 * - 正文按码点安全切片，供分页读取。
 */
internal object WebUrlSafety {

    /** 最多跟随的重定向次数。 */
    const val MAX_REDIRECTS: Int = 3

    /** 抓取响应体的内存上限（防止失控端点 OOM）。 */
    const val MAX_BODY_BYTES: Long = 2L * 1024 * 1024

    /** 正文进入模型前的最大字符数（超过部分由分页读取）。 */
    const val MAX_TEXT_CHARS: Int = 200_000

    /** 单次 read_url 的默认/最大返回字符数。 */
    const val DEFAULT_READ_CHARS: Int = 6_000
    const val MAX_READ_CHARS: Int = 12_000

    /** 支持的内容类型；缺省 content-type 时按文本尝试，二进制嗅探另做。 */
    internal val SUPPORTED_CONTENT_TYPES: Set<String> = setOf(
        "text/html",
        "application/xhtml+xml",
        "text/plain",
        "text/markdown",
        "text/x-markdown",
        "application/json",
        "application/xml",
        "text/xml",
        "application/rss+xml",
        "application/atom+xml",
        "application/ld+json"
    )

    /**
     * 公共 URL 安全入口（T02）：字面校验 + **DNS 解析阶段**校验。
     *
     * 与 [validate] 的分工：[validate] 是纯字面检查，用于「只展示、不访问」的场景
     * （搜索结果来源、插件自报地址等）；**凡是即将交给某个适配器实际抓取**的 URL，
     * 必须先过本函数——内置、插件、Provider 适配器无一例外。
     *
     * 内置抓取器另有 [SafeDns] 在建连时再查一次；插件适配器不受宿主 Fetcher 约束，
     * 因此这一层是插件路径唯一的 DNS 防护。解析器可注入，单测不会产生真实 DNS 查询。
     *
     * @throws WebAccessException 字面不合法、无法解析或解析到受限地址
     */
    fun validateForAccess(
        raw: String,
        timeoutMs: Long = DNS_TIMEOUT_MS,
        resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }
    ): String {
        val safe = validate(raw)
        val host = runCatching { URI(safe).host }.getOrNull()
            ?.trim()?.removeSurrounding("[", "]")
            ?.takeIf { it.isNotEmpty() }
            ?: throw WebAccessException("URL 缺少主机名")
        // IP 字面量已在 validate() 里按地址本身判定过，不重复解析。
        if (isIpLiteral(host)) return safe
        val addresses = resolveBounded(host, resolver, timeoutMs)
        if (addresses.any { isPrivateAddress(it) }) {
            // 典型场景：域名先解析到公网通过入口检查，再被换成内网地址（DNS 重绑定前置形态）。
            throw WebAccessException("拒绝访问解析到内网/本机的地址: $host")
        }
        return safe
    }

    /**
     * 有界解析：阻塞式 DNS 调用无法被协程取消，`withTimeout` 只会在解析**返回后**
     * 补一个超时错误——慢但成功的解析反而被当成失败。这里用独立线程 + 限时等待，
     * 让「超时」是真的时限，而不是一条事后错误。
     */
    private fun resolveBounded(
        host: String,
        resolver: (String) -> List<InetAddress>,
        timeoutMs: Long
    ): List<InetAddress> {
        val future = try {
            dnsExecutor.submit(Callable { resolver(host) })
        } catch (e: RejectedExecutionException) {
            // 并发解析已满：快速失败，别让调用方排队等到超时还不知道原因。
            throw WebAccessException("主机解析任务过多，请稍后重试: $host")
        }
        val addresses = try {
            future.get(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw WebAccessException("主机解析超时: $host")
        } catch (e: ExecutionException) {
            when (val cause = e.cause) {
                is WebAccessException -> throw cause
                is InterruptedException -> throw cause
                else -> throw WebAccessException("无法解析主机: $host")
            }
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw WebAccessException("主机解析被中断: $host")
        }
        if (addresses.isEmpty()) throw WebAccessException("无法解析主机: $host")
        return addresses
    }

    /**
     * 不信任适配器自报的最终 URL：只接受能通过字面安全校验的地址，否则回落到请求地址。
     * 插件返回的 final_url / redirect URL 不得直接作为来源展示或后续访问依据。
     */
    fun sanitizeReportedUrl(reported: String, fallback: String): String {
        val text = reported.trim()
        if (text.isEmpty()) return fallback
        return runCatching { validate(text) }.getOrDefault(fallback)
    }

    /** 主机名是否是 IP 字面量（无需 DNS 解析）。 */
    private fun isIpLiteral(host: String): Boolean =
        host.contains(':') || (host.contains('.') && host.all { it.isDigit() || it == '.' })

    /**
     * 校验并规范化待抓取 URL。
     *
     * @throws WebAccessException 任何不满足安全要求的输入
     */
    fun validate(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) throw WebAccessException("URL 不能为空")
        if (text.length > MAX_URL_CHARS) throw WebAccessException("URL 过长")
        val uri = runCatching { URI(text) }.getOrNull()
            ?: throw WebAccessException("URL 格式不合法")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw WebAccessException("仅支持 http/https，收到 ${scheme ?: "缺少协议"}")
        }
        if (uri.rawUserInfo != null) {
            throw WebAccessException("URL 不得包含用户名或密码等凭据")
        }
        if (uri.host.isNullOrBlank()) throw WebAccessException("URL 缺少主机名")
        when (val check = checkOutboundHost(text)) {
            is UrlCheck.Blocked -> throw WebAccessException(check.reason)
            UrlCheck.Allowed -> Unit
        }
        // 片段不会发给服务端，去掉可避免同一页面因锚点被当成不同结果。
        return text.substringBefore('#')
    }

    /**
     * 解析下一跳地址：相对路径按当前 URL 补全，每一跳都重新校验。
     * https → http 的降级直接拒绝，避免安全上下文被重定向降级。
     */
    fun resolveRedirect(current: String, location: String): String {
        val next = runCatching { URI(current).resolve(location.trim()) }.getOrNull()
            ?: throw WebAccessException("重定向地址不合法")
        val scheme = next.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw WebAccessException("重定向到不支持的协议: ${scheme ?: "未知"}")
        }
        if (URI(current).scheme?.equals("https", ignoreCase = true) == true && scheme == "http") {
            throw WebAccessException("拒绝从 HTTPS 降级重定向到 HTTP")
        }
        return validate(next.toString())
    }

    /** content-type 归一化（去掉 charset 等参数）。 */
    fun normalizeContentType(raw: String?): String =
        raw?.substringBefore(';')?.trim()?.lowercase().orEmpty()

    /** 是否可当作文本处理；缺省 content-type 时允许尝试（随后做二进制嗅探）。 */
    fun isSupportedContentType(raw: String?): Boolean {
        val normalized = normalizeContentType(raw)
        return normalized.isEmpty() || normalized in SUPPORTED_CONTENT_TYPES
    }

    /** 正文是否像二进制（含 NUL 或替换字符占比过高）；是则拒绝，避免把乱码喂给模型。 */
    fun looksBinary(text: String): Boolean {
        if (text.isEmpty()) return false
        if (text.indexOf('\u0000') >= 0) return true
        val sample = text.take(4_096)
        val replacement = sample.count { it == '\uFFFD' }
        return replacement > sample.length / 10
    }

    /**
     * 把任意 offset 对齐到完整码点起点（落在低位代理上时前移一位）。
     *
     * 适配器必须用对齐后的值填 [WebReadResponse.offset]：如果只对齐正文却回报原 offset，
     * `offset + content.length` 会把下一个字符算漏，续读时永久跳过半个代理对之后的一个字符。
     */
    fun alignOffset(text: String, offset: Int): Int {
        val start = offset.coerceIn(0, text.length)
        return if (start in 1 until text.length && Character.isLowSurrogate(text[start])) start - 1 else start
    }

    /** 按码点安全切片：返回从 [offset] 开始、最多 [maxChars] 个字符的片段。 */
    fun slice(text: String, offset: Int, maxChars: Int): String {
        if (text.isEmpty()) return ""
        val start = alignOffset(text, offset)
        var end = (start + maxChars.coerceAtLeast(0)).coerceAtMost(text.length)
        if (end in 1 until text.length && Character.isLowSurrogate(text[end])) {
            // 切点落在代理对中间：向后补 1 位取完整码点，绝不能回退。
            // 回退会让 maxChars=1 时返回空串，而 hasMore 仍为真、nextOffset 原地不动，
            // 模型按 next_offset 续读会卡在同一个 offset 上无限重试。
            end = (end + 1).coerceAtMost(text.length)
        }
        if (end <= start) return ""
        return text.substring(start, end)
    }

    /** 单次读取字符数：钳到 [1, MAX_READ_CHARS]。 */
    fun coerceReadChars(requested: Int?): Int =
        (requested ?: DEFAULT_READ_CHARS).coerceIn(1, MAX_READ_CHARS)

    /** 偏移量：负数按 0 处理，避免越界异常。 */
    fun coerceOffset(requested: Int?): Int = (requested ?: 0).coerceAtLeast(0)

    private const val MAX_URL_CHARS = 8_192

    /** 主机解析时限：正常 DNS 在百毫秒级，5 秒已是宽松上限。 */
    private const val DNS_TIMEOUT_MS = 5_000L

    /** 同时进行的解析上限；超过即快速失败，避免卡住的查询无限占用线程。 */
    private const val MAX_CONCURRENT_DNS = 16

    /**
     * 解析专用线程池：守护线程、空闲回收。
     *
     * 必须有上限：阻塞式解析无法被中断，卡住的查询会一直占着线程；用 cachedThreadPool
     * 时每个慢查询都新建线程，连续读取多个不响应的域名就能把线程数堆到系统上限。
     * 超过上限时快速失败，由调用方转成可读错误，不排队等待（排队会让“5s 时限”名不副实）。
     */
    private val dnsExecutor: ExecutorService = ThreadPoolExecutor(
        0,
        MAX_CONCURRENT_DNS,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { runnable -> Thread(runnable, "web-url-safety-dns").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )
}

/**
 * 建连阶段的安全 DNS：解析结果中只要出现环回/内网/链路本地地址就拒绝。
 *
 * 只在真正建连时调用，因此比入口检查多挡住一类攻击：公网域名先解析到公网地址通过入口检查，
 * 建连前再解析时被换成 `127.0.0.1`（DNS 重绑定）。[resolver] 可注入，便于纯 JVM 单测。
 *
 * @param allowCgnat 是否放行 100.64.0.0/10。内置网页抓取保持 false（抓任意网页，
 *   没有理由访问运营商级 NAT 段）；`http_fetch`、声明式插件与 JS `host.http` 传 true——
 *   Tailscale MagicDNS 与部分企业内网 DNS 落在该段，一律拒绝会让这些环境直接失效。
 *   无论是否放行，云元数据地址（100.100.100.200）始终拒绝。
 */
internal class SafeDns(
    private val allowCgnat: Boolean = false,
    private val resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }
) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = runCatching { resolver(hostname) }
            .getOrElse { throw UnknownHostException("无法解析主机: $hostname") }
        if (addresses.isEmpty()) throw UnknownHostException("无法解析主机: $hostname")
        if (addresses.any { isBlockedAtResolve(it) }) {
            throw UnknownHostException("拒绝访问解析到内网/本机的地址: $hostname")
        }
        return addresses
    }

    private fun isBlockedAtResolve(address: InetAddress): Boolean {
        // 元数据地址在 CGNAT 段内，必须先判：放行 CGNAT 不等于放行它。
        if (isCloudMetadataAddress(address)) return true
        if (allowCgnat && isCgnatAddress(address)) return false
        return isPrivateAddress(address)
    }
}
