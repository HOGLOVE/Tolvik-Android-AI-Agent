package com.mobileagent.agent.web

import com.mobileagent.agent.tools.executeCancellable
import com.mobileagent.agent.tools.ssrfGuardInterceptor
import com.mobileagent.model.WebCapabilities
import com.mobileagent.net.HttpClients
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

/** 抓取结果（已通过安全校验；[body] 仍是原始文本，未做 HTML 清洗）。 */
internal data class WebPageResponse(
    val finalUrl: String,
    val statusCode: Int,
    val contentType: String,
    val body: String,
    val truncated: Boolean
)

/** 可注入的网页抓取器：单测替换成合成响应，不访问真实网络。 */
internal interface WebPageFetcher {
    suspend fun fetch(url: String): WebPageResponse
}

/**
 * 安全 HTTP 抓取器（任务书 3.3.3）。
 *
 * - 独立实例与拦截器（不共享供应商客户端的认证头/Cookie，绝不泄漏用户凭据）；
 *   连接池与线程池与全局共享（见 [HttpClients]），同 host 的 TLS 会话得以复用；
 * - 关闭自动重定向，手动逐跳校验（协议、内网、https→http 降级、次数上限）；
 * - [SafeDns] 在建连阶段拒绝内网解析，挡住 DNS 重绑定；
 * - 网络拦截器对每一跳再查一次字面地址；
 * - 连接/读取/整体超时与响应体大小都有硬上限。
 */
internal class SafeHttpWebPageFetcher(
    private val client: OkHttpClient = defaultClient(),
    private val maxBytes: Long = WebUrlSafety.MAX_BODY_BYTES,
    private val maxRedirects: Int = WebUrlSafety.MAX_REDIRECTS
) : WebPageFetcher {

    override suspend fun fetch(url: String): WebPageResponse = withContext(Dispatchers.IO) {
        var current = WebUrlSafety.validate(url)
        var redirects = 0
        while (true) {
            val request = Request.Builder()
                .url(current)
                .get()
                .header("Accept", "text/html,application/xhtml+xml,text/plain,application/json;q=0.9,*/*;q=0.1")
                .header("User-Agent", USER_AGENT)
                .build()
            val response = try {
                client.executeCancellable(request)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw WebAccessException("请求失败: ${e.message ?: e::class.simpleName}")
            }
            response.use { resp ->
                val code = resp.code
                if (code in 300..399) {
                    val location = resp.header("Location")
                        ?: throw WebAccessException("HTTP $code 重定向缺少 Location")
                    if (redirects >= maxRedirects) {
                        throw WebAccessException("重定向次数超过上限 $maxRedirects")
                    }
                    redirects++
                    current = WebUrlSafety.resolveRedirect(current, location)
                    return@use
                }
                if (code !in 200..299) {
                    throw WebAccessException("HTTP $code，无法读取该网页")
                }
                val contentType = WebUrlSafety.normalizeContentType(resp.header("Content-Type"))
                if (!WebUrlSafety.isSupportedContentType(contentType)) {
                    throw WebAccessException("不支持的内容类型: $contentType（仅限文本/HTML/JSON/XML）")
                }
                val (body, truncated) = readBody(resp, maxBytes)
                if (WebUrlSafety.looksBinary(body)) {
                    throw WebAccessException("响应体疑似二进制内容，已拒绝读取")
                }
                return@withContext WebPageResponse(
                    // 再校验一次：逐跳已校验，但最终地址仍要过同一入口才能作为来源回传。
                    finalUrl = WebUrlSafety.validate(resp.request.url.toString()),
                    statusCode = code,
                    contentType = contentType,
                    body = body,
                    truncated = truncated
                )
            }
        }
        // while(true) 的每个分支都已 return/throw；这行只为满足编译器对表达式类型的要求。
        @Suppress("UNREACHABLE_CODE")
        throw WebAccessException("重定向次数超过上限")
    }

    /** 有上限的字节读取；按 content-type 的 charset 解码，缺省 UTF-8。 */
    private fun readBody(response: okhttp3.Response, maxBytes: Long): Pair<String, Boolean> {
        val source = response.body?.source() ?: return "" to false
        val buffer = Buffer()
        var read = 0L
        while (read < maxBytes) {
            val n = source.read(buffer, maxBytes - read)
            if (n <= 0L) break
            read += n
        }
        val truncated = buffer.size == maxBytes && runCatching { source.peek().request(1) }.getOrDefault(false)
        val bytes = buffer.readByteArray()
        val charset = runCatching {
            response.body?.contentType()?.charset(Charsets.UTF_8)
        }.getOrNull() ?: Charsets.UTF_8
        val text = runCatching { String(bytes, charset) }.getOrElse { String(bytes, Charsets.UTF_8) }
        return text to truncated
    }

    companion object {
        private const val USER_AGENT = "Tolvik/1.23.35 (Android; web reader)"

        fun defaultClient(): OkHttpClient = HttpClients.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            // 手动跟随重定向：每一跳都要过安全校验（公网初始 http:// 阅读有意放行，但 https→http 降级与私网 SSRF 均被拦截）。
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(SafeDns())
            .addNetworkInterceptor(ssrfGuardInterceptor)
            .build()
    }
}

/**
 * 内置 Read URL 适配器：无需任何 API Key，始终可用。
 *
 * 只提供读取能力（supportsSearch=false）——搜索必须由供应商原生能力或插件声明，
 * 宿主不会伪造搜索结果。
 */
internal class BuiltinReadUrlAdapter(
    private val fetcher: WebPageFetcher = SafeHttpWebPageFetcher()
) : WebAccessAdapter {
    override val id: String = "builtin:read_url"
    override val displayName: String = "内置网页阅读"

    /** 安全兜底读取器：优先级最低，但任何 URL 都可处理。 */
    override val priority: Int = 0

    override fun canReadUrl(url: String): Boolean = true

    override val capabilities: WebCapabilities = WebCapabilities(
        supportsSearch = false,
        supportsReadUrl = true,
        supportsPagination = true,
        supportsResultReference = true,
        supportedContentTypes = WebUrlSafety.SUPPORTED_CONTENT_TYPES,
        maxResultSize = WebUrlSafety.MAX_TEXT_CHARS
    )

    override suspend fun readUrl(url: String, offset: Int, maxChars: Int): WebReadResponse {
        val safeUrl = WebUrlSafety.validate(url)
        val chars = WebUrlSafety.coerceReadChars(maxChars)
        val page = fetcher.fetch(safeUrl)
        if (page.contentType.isNotEmpty() && !WebUrlSafety.isSupportedContentType(page.contentType)) {
            throw WebAccessException("不支持的内容类型: ${page.contentType}")
        }
        // 抓取器已做一次嗅探；适配器层再查一次，保证替换成任何 Fetcher 实现也不会把二进制喂给模型。
        if (WebUrlSafety.looksBinary(page.body)) {
            throw WebAccessException("响应体疑似二进制内容，已拒绝读取")
        }
        val extracted = HtmlText.extract(page.body, page.contentType)
        val text = extracted.text
        if (text.isBlank()) {
            throw WebAccessException("未提取到正文（页面可能是脚本渲染或空内容）")
        }
        // offset 必须回报对齐后的起点，否则落在代理对中间时续读会漏读一个字符。
        val start = WebUrlSafety.alignOffset(text, WebUrlSafety.coerceOffset(offset))
        val content = WebUrlSafety.slice(text, start, chars)
        return WebReadResponse(
            requestedUrl = safeUrl,
            finalUrl = page.finalUrl,
            title = extracted.title,
            contentType = page.contentType.ifBlank { "text/plain" },
            content = content,
            offset = start.coerceAtMost(text.length),
            totalChars = text.length,
            provider = displayName,
            // 两种截断都要报：抓取时的字节上限，以及正文提取时的字符上限。
            // 只报前者会让长文在 20 万字符处静默「已到末尾」。
            truncated = page.truncated || extracted.truncated
        )
    }
}
