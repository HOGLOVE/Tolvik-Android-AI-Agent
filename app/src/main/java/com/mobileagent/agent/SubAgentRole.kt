package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.knownProviderIds
import com.mobileagent.model.parseModelRef
import com.mobileagent.model.withModelRef
import com.mobileagent.util.WireJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * 子代理角色模板（1.19.0）。
 *
 * 角色 = 「提示词后缀 + 可用工具子集 + 模型覆盖」三件套。存 prefs（JSON），不进 Room：
 * 这是配置而非业务数据，省掉一次数据库迁移。
 *
 * [tools] 采用**最小可用原则**：给出的是该角色真正需要的工具，实际生效的是
 * `tools ∩ 全局启用集`——既不越过用户已开的开关，也不给角色多余的权限。
 * 空集表示「跟随全局启用集」，方便快速加一个只改提示词的角色。
 */
/**
 * 角色的来源层（1.23.105）。
 *
 * 三层各自有**写权限边界**，这不是 UI 上的分组偏好，而是「谁能改、来源消失后怎么办」的
 * 归属权定义：
 * - [BUILTIN]：宿主自带，随版本走，只读；
 * - [DISTRIBUTED]：技能包/插件包里的 `.md` 定义，随来源安装与卸载，只读；
 * - [USER]：设置页创建，存 prefs，可读写。
 *
 * 默认值必须是 [USER]：旧 prefs 里的角色没有该字段，反序列化后要落回「用户自己配的」，
 * 行为与 1.23.105 之前完全一致。
 */
@Serializable
enum class RoleOrigin { BUILTIN, DISTRIBUTED, USER }

@Serializable
data class SubAgentRole(
    val id: String,
    val name: String = "",
    /** 追加到子代理系统提示词末尾的角色说明。 */
    val systemPromptSuffix: String = "",
    /** 角色模型（空 = 跟随 subAgentModel / 全局模型）。 */
    val model: String = "",
    /** 角色可用工具（空 = 跟随全局启用集；非空时取与全局的交集）。 */
    val tools: List<String> = emptyList(),
    /** 来源层（1.23.105）。默认 [RoleOrigin.USER]，保证旧 prefs JSON 反序列化行为不变。 */
    val origin: RoleOrigin = RoleOrigin.USER,
    /** 分发层角色的来源标识（技能/插件 id）；其余层为 null。 */
    val originId: String? = null,
    /** 用途说明（来自 `.md` frontmatter）；空 = 无描述，UI 不显示副标题。 */
    val description: String = ""
) {
    val isUsable: Boolean get() = id.isNotBlank()

    /** 只有用户层可被设置页直接改写；其余层要改必须走「覆盖副本」。 */
    val isEditable: Boolean get() = origin == RoleOrigin.USER
}

private val roleListSerializer = ListSerializer(SubAgentRole.serializer())
private val roleJson = WireJson.encoding

fun encodeSubAgentRoles(roles: List<SubAgentRole>): String =
    if (roles.isEmpty()) "" else roleJson.encodeToString(roleListSerializer, roles)

/** 解析角色列表；坏 JSON 一律退回空列表，不能让子代理设置页整体崩掉。 */
fun decodeSubAgentRoles(raw: String?): List<SubAgentRole> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching { roleJson.decodeFromString(roleListSerializer, raw) }
        .getOrDefault(emptyList())
        .filter { it.isUsable }
}

/**
 * 把角色套到子代理设置上（纯函数，便于单测）。
 *
 * 三条规则（顺序不能换）：
 * 1. **模型**：角色模型 > subAgentModel > 全局 model；
 * 2. **工具**：非空角色工具取 `∩ 全局启用集`，空集跟随全局；两种情况都剔除 `spawn_agent`
 *    （既有防套娃，子代理不能再派子代理——团队里也一样）；
 * 3. **提示词**：后缀追加在末尾，不覆盖父级系统提示词（父级含记忆/语言/风格指令）。
 *
 * 工具先取交集再剔除 spawn_agent：反过来的话，用户把 spawn_agent 勾进角色工具时
 * 交集里会先保留它，剔除那步若漏写就会被套娃。顺序固定在这里，调用方不必再判断。
 */
fun applySubAgentRole(settings: AppSettings, role: SubAgentRole?): AppSettings {
    if (role == null) {
        // 无角色：保持既有行为，仅做防套娃剔除（与原实现一致）
        return settings.copy(
            enabledTools = settings.enabledTools.filterNot { it == "spawn_agent" }.toSet()
        )
    }
    val baseTools = if (role.tools.isEmpty()) {
        settings.enabledTools
    } else {
        role.tools.toSet() intersect settings.enabledTools
    }
    val prompt = settings.systemPrompt
    val mergedPrompt = if (role.systemPromptSuffix.isBlank()) {
        prompt
    } else {
        listOf(prompt, role.systemPromptSuffix)
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    }
    // 角色模型可以写成 "provider@model"（跨供应商）：必须带着槽位一起切，
    // 只改 model 名会让请求仍打到父级供应商的 baseUrl（1.21.49 跨供应商 400 的根因之一）。
    val roleRef = parseModelRef(role.model, knownProviderIds(settings))
    val modelApplied = settings.withModelRef(roleRef)
    return modelApplied.copy(
        model = roleRef?.model ?: role.model.ifBlank { settings.model },
        enabledTools = baseTools.filterNot { it == "spawn_agent" }.toSet(),
        systemPrompt = mergedPrompt,
        // 角色显式限定了工具白名单时，不再二次按懒加载过滤，避免白名单内的工具拿不到 schema
        lazyPluginSchemas = if (role.tools.isNotEmpty()) false else settings.lazyPluginSchemas
    )
}

/** 按 id 找角色；找不到返回 null（调用方负责报错，不静默降级成无角色）。 */
fun List<SubAgentRole>.byIdOrNull(id: String?): SubAgentRole? =
    id?.takeIf { it.isNotBlank() }?.let { target -> firstOrNull { it.id == target } }

/**
 * 从完整角色清单里筛出「可写回 prefs」的部分（1.23.106）。
 *
 * 设置页拿到的清单是三层合并后的结果（用户 + 分发 + 内置），但 **prefs 只能存用户层**。
 * 若把合并结果整份回写，技能包带来的分发层角色会被固化进本地 JSON——源 `.md` 更新后
 * 本地仍是旧副本，两者从此失联，而且用户会看到一条「删不掉、改不动」的幽灵角色。
 *
 * 这条规则原来内嵌在 `SubAgentRolesGroup` 的两个 `onSave` 调用点里，Composable 无法单测，
 * 所以提出来做成纯函数：保存与删除两条路径都走它，语义只有一处。
 */
fun List<SubAgentRole>.userLayerOnly(): List<SubAgentRole> =
    filter { it.origin == RoleOrigin.USER }

/** 角色清单最多列几个：列全 20 个会把工具描述撑成半屏，模型反而抓不住重点。 */
private const val MAX_ROLE_HINTS = 8

/**
 * 给模型看的可用角色清单（1.21.23）。
 *
 * 原来工具描述里只写「可选角色 id」，模型既不知道该填什么，也看不到用户配了哪些角色，
 * 于是要么不填，要么编一个 id 出来挨一次「未知角色」。
 */
fun renderAvailableRoles(roles: List<SubAgentRole>): String {
    val items = roles.mapNotNull { role ->
        role.id.takeIf { it.isNotBlank() }?.let { id ->
            val name = role.name.trim()
            if (name.isEmpty() || name == id) id else "$name($id)"
        }
    }
    return when {
        items.isEmpty() -> "（当前没有配置角色，role 请留空，或通过 settings_tool 的 sub_agent_roles 配置）"
        items.size > MAX_ROLE_HINTS ->
            items.take(MAX_ROLE_HINTS).joinToString("、") + " 等 ${items.size} 个"
        else -> items.joinToString("、")
    }
}

/**
 * 角色 id 写错时的报错文案（1.21.23）。
 *
 * 多一步「是不是技能名」判定：技能与角色在 UI 上都是「给子代理加能力的名字」，
 * 模型经常把 `pdf`、`deep-research-pro` 填进 role。原来只回「未知角色」，
 * 模型会继续瞎猜角色 id；现在直接告诉它该用 skill 工具。
 */
fun unknownRoleMessage(
    roleId: String,
    roles: List<SubAgentRole>,
    skillNames: List<String>
): String {
    val available = renderAvailableRoles(roles)
    val asSkill = skillNames.firstOrNull { it.equals(roleId, ignoreCase = true) }
    return if (asSkill != null) {
        "「$roleId」是技能不是角色，请用 skill 工具加载；可用角色：$available"
    } else {
        "未知角色：$roleId。可用角色：$available"
    }
}

/**
 * 解析分发层的角色定义文件（`agents/<name>.md`，1.23.105）。
 *
 * 文件形如：
 * ```
 * ---
 * name: 代码审阅
 * description: 只读审阅，不改文件
 * model: inherit
 * tools:
 *   - file_reader
 *   - grep
 * ---
 * 你是一名严格的代码审阅者……
 * ```
 *
 * 与 [com.mobileagent.model.parseSkillMarkdown] 的区别是**容错方向相反**：技能是用户手写的，
 * 名字缺了就退化成「未命名技能」照样能用；角色会被写进子代理的工具描述并参与同 id 遮蔽，
 * 名字缺失时既没法展示也没法做 id，所以这里直接返回 null，让调用方跳过该文件并报给用户。
 *
 * 解析约定：
 * - 只认开头的 `---` 到下一个 `\n---`；开头不是 `---`（含正文里的分隔线）一律返回 null；
 * - `model: inherit` 映射成空串——空串在 [applySubAgentRole] 里的语义正是「跟随父级模型」；
 * - `tools` 支持 YAML 块列表（`- file_editor`）与行内列表（`[a, b]`）两种写法；
 * - `id` 取 `name`：角色 id 是必填项，而 frontmatter 只有 name 可当标识。调用方若要跨来源
 *   稳定标识（如 `skill:pdf`），解析后自行 `copy(id = ...)` 即可；
 * - `originId` 留空，由调用方按来源填写（同一个 `.md` 被不同技能包携带时来源不同）。
 */
fun parseAgentMarkdown(raw: String): SubAgentRole? {
    val text = raw.replace("\r\n", "\n").removePrefix("\uFEFF")
    if (!text.startsWith("---")) return null
    val end = text.indexOf("\n---", startIndex = 3)
    if (end < 0) return null

    val front = text.substring(3, end)
    val body = text.substring(end + 4).trim()

    var name = ""
    var description = ""
    var model = ""
    val tools = mutableListOf<String>()
    // 只有紧跟在 `tools:` 后面的 `- xxx` 才算工具项：否则正文里的 `- 列表` 或
    // description 里的破折号会被误吞成工具名。
    var inTools = false
    front.lineSequence().forEach { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return@forEach
        if (trimmed.startsWith("-")) {
            if (inTools) {
                val item = trimmed.removePrefix("-").trim().trim('"', '\'')
                if (item.isNotEmpty()) tools += item
            }
            return@forEach
        }
        val index = line.indexOf(':')
        if (index <= 0) return@forEach
        val key = line.substring(0, index).trim().lowercase()
        val value = line.substring(index + 1).trim().trim('"', '\'')
        inTools = key == "tools"
        when (key) {
            "name" -> name = value
            "description" -> description = value
            "model" -> model = value
            "tools" -> if (value.startsWith("[")) {
                value.trim('[', ']')
                    .split(',')
                    .map { it.trim().trim('"', '\'') }
                    .filter { it.isNotEmpty() }
                    .forEach { tools += it }
            }
        }
    }
    if (name.isBlank()) return null
    return SubAgentRole(
        id = name,
        name = name,
        systemPromptSuffix = body,
        // "inherit" 是分发层约定写法，落到数据模型上就是「无角色模型」。
        model = if (model.equals("inherit", ignoreCase = true)) "" else model,
        tools = tools,
        origin = RoleOrigin.DISTRIBUTED,
        originId = null,
        description = description
    )
}
