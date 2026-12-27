package com.mobileagent.browser

import com.mobileagent.util.WireJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 内置授权浏览器（[PluginAuthBrowserActivity]）与插件之间的登录结果暂存区。
 *
 * 通用契约，宿主不认识任何具体插件：
 * - 网页用 `window.<别名>.postMessage(json)` 回传结果，授权浏览器解析后调 [put]；
 * - 插件随后用 `host.authResultRead(authUrl, aliasesJson)` 轮询，走 [take]。
 *
 * 隔离：key 是 `"<host>|<state>"`，take 时要求命中条目的 bridge 出现在插件声明的别名数组里，
 * 且兜底命中还要求条目 host 为通配或与请求 host 相同，因此 A 插件读不到 B 插件的授权结果。
 *
 * 刻意不依赖 AppLog / Context：本 object 可能在 Activity 冷启动的极早期被初始化。
 */
object AuthBridgeResults {

    /** 最多记住 8 条，超限淘汰最旧。 */
    private const val MAX_ENTRIES = 8

    /** 结果只在 10 分钟内有效。 */
    private const val TTL_MS = 10 * 60 * 1000L

    /** 页面回传里没带 host 时的通配前缀（见 [put]）。 */
    private const val WILDCARD_HOST = ""

    private const val RAW_MAX_CHARS = 4096

    /** 桥别名合法性正则，见 [isValidBridgeName]。 */
    private val BRIDGE_NAME_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")

    private const val PENDING = "{\"status\":\"pending\",\"bridge\":\"\",\"payload\":{},\"ageMs\":0}"

    private class Entry(val bridge: String, val payloadJson: String, val atMs: Long)

    /** LinkedHashMap + 每次 put 先 remove 再 put，天然按写入顺序淘汰最旧。 */
    private val store = LinkedHashMap<String, Entry>()
    private val lock = Any()
    private val json = WireJson.tolerant

    /**
     * 浏览器桥回传时写入。[bridge] 是插件声明的桥别名，[state] 是页面回传的 state，
     * [payloadJson] 是原始 JSON 串。
     *
     * key 需要 host，而桥回调只拿得到别名与 state，所以 host 从 payload 的可选 `host`
     * 字段取；页面没给 host 时退化为 `"|<state>"`，[take] 会做一次通配命中。
     */
    fun put(bridge: String, state: String, payloadJson: String, verifiedHost: String? = null) {
        runCatching {
            val raw = payloadJson.ifBlank { "{}" }
            val resolvedState = state.trim().ifEmpty { stringField(raw, "state") }
            if (resolvedState.isEmpty()) return
            val host = if (verifiedHost != null) {
                verifiedHost.trim().lowercase().ifEmpty { return }
            } else {
                stringField(raw, "host").lowercase()
            }
            val entry = Entry(bridge.trim(), raw, System.currentTimeMillis())
            synchronized(lock) {
                val key = "$host|$resolvedState"
                store.remove(key)
                store[key] = entry
                while (store.size > MAX_ENTRIES) {
                    val oldest = store.keys.firstOrNull() ?: break
                    store.remove(oldest)
                }
            }
        }
    }

    /**
     * 插件读取结果。[authUrl] 是开始授权时的地址（含 state 查询参数），
     * [aliasesJson] 是插件声明的桥别名 JSON 数组串（如 `["Foo"]`）。
     *
     * 返回 `{"status":"pending|ok|failed","bridge":"...","payload":{...},"ageMs":n}`；
     * 任何异常都退化为 pending，不向 JS 抛。
     */
    fun take(authUrl: String, aliasesJson: String): String {
        val aliases = parseAliases(aliasesJson)
        if (aliases.isEmpty()) return PENDING
        return runCatching {
            val uri = java.net.URI(authUrl)
            val host = (uri.host ?: "").lowercase()
            val state = runCatching { queryParam(uri.rawQuery, "state") }.getOrNull().orEmpty().trim()
            if (state.isEmpty()) return@runCatching PENDING
            synchronized(lock) {
                val now = System.currentTimeMillis()
                purgeExpiredLocked(now)
                val exactKey = "$host|$state"
                val wildcardKey = "$WILDCARD_HOST|$state"
                val hitKey = when {
                    store.containsKey(exactKey) -> exactKey
                    store.containsKey(wildcardKey) -> wildcardKey
                    // 兜底：写入方（授权浏览器）可能把 host 记成了别的值，此时仍允许按 state 命中，
                    // 但必须同时校验 host——条目的 host 部分要么是通配（空串），要么与本次请求的
                    // host 相同。只比 state 不够：两个插件若声明同名别名且 state 撞上，就能互读结果。
                    else -> store.entries.lastOrNull { entry ->
                        val sep = entry.key.lastIndexOf('|')
                        if (sep < 0) {
                            false
                        } else {
                            val entryHost = entry.key.substring(0, sep)
                            val entryState = entry.key.substring(sep + 1)
                            entryState == state && (entryHost.isEmpty() || entryHost == host)
                        }
                    }?.key
                } ?: return@runCatching PENDING
                val entry = store[hitKey] ?: return@runCatching PENDING
                // 跨插件隔离：只有声明了该别名的插件才能取走结果。
                if (entry.bridge !in aliases) return@runCatching PENDING
                store.remove(hitKey)
                render(entry, now)
            }
        }.getOrElse { PENDING }
    }

    fun clear() {
        runCatching { synchronized(lock) { store.clear() } }
    }

    private fun render(entry: Entry, now: Long): String {
        val parsed = runCatching { json.parseToJsonElement(entry.payloadJson) }.getOrNull() as? JsonObject
        val parsedType = (parsed?.get("type") as? JsonPrimitive)?.contentOrNull
        val status = when {
            parsed == null -> "ok"
            parsedType.equals("failed", ignoreCase = true) -> "failed"
            else -> "ok"
        }
        return buildJsonObject {
            put("status", status)
            put("bridge", entry.bridge)
            if (parsed != null) {
                put("payload", parsed)
            } else {
                // 解析失败也要让插件拿到东西：空对象 + 原始串，status 仍为 ok。
                put("payload", buildJsonObject {})
                put("raw", entry.payloadJson.take(RAW_MAX_CHARS))
            }
            put("ageMs", (now - entry.atMs).coerceAtLeast(0L))
        }.toString()
    }

    private fun purgeExpiredLocked(now: Long) {
        val it = store.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.atMs > TTL_MS) it.remove()
        }
    }

    /**
     * 宿主侧桥别名合法性的唯一实现，供授权浏览器与插件桥校验共用（不要再各写一份正则）。
     *
     * 规则：首字符必须是字母或下划线，其后只允许字母、数字、下划线，总长 1~64。
     * 用 [Regex.matches] 做全串匹配，避免 `find` 式的部分命中放过非法名。
     */
    fun isValidBridgeName(name: String): Boolean = BRIDGE_NAME_REGEX.matches(name)

    /**
     * 判定桥回传的来源是否可信：来源 host 必须等于授权页 host，或是它的子域。
     *
     * 放在这里而不是留在 Activity 内部，是为了让这条安全判定能被纯 JVM 单测覆盖
     * （Activity 需要真机 WebView，主机侧跑不了）。[expectedHost] 是开始授权时的页面 host。
     */
    fun isBridgeSourceAllowed(expectedHost: String?, sourceHost: String?): Boolean {
        if (sourceHost.isNullOrBlank()) return false
        val expected = expectedHost?.trim()?.lowercase().orEmpty()
        if (expected.isEmpty()) return false
        val actual = sourceHost.trim().lowercase()
        return actual == expected || actual.endsWith(".$expected")
    }

    private fun parseAliases(aliasesJson: String): Set<String> {
        val raw = aliasesJson.trim()
        if (raw.isEmpty()) return emptySet()
        val array = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return emptySet()
        return array.mapNotNullTo(LinkedHashSet()) { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    private fun stringField(payloadJson: String, name: String): String {
        val obj = runCatching { json.parseToJsonElement(payloadJson) }.getOrNull() as? JsonObject ?: return ""
        return (obj[name] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    }

    /**
     * 从查询串里取第一个同名参数值（纯 JVM，不依赖 android.net.Uri，便于单测）。
     * 未命中返回 null；值做一次 `%XX` 解码。
     */
    private fun queryParam(rawQuery: String?, name: String): String? {
        val query = rawQuery.orEmpty()
        if (query.isEmpty() || name.isEmpty()) return null
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq < 0) pair else pair.substring(0, eq)
            if (!key.equals(name, ignoreCase = true)) continue
            val value = if (eq < 0) "" else pair.substring(eq + 1)
            return runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
        }
        return null
    }
}
