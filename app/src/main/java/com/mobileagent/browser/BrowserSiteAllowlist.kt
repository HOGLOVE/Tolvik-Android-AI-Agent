package com.mobileagent.browser

import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 浏览器站点放行表（1.21.29，P2.3）。
 *
 * 只在进程内存里存：进程重启即全部失效，一次误点不会变成长期后门。
 * 粒度是 host 精确匹配——`a.example.com` 与 `example.com` 互不覆盖，端口一律丢弃，
 * 大小写不敏感。默认仍是「每次都问」，只有用户点过「本会话允许此站点」才进这张表。
 */
object BrowserSiteAllowlist {

    private val hosts = LinkedHashSet<String>()

    private val _hosts = MutableStateFlow<List<String>>(emptyList())

    /** 已放行站点（顺序 = 放行先后），给设置页展示用。 */
    val hostsFlow: StateFlow<List<String>> = _hosts.asStateFlow()

    /** 放行一个站点；成功返回 true。 */
    fun allow(rawHost: String?): Boolean {
        val host = normalize(rawHost) ?: return false
        synchronized(hosts) {
            if (!hosts.add(host)) return false
            publish()
            return true
        }
    }

    /** 撤销一个站点；成功返回 true。 */
    fun revoke(rawHost: String?): Boolean {
        val host = normalize(rawHost) ?: return false
        synchronized(hosts) {
            if (!hosts.remove(host)) return false
            publish()
            return true
        }
    }

    /** 清空全部放行；返回被清掉的条目数。 */
    fun clear(): Int {
        synchronized(hosts) {
            val n = hosts.size
            if (n == 0) return 0
            hosts.clear()
            publish()
            return n
        }
    }

    fun isAllowed(rawHost: String?): Boolean {
        val host = normalize(rawHost) ?: return false
        synchronized(hosts) { return host in hosts }
    }

    fun snapshot(): List<String> = synchronized(hosts) { hosts.toList() }

    /**
     * 从 URL 里取 host（只认 http/https，`about:blank` 等返回 null）。
     *
     * 放行判定必须用「当前页面真实 host」而不是模型给的参数，
     * 否则模型可以拿 A 站点的 URL 骗到对 B 站点的免确认。
     */
    fun hostOf(url: String?): String? {
        val text = url?.trim().orEmpty()
        if (text.isEmpty()) return null
        val scheme = try {
            URI(text).scheme?.lowercase()
        } catch (e: Exception) {
            null
        } ?: return null
        if (scheme != "http" && scheme != "https") return null
        return normalize(text)
    }

    /** 归一化到一个 host 字面量：去 scheme、去端口、去 userinfo、去尾部点、转小写。 */
    fun normalize(raw: String?): String? {
        val text = raw?.trim()?.lowercase().orEmpty()
        if (text.isEmpty()) return null
        val withScheme = if (text.contains("://")) text else "https://$text"
        val host = try {
            URI(withScheme).host
        } catch (e: Exception) {
            null
        }?.trim()?.trimEnd('.').orEmpty()
        if (host.isEmpty()) return null
        if (host.any { it.isWhitespace() || it == '/' || it == '@' || it == '?' || it == '#' }) return null
        return host
    }

    private fun publish() {
        _hosts.value = synchronized(hosts) { hosts.toList() }
    }
}

/**
 * `browser_act` 的确认策略（1.21.29）：当前页面 host 已被用户放行时，跳过确认浮层。
 *
 * 独立成对象是为了能纯 JVM 单测——策略错判要么白弹窗，要么该拦的没拦。
 */
internal object BrowserActConfirmPolicy {

    const val TOOL = "browser_act"

    fun allowWithoutConfirm(toolName: String, host: String?): Boolean =
        toolName == TOOL && BrowserSiteAllowlist.isAllowed(host)
}
