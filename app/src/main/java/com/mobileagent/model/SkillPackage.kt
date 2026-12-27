package com.mobileagent.model

import kotlinx.serialization.Serializable

/**
 * 技能包里的一个附带资源文件（脚本等）。
 *
 * 为什么要随技能一起存：[SkillConfig.content] 里的正文经常写着 `sh tools/skills/<name>/xxx.sh`
 * 这类命令，但正文本身只是一段文本——脚本不在设备上，模型照着跑必然 `No such file`。
 * 把资源随技能落盘到应用私有目录后，导入时可以改写正文里的相对路径，指引模型去真实位置执行。
 *
 * @param path 包内相对路径（`/` 分隔，不含开头的 `./`）
 * @param content 文本内容（脚本/配置都是文本；二进制资源不随技能导入，见 [SkillPackage]）
 */
@Serializable
data class SkillResource(
    val path: String,
    val content: String
)

/**
 * 解析后的技能包：一个 SKILL.md 加它同目录下的脚本资源。
 *
 * @param skill 技能本体（id 由调用方决定，解析阶段给空串占位）
 * @param resources 同目录下的文本资源，按路径升序（保证同一份包每次导入得到相同顺序）
 */
data class SkillPackage(
    val skill: SkillConfig,
    val resources: List<SkillResource>
)

/** 单个资源文件的上限：脚本/配置都是小文件，超限说明不是资源而是数据，不随技能导入。 */
const val MAX_SKILL_RESOURCE_BYTES = 512 * 1024

/** 一个技能包最多带多少个资源文件。 */
const val MAX_SKILL_RESOURCES = 32

/** 只随技能导入这些扩展名的资源：脚本与纯文本配置。 */
val SKILL_RESOURCE_EXTENSIONS = setOf("sh", "bash", "py", "js", "txt", "json", "md", "yaml", "yml")

/** 从文件名取小写扩展名；没有扩展名返回空串。 */
fun resourceExtension(path: String): String {
    val name = path.substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.length - 1) return ""
    return name.substring(dot + 1).lowercase()
}

/**
 * 判断包内某个条目是否是可随技能导入的资源。
 *
 * 明确排除 SKILL.md 本身：它是技能正文，由 [parseSkillPackage] 单独处理，重复收进资源
 * 会让技能里多出一份自己的副本，而且改正文时两份会不一致。
 */
fun isSkillResource(path: String): Boolean {
    if (path.endsWith("/")) return false
    if (path.substringAfterLast('/').equals("SKILL.md", ignoreCase = true)) return false
    if (path.contains("__MACOSX/")) return false
    return resourceExtension(path) in SKILL_RESOURCE_EXTENSIONS
}

/**
 * 把「一组（相对路径 → 字节）」解析成技能包。
 *
 * 这是三项需求（zip 内 SKILL.md 导入、脚本资源导入、以及单文件导入）共用的核心：
 * 单文件导入只是 entries 只有一个元素、resources 为空的退化情形，不必另写一条解析路径。
 *
 * 查找 SKILL.md 的规则：优先根目录的 `SKILL.md`，否则取**层级最浅**的那个（同层取路径字典序最小），
 * 这样 `myskill/SKILL.md` 这种「一个目录包一层」的常见打包方式也能直接用；
 * 一旦选中，资源只收**它同目录下**的文件，避免把包内其它技能的脚本混进来。
 *
 * @param entries 包内全部条目（目录条目应已剔除），键为 `/` 分隔的相对路径
 * @return 解析结果；找不到 SKILL.md、正文为空、资源超限时返回 null
 */
fun parseSkillPackage(entries: Map<String, ByteArray>): SkillPackage? {
    val skillMdPath = entries.keys
        .filter { it.substringAfterLast('/').equals("SKILL.md", ignoreCase = true) }
        .minWithOrNull(compareBy({ it.count { c -> c == '/' } }, { it }))
        ?: return null

    val raw = entries[skillMdPath]?.toString(Charsets.UTF_8)?.trim().orEmpty()
    if (raw.isEmpty()) return null

    val dirPrefix = skillMdPath.substringBeforeLast('/', missingDelimiterValue = "")
    val prefix = if (dirPrefix.isEmpty()) "" else "$dirPrefix/"

    val resources = entries.asSequence()
        .filter { (path, _) -> path.startsWith(prefix) }
        .map { (path, bytes) -> path.removePrefix(prefix) to bytes }
        .filter { (path, bytes) -> isSkillResource(path) && bytes.size <= MAX_SKILL_RESOURCE_BYTES }
        .sortedBy { (path, _) -> path }
        .take(MAX_SKILL_RESOURCES)
        .map { (path, bytes) -> SkillResource(path, bytes.toString(Charsets.UTF_8)) }
        .toList()

    val (name, description, content) = parseSkillMarkdown(raw)
    return SkillPackage(
        skill = SkillConfig(
            id = "",
            name = name,
            description = description,
            content = content,
            // 路径触发规则（1.23.107）：从同一份 SKILL.md 的 frontmatter 读，
            // 导入时一次性落库，运行期不必再解析原文。
            paths = parseSkillPaths(raw)
        ),
        resources = resources
    )
}
