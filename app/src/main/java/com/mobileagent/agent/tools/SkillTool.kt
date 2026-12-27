package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.DistributedRoles
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.optionalIntArg
import com.mobileagent.agent.stringArg
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.ToolResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** 列出/查看详情/加载技能包（SKILL.md）。纯只读工具。 */
class SkillTool(private val skillsProvider: () -> List<SkillConfig>) : AgentTool {

    override val name = "skill"
    override val description =
        "查看并加载可用的技能包（提示词+资源）。action=list 列出技能（可传 include_disabled=true 包含已停用）；" +
            "action=info 查看技能元信息（来源、paths 路径规则、附属资源与分发角色）；" +
            "action=load 读取指定技能的正文后按其指引工作。正文过长时返回截断提示，用 offset 续读。"
    override val isReadOnly = true
    override val sourceId = "skill"

    /**
     * 技能正文按可信处理：技能是用户主动安装、用来**指导工作方式**的提示词，
     * 与 MCP/插件「返回数据」的定位不同。若这里按不可信围栏，技能本身就不生效了。
     */
    override val trust: ToolTrust = ToolTrust.TRUSTED
    override val requiredArgs = listOf("action")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "list / info / load")
        }
        putJsonObject("id") {
            put("type", "string")
            put("description", "技能 ID（action=info 时可替代 name 定位）")
        }
        putJsonObject("name") {
            put("type", "string")
            put("description", "技能名（action=load 必填；action=info 时可与 id 二选一）")
        }
        putJsonObject("offset") {
            put("type", "integer")
            put("description", "从第几个字符开始读（action=load 续读用，缺省 0）")
        }
        putJsonObject("include_disabled") {
            put("type", "boolean")
            put("description", "action=list 时是否包含已停用的技能（缺省 false）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        val allSkills = skillsProvider()
        val enabledSkills = allSkills.filter { it.enabled }
        return when (args.stringArg("action", "list")) {
            "load" -> {
                val name = args.stringArg("name")
                val skill = enabledSkills.firstOrNull { it.name == name }
                if (skill == null) {
                    ToolResult.error("没有名为「$name」的技能；可用：${enabledSkills.joinToString { it.name }}")
                } else {
                    // offset 只对 load 有意义：正文超长被截断时，用它接着读下一段
                    val offset = optionalIntArg(args, "offset") ?: 0
                    capBody(skill.content, offset)
                }
            }

            "info" -> {
                val id = args.stringArg("id").trim()
                val name = args.stringArg("name").trim()
                if (id.isEmpty() && name.isEmpty()) return ToolResult.error("action=info 需要 name 或 id")
                val skill = if (id.isNotEmpty()) {
                    allSkills.firstOrNull { it.id == id }
                } else {
                    allSkills.firstOrNull { it.name == name }
                } ?: return ToolResult.error("没有找到目标技能「${name.ifEmpty { id }}」；全部技能：${allSkills.joinToString { it.name }}")
                val roles = DistributedRoles.collect(listOf(skill.copy(enabled = true)))
                ToolResult.ok(
                    buildString {
                        append("技能：").append(skill.name).append('\n')
                        append("ID：").append(skill.id).append('\n')
                        append("状态：").append(if (skill.enabled) "已启用" else "已停用").append('\n')
                        append("来源：").append(skill.origin.name)
                        if (skill.sourceLabel.isNotBlank()) append("（").append(skill.sourceLabel).append("）")
                        if (skill.isReadOnlyOrigin) append(" [只读]")
                        append('\n')
                        append("描述：").append(skill.description.ifBlank { "（无）" }).append('\n')
                        append("正文长度：").append(skill.content.length).append(" 字符\n")
                        if (skill.paths.isNotEmpty()) {
                            append("路径触发规则（").append(skill.paths.size).append("）：")
                            append(skill.paths.joinToString(", ")).append('\n')
                        }
                        if (skill.resources.isNotEmpty()) {
                            append("附属资源（").append(skill.resources.size).append("）：")
                            append(skill.resources.joinToString(", ") { it.path }).append('\n')
                        }
                        if (roles.isNotEmpty()) {
                            append("分发子代理角色（").append(roles.size).append("）：")
                            append(roles.joinToString(", ") { it.id }).append('\n')
                        }
                    }.trimEnd()
                )
            }

            else -> {
                val includeDisabled = (args["include_disabled"] as? JsonPrimitive)?.booleanOrNull == true
                val list = if (includeDisabled) allSkills else enabledSkills
                ToolResult.ok(
                    if (list.isEmpty()) {
                        "（没有可用技能）"
                    } else {
                        list.joinToString("\n") { skill ->
                            val status = if (includeDisabled && !skill.enabled) " [已停用]" else ""
                            "- ${skill.name}$status：${skill.description}"
                        }
                    }
                )
            }
        }
    }

    /**
     * 正文截断与续读：技能正文是唯一没有上限的工具输出（read_file 有 MAX_CHARS、
     * run_shell 有 MAX_OUTPUT），而导入端只受工作区 8MB 读取上限约束，
     * 一个异常大的 SKILL.md 会把整轮上下文挤爆。
     *
     * 截断时必须**明说**截断了（文本提示 + ToolResult.truncated 标记），否则模型会
     * 以为拿到的是全文、照着半截正文办事（read_file 的截断提示也是这个道理）。
     * 截断后必须给出**本工具自己**的续读办法，即 [offset]：技能正文没有工作区文件兜底，
     * 所以必须提供 offset 续读——技能是全局的、工作区可随时切换、UI 里新建的技能在工作区
     * 里根本没有对应文件，指模型去 read_file 读 SKILL.md 是一条走不通的指引。
     *
     * @param offset 从第几个字符开始返回；负数按 0 处理，超出正文长度直接报错。
     */
    private fun capBody(content: String, offset: Int): ToolResult {
        val from = offset.coerceIn(0, content.length)
        if (from >= content.length && offset > 0) {
            return ToolResult.error("offset 超出技能正文长度：全文 ${content.length} 字符")
        }
        val end = minOf(from + MAX_BODY_CHARS, content.length)
        val body = content.substring(from, end)
        val head = if (from > 0) "（接上：从第 $from 字符起，全文共 ${content.length} 字符）\n\n" else ""
        if (end >= content.length) {
            // 首段即全文：原样返回，不加任何包装，避免正常技能被塞进提示
            return if (from == 0) ToolResult.ok(content) else ToolResult.ok(head + body)
        }
        val tail = "\n\n...（技能正文已截断：全文 ${content.length} 字符，" +
            "本次返回第 $from 至第 $end 字符。继续读取请再次调用本工具并传 offset=$end）"
        return ToolResult(text = head + body + tail, isError = false, truncated = true)
    }

    companion object {
        /**
         * 单次 load 返回的正文上限。取 16000 与 read_file 的 MAX_CHARS 对齐——
         * 同一个模型上下文里两种「读文本」工具的单次返回量不该差一个数量级。
         * 内置技能最大约 6.6KB，正常技能包不受影响。
         */
        const val MAX_BODY_CHARS = 16_000
    }
}
