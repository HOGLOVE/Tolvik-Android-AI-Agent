package com.mobileagent.agent.tools

import com.mobileagent.data.prefs.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import java.io.IOException

/**
 * 明文 HTTP 收紧：默认只允许 HTTPS，`http://` 必须命中用户在供应商设置里显式添加的主机。
 *
 * 为什么不在平台层做：`res/xml/network_security_config.xml` 是**静态** XML，
 * `cleartextTrafficPermitted` 只能整体开或整体关，没法按「用户配置的主机」动态收紧；
 * 而整体设 false 会连带掐掉自建模型（ollama / llama.cpp / LM Studio 常是 http://192.168.x.x）。
 * 所以平台层继续放行，真正的收紧放在应用层：本文件的 [cleartextGuardInterceptor]。
 *
 * 与 [ssrfGuardInterceptor]（拦本机/内网）互补：那个回答「能不能访问这个地址」，
 * 这个回答「这个地址能不能走明文」。两者都用 network interceptor，理由相同——
 * 重定向由 OkHttp 内部跟随，application interceptor 只看得到最初那一次请求，
 * 一个 https → http 的 302 就能绕过入口处的检查。
 *
 * 判定是纯函数，单测见 `CleartextGuardTest`。
 */

/** 明文被拒绝时的统一文案（中文，直接给模型/用户看，带上具体主机便于自查）。 */
fun cleartextBlockedMessage(host: String): String =
    "明文 HTTP 已被禁用：主机 $host 未在允许列表。请在供应商设置里添加该主机，或改用 HTTPS。"

/**
 * 该 URL 是否允许发出。
 *
 * - `https` 一律允许；
 * - `http` 只有主机**精确等于**白名单里某一项才允许（忽略大小写、忽略端口）；
 * - 其它协议 / 解析不了的 URL 一律拒绝（fail closed）。
 *
 * 「精确等于」是有意的：`a.example.com` 不会因为白名单里有 `example.com` 而放行，
 * 反过来也一样。要放行子域名就显式写上子域名。
 */
fun isCleartextAllowed(url: String, allowedHosts: Collection<String>): Boolean {
    // 用 OkHttp 的 HttpUrl 而不是 java.net.URI：真正发请求的是 OkHttp，
    // 两边口径一致才不会出现「守卫说允许、建连时解析出别的主机」。
    val parsed = url.trim().toHttpUrlOrNull() ?: return false
    return when (parsed.scheme.lowercase()) {
        "https" -> true
        "http" -> {
            val host = parsed.host.lowercase()
            allowedHosts.any { normalizeHostEntry(it) == host }
        }
        else -> false
    }
}

/**
 * 网络拦截器：对**每一跳**请求（含 3xx 重定向的后续请求）重新判定。
 *
 * [allowedHosts] 用函数回调而不是快照值：用户在设置里加完主机后，下一次请求就该放行，
 * 不必等工具/客户端重建。
 */
fun cleartextGuardInterceptor(allowedHosts: () -> Collection<String>): Interceptor =
    Interceptor { chain ->
        val request = chain.request()
        if (!isCleartextAllowed(request.url.toString(), allowedHosts())) {
            throw IOException(cleartextBlockedMessage(request.url.host))
        }
        chain.proceed(request)
    }

/**
 * 当前生效的明文允许主机：当前供应商在设置里配置的那份列表。
 *
 * 拦截器是同步的、不能挂起，而三个 OkHttp 客户端的构造点（ServiceLocator / PluginLoader）
 * 拿不到可注入的设置来源，所以统一读 [SettingsStore] 维护的进程内快照
 * （DataStore 仍是唯一真相，快照只是它的投影，见 `SettingsStore.cleartextHostsSnapshot`）。
 */
fun currentCleartextHosts(): Collection<String> = SettingsStore.cleartextHostsSnapshot()

/**
 * 白名单条目的宽容归一化：允许用户直接粘 `http://192.168.1.10:11434/v1` 这种整串。
 * 去协议、去路径、去端口、转小写；`[::1]:8080` 取方括号里的地址。
 */
internal fun normalizeHostEntry(entry: String): String {
    var text = entry.trim().lowercase()
    if (text.isEmpty()) return ""
    val schemeIndex = text.indexOf("://")
    if (schemeIndex >= 0) text = text.substring(schemeIndex + 3)
    val pathIndex = text.indexOfAny(charArrayOf('/', '?', '#'))
    if (pathIndex >= 0) text = text.substring(0, pathIndex)
    if (text.startsWith("[")) {
        val end = text.indexOf(']')
        if (end > 0) return text.substring(1, end)
    }
    // 只在「恰好一个冒号」时把后面当端口切掉；裸 IPv6（::1）有多个冒号，原样保留。
    val colon = text.lastIndexOf(':')
    if (colon > 0 && text.indexOf(':') == colon) text = text.substring(0, colon)
    return text
}
