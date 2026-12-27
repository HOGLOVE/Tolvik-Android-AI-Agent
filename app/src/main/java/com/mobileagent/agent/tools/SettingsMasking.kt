package com.mobileagent.agent.tools

/**
 * 设置读取的脱敏工具（纯函数，便于 JVM 单测）。
 *
 * 与写入路径分开：[SettingsTool] 的 `currentValues()` 保留原文供回滚，
 * 展示层一律经这里处理，避免「读一遍设置就把所有 Key 送进对话历史」。
 */
internal object SettingsMasking {

    private val SENSITIVE_HEADER_REGEX = Regex("(?i)(authorization|api[-_]?key|access[-_]?key|session[-_]?id|signature|private[-_]?key|password|passphrase|credential|token|secret|cookie)")

    /** 只留头 4 位与尾 4 位；过短的直接全掩。 */
    fun secret(raw: String): String =
        if (raw.length <= 8) "****" else raw.take(4) + "****" + raw.takeLast(4)

    /** 检测请求头文本中是否包含任意敏感鉴权头名（兼容多行 Key: Value 与 JSON 对象格式）。 */
    fun hasSensitiveHeader(text: String): Boolean {
        if (text.isBlank()) return false
        val trimmed = text.trim()
        if (trimmed.startsWith("{")) {
            val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(trimmed) as? kotlinx.serialization.json.JsonObject }.getOrNull()
            if (obj != null) {
                return obj.keys.any { SENSITIVE_HEADER_REGEX.containsMatchIn(it) }
            }
        }
        return text.lineSequence().any { line ->
            val idx = line.indexOf(':')
            idx > 0 && SENSITIVE_HEADER_REGEX.containsMatchIn(line.substring(0, idx))
        }
    }

    /** 请求头里可能自带 `Authorization: Bearer …` / `X-Api-Key: …`（或单行 JSON 对象），逐键打掉敏感值。 */
    fun headers(text: String): String {
        if (text.isBlank()) return text
        val trimmed = text.trim()
        if (trimmed.startsWith("{")) {
            val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(trimmed) as? kotlinx.serialization.json.JsonObject }.getOrNull()
            if (obj != null) {
                val masked = kotlinx.serialization.json.buildJsonObject {
                    obj.forEach { (k, v) ->
                        if (SENSITIVE_HEADER_REGEX.containsMatchIn(k)) {
                            put(k, kotlinx.serialization.json.JsonPrimitive("****"))
                        } else {
                            put(k, v)
                        }
                    }
                }
                return masked.toString()
            }
        }
        return text.lineSequence().joinToString("\n") { line ->
            val idx = line.indexOf(':')
            if (idx > 0 && SENSITIVE_HEADER_REGEX.containsMatchIn(line.substring(0, idx))) {
                line.substring(0, idx + 1) + " ****"
            } else {
                line
            }
        }
    }

    /** 供应商配置只报数量与 id：其中 apiKey 在 settings flow 里已是解密后的明文。 */
    fun providerSummary(providerIds: List<String>): String =
        if (providerIds.isEmpty()) {
            "(无)"
        } else {
            "（共 ${providerIds.size} 个：${providerIds.joinToString("、")}；含密钥，不展开）"
        }
}
