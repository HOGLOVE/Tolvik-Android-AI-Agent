package com.mobileagent.model

import kotlinx.serialization.Serializable

const val TRANSPORT_HTTP = "http"
const val TRANSPORT_STDIO = "stdio"

/** MCP 服务暴露的一个工具（tools/list 的缓存）。 */
@Serializable
data class McpToolDef(
    val name: String,
    val description: String = "",
    /** 完整 JSON Schema 字符串（MCP inputSchema）。 */
    val inputSchemaJson: String = "{}"
)

/** 一个 MCP 服务配置；tools 为上次刷新缓存的工具清单。 */
@Serializable
data class McpServerConfig(
    val id: String,
    val name: String,
    val transport: String = TRANSPORT_HTTP,
    val url: String = "",
    val command: String = "",
    /** 自定义请求头，多行 `Key: Value`（HTTP）。 */
    val headers: String = "",
    val enabled: Boolean = true,
    val tools: List<McpToolDef> = emptyList()
)

/**
 * 技能来源：
 * - [LOCAL]：用户在设置页或对话中创建的本地技能，可自由编辑与删除；
 * - [IMPORTED]：从 `.md` / 目录 / `.zip` 导入的技能，可编辑与删除；
 * - [BUNDLED]：宿主内置技能（预留只读层，仅支持复制为本地副本再编辑）；
 * - [PLUGIN]：由插件分发的技能（预留只读层，仅支持复制为本地副本再编辑）。
 */
@Serializable
enum class SkillOrigin {
    LOCAL,
    IMPORTED,
    BUNDLED,
    PLUGIN
}

/**
 * 一个技能包（SKILL.md：名称/描述/正文）。
 *
 * [resources] 是随技能一起导入或在线编辑的脚本/配置（见 [SkillResource]）。默认空列表，
 * 因此旧版持久化的技能 JSON（没有该字段）仍能正常反序列化，不需要迁移。
 *
 * [paths] 是路径触发规则（1.23.107）：技能在 frontmatter 里声明 `paths:` 后，
 * 只要文件类工具触碰了匹配的路径，该技能的正文就会被自动注入到那次工具结果里
 * （实现见 `PathRuleDecorator`）。默认空列表 = 不参与路径触发，旧技能行为不变。
 *
 * [origin]、[sourceLabel]、[resourceDirName] 均为带默认值的扩展字段，向后兼容旧版 JSON：
 * - [resourceDirName] 显式锁定附属资源在 `filesDir/skills/` 下的目录名，
 *   避免用户在 UI 重命名技能后与磁盘目录失联。
 */
@Serializable
data class SkillConfig(
    val id: String,
    val name: String,
    val description: String = "",
    val content: String = "",
    val enabled: Boolean = true,
    val resources: List<SkillResource> = emptyList(),
    val paths: List<String> = emptyList(),
    val origin: SkillOrigin = SkillOrigin.LOCAL,
    val sourceLabel: String = "",
    val resourceDirName: String = ""
) {
    /** 内置/插件分发层为只读，防止直接改写导致升级漂移；需通过「复制为本地副本」编辑。 */
    val isReadOnlyOrigin: Boolean
        get() = origin == SkillOrigin.BUNDLED || origin == SkillOrigin.PLUGIN

    /** 附属资源在 `filesDir/skills/` 下的实际目录名（旧数据无该字段时回退到消毒后的名称）。 */
    fun effectiveResourceDirName(): String =
        resourceDirName.ifBlank { sanitizeSkillDirName(name) }
}

/** 解析 SKILL.md：读取 frontmatter 的 name/description，返回 (名称, 描述, 正文)。 */
fun parseSkillMarkdown(raw: String): Triple<String, String, String> {
    val text = raw.replace("\r\n", "\n")
    val fallbackName = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    if (!text.startsWith("---")) {
        return Triple(fallbackName.ifBlank { "未命名技能" }, "", text.trim())
    }
    val end = text.indexOf("\n---", startIndex = 3)
    if (end < 0) return Triple(fallbackName.ifBlank { "未命名技能" }, "", text.trim())

    val front = text.substring(3, end).trim()
    val body = text.substring(end + 4).trim()
    var name = ""
    var description = ""
    front.lineSequence().forEach { line ->
        val index = line.indexOf(':')
        if (index <= 0) return@forEach
        val key = line.substring(0, index).trim().lowercase()
        val value = line.substring(index + 1).trim().trim('"', '\'')
        when (key) {
            "name" -> name = value
            "description" -> description = value
        }
    }
    return Triple(name.ifBlank { fallbackName }.ifBlank { "未命名技能" }, description, body)
}

/**
 * 解析 SKILL.md frontmatter 里的 `paths:`（1.23.107）。
 *
 * 单独一个函数而不是给 [parseSkillMarkdown] 加返回值：那个 Triple 有既有调用点，
 * 改签名会波及全部调用方，而路径规则只有技能加载这一处需要。
 *
 * 支持两种写法，与常见 SKILL.md 习惯一致：
 *
 * 1. 行内逗号分隔（用尖括号表示通配符，避免注释里出现连续的星号斜杠）：
 *    `paths: src/⟨双星⟩/⟨星⟩.kt, migrations/⟨双星⟩`
 * 2. 块状列表：`paths:` 独占一行，后续每行以 `- ` 开头写一条模式。
 *
 * 容错取舍：解析不出就返回空列表（= 该技能不参与路径触发），不抛错。
 * 技能是用户手写的，一条写歪的 paths 不该让整个技能导入失败。
 */
fun parseSkillPaths(raw: String): List<String> {
    val text = raw.replace("\r\n", "\n")
    if (!text.startsWith("---")) return emptyList()
    val end = text.indexOf("\n---", startIndex = 3)
    if (end < 0) return emptyList()
    val lines = text.substring(3, end).trim().lines()

    val result = ArrayList<String>()
    var inBlockList = false
    lines.forEach { line ->
        val trimmed = line.trim()
        if (inBlockList) {
            // 块状列表项：`- pattern`。遇到不再以 `-` 开头的行就退出块模式，
            // 交给下面的通用逻辑继续解析（可能紧接着另一个 key）。
            if (trimmed.startsWith("-")) {
                val item = trimmed.removePrefix("-").trim().trim('"', '\'')
                if (item.isNotBlank()) result += item
                return@forEach
            }
            inBlockList = false
        }
        val index = line.indexOf(':')
        if (index <= 0) return@forEach
        val key = line.substring(0, index).trim().lowercase()
        if (key != "paths") return@forEach
        val inline = line.substring(index + 1).trim()
        if (inline.isBlank()) {
            // `paths:` 后面没内容 → 期待下一行开始的块状列表
            inBlockList = true
        } else {
            // 行内写法：逗号分隔，允许被方括号包起来（`[a, b]`）
            inline.trim('[', ']')
                .split(',')
                .map { it.trim().trim('"', '\'') }
                .filter { it.isNotBlank() }
                .forEach { result += it }
        }
    }
    return result.distinct()
}
