package com.mobileagent.browser

import com.mobileagent.util.WireJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 一次写动作的结果（1.21.25）。
 *
 * 刻意把「为什么没成」单独放 code：遮挡、视口外、不可见、禁用、值没落地，
 * 这几种失败对模型来说要用不同的下一步（滚动 / 重新取快照 / 换别的元素 / 直接报错），
 * 只回一句「失败」等于让它盲猜。
 */
internal data class BrowserActOutcome(
    val ok: Boolean,
    val code: String,
    val message: String,
    val target: String = "",
    val blocker: String = "",
    val value: String = "",
    val href: String = "",
    val submitted: Boolean = false,
    val navigated: Boolean = false,
    val valueMatches: Boolean = true,
) {
    /** 给模型看的一行摘要。 */
    private fun sanitizeField(raw: String): String =
        raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')

    fun summary(): String {
        val head = if (ok) "成功" else "失败"
        val sb = StringBuilder()
        sb.append(head).append("：").append(sanitizeField(message))
        if (target.isNotEmpty()) sb.append(" | 目标: ").append(sanitizeField(target))
        if (blocker.isNotEmpty()) sb.append(" | 遮挡者: ").append(sanitizeField(blocker))
        if (value.isNotEmpty()) sb.append(" | 值: \"").append(sanitizeField(value).replace("\"", "\\\"")).append('"')
        if (href.isNotEmpty()) sb.append(" | 链接: ").append(sanitizeField(href))
        if (submitted) sb.append(" | 已提交表单")
        if (navigated) sb.append(" | 触发了页面跳转")
        if (!valueMatches) sb.append(" | 读回值与输入不一致")
        sb.append(" | code=").append(sanitizeField(code))
        return sb.toString()
    }
}

/**
 * browser_act 脚本返回值的解析（纯 JVM，无 Android 依赖，便于单测）。
 */
internal object BrowserActParser {

    private val json = WireJson.tolerant

    /** 解析脚本返回的 JSON 对象；解析不出来时返回 failure 结果而不是抛。 */
    fun parse(raw: String?): BrowserActOutcome {
        val obj = objectOf(raw)
            ?: return BrowserActOutcome(
                ok = false,
                code = "unparsable",
                message = "页面没有返回可解析的结果（可能刚跳转或脚本被拦截）"
            )
        val ok = obj.bool("ok") ?: false
        return BrowserActOutcome(
            ok = ok,
            code = obj.str("code").ifEmpty { if (ok) "ok" else "failed" },
            message = obj.str("message").ifEmpty { if (ok) "已完成" else "未完成" },
            target = obj.str("target"),
            blocker = obj.str("blocker"),
            value = obj.str("value"),
            href = obj.str("href"),
            submitted = obj.bool("submitted") ?: false,
            navigated = obj.bool("navigated") ?: false,
            valueMatches = obj.bool("valueMatches") ?: true,
        )
    }

    /** 把脚本返回的裸串解成 JsonObject（失败返回 null）。 */
    fun objectOf(raw: String?): JsonObject? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "null" || text == "undefined") return null
        return runCatching {
            json.parseToJsonElement(text).jsonObject
        }.getOrNull()
    }

    private fun JsonObject.str(key: String): String =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull.orEmpty() }.getOrDefault("")

    private fun JsonObject.bool(key: String): Boolean? =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull()
}
