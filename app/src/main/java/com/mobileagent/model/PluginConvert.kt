package com.mobileagent.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import com.mobileagent.util.WireJson
import com.mobileagent.util.asTextOrNull

private val convertJson = WireJson.tolerant

/**
 * 尽量把外部 .toolpkg / 脚本包（文本文件映射）转成我们的声明式插件清单。
 *
 * 说明：JS 插件的执行逻辑（宿主 API 调用）无法转换；这里只提取工具元数据，
 * 能识别出静态 http 地址的生成可用 http 工具，其余生成占位工具（url 为空，描述前缀 [需补实现]）。
 */
fun convertExternalToolPkg(files: Map<String, String>): PluginManifest? {
    val manifestText = files.entries
        .firstOrNull { it.key.substringAfterLast('/') == "manifest.json" }
        ?.value
        ?: return null
    val manifestObj = runCatching { convertJson.parseToJsonElement(manifestText).jsonObject }.getOrNull()
        ?: return null

    fun field(vararg keys: String): String {
        keys.forEach { key ->
            manifestObj[key].asTextOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return ""
    }

    val id = field("id", "toolpkg_id", "package_id", "subpackage_id")
    val name = field("name", "display_name", "displayName", "title")
    if (id.isBlank() && name.isBlank()) return null

    val scripts = files.filterKeys { it.endsWith(".js") || it.endsWith(".ts") }.values
    val tools = scripts.flatMap { extractToolsFromScript(it) }.distinctBy { it.name }

    return PluginManifest(
        id = (id.ifBlank { name }).lowercase().replace(Regex("[^a-z0-9_-]"), "-"),
        name = name.ifBlank { id },
        version = field("version").ifBlank { "1.0" },
        description = field("description", "summary"),
        kind = PLUGIN_DECLARATIVE,
        tools = tools
    )
}

/**
 * 工具参数 schema 归一化。OpenAI 兼容接口要求 function.parameters 必须是 `type: "object"` 的 JSON Schema，
 * 而插件经常省略 parameters 或写字面 null，直接发出去会让整条请求 400（"got 'type: null'"）。
 */
fun normalizeToolSchema(raw: JsonObject?): JsonObject {
    val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
    out["type"] = kotlinx.serialization.json.JsonPrimitive("object")
    out["properties"] = (raw?.get("properties") as? JsonObject) ?: JsonObject(emptyMap())
    raw?.get("required")?.let { if (it is kotlinx.serialization.json.JsonArray) out["required"] = it }
    raw?.forEach { (key, value) -> if (key !in out) out[key] = value }
    return JsonObject(out)
}

/** 从脚本里提取 `tools: [...]` 中的工具声明（尽力而为）。 */private fun extractToolsFromScript(script: String): List<PluginToolSpec> {
    val result = mutableListOf<PluginToolSpec>()
    val url = Regex("https?://[^\\s'\"`)]+").find(script)?.value

    Regex("tools\\s*:\\s*\\[").findAll(script).forEach { match ->
        val openIndex = script.indexOf('[', match.range.first)
        val arrayText = matchBracket(script, openIndex, '[', ']') ?: return@forEach
        topLevelObjects(arrayText).forEach { obj ->
            val toolName = stringField(obj, "name") ?: return@forEach
            val description = stringField(obj, "description").orEmpty()
            val parameters = objectField(obj, "parameters")
                ?: objectField(obj, "inputSchema")
                ?: "{\"type\":\"object\",\"properties\":{}}"
            result += PluginToolSpec(
                name = toolName,
                description = if (url == null) "[需补实现] $description".trim() else description,
                kind = "http",
                method = "GET",
                url = url.orEmpty(),
                parametersJson = normalizeToolSchema(
                    runCatching { convertJson.parseToJsonElement(parameters).jsonObject }.getOrNull()
                ).toString()
            )
        }
    }
    return result
}

/** 索引 [index] 前方连续反斜杠为奇数时才表示该字符被转义。 */
private fun isEscapedAt(text: String, index: Int): Boolean {
    var backslashes = 0
    var p = index - 1
    while (p >= 0 && text[p] == '\\') {
        backslashes++
        p--
    }
    return backslashes % 2 == 1
}

/** 取从 openIndex 处开括号起、匹配到闭括号的子串（含括号）。 */
private fun matchBracket(text: String, openIndex: Int, open: Char, close: Char): String? {
    if (openIndex !in text.indices || text[openIndex] != open) return null
    var depth = 0
    var inString: Char? = null
    for (i in openIndex until text.length) {
        val c = text[i]
        if (inString != null) {
            if (c == inString && !isEscapedAt(text, i)) inString = null
            continue
        }
        when (c) {
            '\'', '"', '`' -> inString = c
            open -> depth++
            close -> {
                depth--
                if (depth == 0) return text.substring(openIndex, i + 1)
            }
        }
    }
    return null
}

/** 把形如 `[{...},{...}]` 的数组文本按顶层对象切分。 */
private fun topLevelObjects(arrayText: String): List<String> {
    val body = arrayText.removePrefix("[").removeSuffix("]")
    val objects = mutableListOf<String>()
    var depth = 0
    var start = -1
    var inString: Char? = null
    body.forEachIndexed { index, c ->
        if (inString != null) {
            if (c == inString && !isEscapedAt(body, index)) inString = null
            return@forEachIndexed
        }
        when (c) {
            '\'', '"', '`' -> {
                inString = c
                if (depth == 1 && start < 0) start = index
            }

            '{' -> {
                if (depth == 0) start = index
                depth++
            }

            '}' -> {
                depth--
                if (depth == 0 && start >= 0) {
                    objects += body.substring(start, index + 1)
                    start = -1
                }
            }
        }
    }
    return objects
}

private fun stringField(obj: String, key: String): String? =
    Regex("$key\\s*:\\s*['\"]([^'\"]*)['\"]").find(obj)?.groupValues?.get(1)

private fun objectField(obj: String, key: String): String? {
    val match = Regex("$key\\s*:\\s*\\{").find(obj) ?: return null
    val openIndex = obj.indexOf('{', match.range.first)
    return matchBracket(obj, openIndex, '{', '}')
}

/** 包内的 SKILL.md 正文（若有）。 */
fun extractedSkill(files: Map<String, String>): String? =
    files.entries
        .firstOrNull { it.key.substringAfterLast('/').equals("SKILL.md", ignoreCase = true) }
        ?.value

/** 包内是否含 MCP 配置（粗判）。 */
fun hasMcpConfig(files: Map<String, String>): Boolean =
    files.any { (key, value) -> key.contains("mcp", ignoreCase = true) || value.contains("mcpServers") }
