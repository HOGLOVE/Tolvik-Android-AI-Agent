package com.mobileagent.browser

import kotlinx.serialization.json.JsonPrimitive
import com.mobileagent.util.WireJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 语义树 → 紧凑 YAML（1.21.24）。
 *
 * 为什么不直接把 JS 的 JSON 丢给模型：那份 JSON 里每个元素都重复 `role`/`tag` 键，
 * 140 个元素的页面能吃掉 20k+ token；YAML 列表能省掉一半键名，且模型读 YAML 更稳。
 *
 * 纯 JVM 可测：不碰 Android 类，单测直接喂 JSON 串（见 BrowserSnapshotTest）。
 */
internal object BrowserSnapshot {

    /** 单次快照的字符预算。超了按元素粒度硬截断，而不是把某一行劈成两半。 */
    const val DEFAULT_BUDGET: Int = 12_000

    private val json = WireJson.tolerant

    /**
     * 渲染快照。
     *
     * @param payload `BrowserScripts.SNAPSHOT` 的返回值（已从 JSON 字符串字面量解出来）
     * @param fallbackUrl JS 里拿不到 location 时用引擎记录的地址兜底
     */
    fun render(
        payload: String,
        fallbackUrl: String = "",
        fallbackTitle: String = "",
        maxChars: Int = DEFAULT_BUDGET,
        activeTabId: Int = 0,
        tabs: List<TabInfo> = emptyList()
    ): String {
        val root = parse(payload)
            ?: return buildString {
                appendLine("page: ")
                appendLine("  url: ${quote(fallbackUrl)}")
                appendLine("  title: ${quote(fallbackTitle)}")
                append("elements: []（页面解析失败：快照脚本没有返回可解析的 JSON，可能是页面还没渲染完或 JS 被站点 CSP 阻断）")
            }

        val url = root.string("url").ifEmpty { fallbackUrl }
        val title = root.string("title").ifEmpty { fallbackTitle }
        val elements = root["elements"]?.let { runCatching { it.jsonArray }.getOrNull() }.orEmpty()
        val truncated = (root["truncated"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull == "true"

        val tabsBlock = if (tabs.isNotEmpty()) buildString {
            appendLine("tabs: ${tabs.size} 个（* = 当前标签，切标签用 tab_switch）")
            tabs.forEach { tab ->
                val mark = if (tab.active) "*" else "-"
                appendLine("  $mark #${tab.id} ${quote(tab.title.ifEmpty { "(无标题)" })} ${tab.url}")
            }
        } else ""

        val head = buildString {
            appendLine("page:")
            appendLine("  url: ${quote(url)}")
            appendLine("  title: ${quote(title)}")
            appendLine("  elements: ${elements.size}")
            if (truncated) {
                appendLine("  truncated: true（页面可交互元素超过上限，仅列前 ${elements.size} 个）")
            }
        } + tabsBlock

        if (elements.isEmpty()) {
            return head + "elements: []（没有可交互元素：可能是纯静态页、页面还在加载，或内容在 iframe 里）"
        }

        val body = StringBuilder("elements:\n")
        var listed = 0
        for (item in elements) {
            val obj = runCatching { item.jsonObject }.getOrNull() ?: continue
            val line = renderElement(obj)
            if (head.length + body.length + line.length > maxChars) break
            body.append(line)
            listed++
        }
        if (listed < elements.size) {
            body.append("…（已截断：共 ${elements.size} 个元素，只列了前 $listed 个；可用 browser_read 带 maxChars 放宽预算）\n")
        }
        return head + body
    }

    private fun renderElement(obj: JsonObject): String = buildString {
        append("  - ref: ").append(obj.string("ref").ifEmpty { "?" })
        append("\n    role: ").append(obj.string("role").ifEmpty { "unknown" })
        val name = obj.string("name")
        if (name.isNotEmpty()) append("\n    name: ").append(quote(name))
        val value = obj.string("value")
        if (value.isNotEmpty()) append("\n    value: ").append(quote(value))
        val href = obj.string("href")
        if (href.isNotEmpty()) append("\n    href: ").append(quote(href))
        append('\n')
    }

    private fun parse(payload: String): JsonObject? {
        val text = payload.trim()
        if (text.isEmpty() || text == "null") return null
        return runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    private fun JsonObject.string(key: String): String =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    /**
     * YAML 标量引号：名字里常有冒号（"登录: 手机号"）与引号，裸写会让模型把
     * 冒号后面当成新键。统一用双引号包住并转义反斜杠与双引号。
     */
    internal fun quote(value: String): String {
        if (value.isEmpty()) return "\"\""
        val escaped = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", " ")
            .replace("\r", " ")
            .replace("\t", " ")
        return "\"$escaped\""
    }
}
