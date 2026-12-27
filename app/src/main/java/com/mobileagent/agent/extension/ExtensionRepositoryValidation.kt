package com.mobileagent.agent.extension

import com.mobileagent.agent.plugin.PluginIntegrity
import com.mobileagent.model.PluginToolSpec
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.sanitizeSkillDirName
import com.mobileagent.agent.tools.SettingsMasking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** 判断某个技能资源目录名是否仍被列表中其他技能共享。 */
internal fun isSkillDirShared(remaining: List<SkillConfig>, dirName: String): Boolean =
    remaining.any { it.effectiveResourceDirName() == dirName }

/** 插件包内不允许在详情页只读预览的敏感/内部文件。 */
internal fun isPluginSensitiveFile(relativePath: String): Boolean {
    val fileName = relativePath.substringAfterLast('/')
    return fileName == "kv.secure" || fileName.endsWith(PluginIntegrity.PLUGIN_DEX_RECORD_SUFFIX)
}

/** 明显为二进制的文件扩展名：在插件详情页直接标为不可文本预览，避免误标为敏感凭证。 */
internal fun isBinaryPluginFile(relativePath: String): Boolean {
    val ext = relativePath.substringAfterLast('.', missingDelimiterValue = "").lowercase()
    return ext in setOf("dex", "jar", "apk", "so", "zip", "png", "jpg", "jpeg", "webp", "gif", "ico", "pdf", "bin")
}

private val ALLOWED_DECLARATIVE_METHODS = setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD")
private val SENSITIVE_QUERY_LITERAL_REGEX =
    Regex("(?i)(?:^|[?&])(api[_-]?key|access[_-]?key|access[_-]?token|refresh[_-]?token|token|secret|password|client[_-]?secret)=([^&#]+)")

/** 校验声明式插件的 HTTP 工具列表：名称非空/不重名、HTTP 方法合法、参数 Schema 为合法 JSON 对象。 */
internal fun validateDeclarativeTools(tools: List<PluginToolSpec>): String? {
    val seen = HashSet<String>()
    for (spec in tools) {
        val toolName = spec.name.trim()
        if (toolName.isEmpty()) return "存在未命名的 HTTP 工具"
        if (!seen.add(toolName)) return "HTTP 工具名重复：$toolName"
        val method = spec.method.trim().uppercase().ifEmpty { "GET" }
        if (method !in ALLOWED_DECLARATIVE_METHODS) return "工具「$toolName」的 HTTP 方法不受支持：$method"
        val rawUrl = spec.url.trim()
        if (rawUrl.isNotEmpty() && !rawUrl.startsWith("http://", ignoreCase = true) && !rawUrl.startsWith("https://", ignoreCase = true) && !rawUrl.startsWith("{{")) {
            return "工具「$toolName」的 URL 协议不受支持，仅允许 http/https"
        }
        val queryIdx = rawUrl.indexOf('?')
        if (queryIdx >= 0) {
            val query = rawUrl.substring(queryIdx)
            val hasLiteralSecret = SENSITIVE_QUERY_LITERAL_REGEX.findAll(query).any { match ->
                val v = match.groupValues[2].trim()
                v.isNotEmpty() && !(v.startsWith("{{") && v.endsWith("}}"))
            }
            if (hasLiteralSecret) {
                return "工具「$toolName」的 URL 查询参数包含硬编码敏感凭据，请改用占位模板或安全凭证存储"
            }
        }
        if (spec.headers.isNotBlank() && SettingsMasking.hasSensitiveHeader(spec.headers)) {
            return "工具「$toolName」的固定请求头包含敏感鉴权字段，请改用安全凭证存储"
        }
        if (spec.parametersJson.isNotBlank()) {
            val valid = runCatching {
                Json.parseToJsonElement(spec.parametersJson) is JsonObject
            }.getOrDefault(false)
            if (!valid) return "工具「$toolName」的参数 JSON Schema 格式非法"
        }
    }
    return null
}

/** 为技能分配不与其他技能碰撞的资源目录名（避免不同技能消毒后共用同一磁盘目录导致互删脚本）。 */
internal fun allocateUniqueSkillDirName(
    others: List<SkillConfig>,
    preferredName: String,
    skillId: String
): String {
    val base = sanitizeSkillDirName(preferredName)
    if (!isSkillDirShared(others, base)) return base
    val suffix = skillId.replace(SKILL_ID_NON_ALNUM_REGEX, "").take(8).ifEmpty { "copy" }
    val withId = "${base}_$suffix"
    if (!isSkillDirShared(others, withId)) return withId
    var n = 2
    while (isSkillDirShared(others, "${withId}_$n")) n++
    return "${withId}_$n"
}

private val SKILL_ID_NON_ALNUM_REGEX = Regex("[^A-Za-z0-9]")
