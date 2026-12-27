package com.mobileagent.agent

import com.mobileagent.model.SkillConfig

/**
 * 把「技能包里的角色定义」并进角色清单（1.23.105）。
 *
 * ## 为什么不能只把文件定义的角色塞进那个 `List<SubAgentRole>`
 *
 * 设置页的 `onSave: (List<SubAgentRole>) -> Unit` 是**全量覆盖**语义——它拿到整个列表、
 * 改完回写整个列表。如果分发层角色混在里面，用户随手改一个用户层角色，就会把文件定义
 * 的角色连同其内容一起**固化进 prefs**：此后源文件更新了，本地还是那份旧副本，两者彻底失联。
 *
 * 所以合并发生在**读取侧**（每次按当前技能清单现算），而不是写回侧。分发层角色永远
 * 不落 prefs，`origin` 字段让 UI 能区分「这条能不能改」。
 *
 * ## 约定
 *
 * 技能里的角色定义走 `agents/<id>.md` 资源（[AGENT_RESOURCE_DIR] 前缀）。用资源而不是
 * 技能正文，是因为技能正文本身就是提示词，混进角色定义会让两件事互相污染。
 */
object DistributedRoles {

    /** 技能资源里放角色定义的目录前缀。 */
    const val AGENT_RESOURCE_DIR = "agents/"

    /**
     * 从技能清单收集分发层角色。
     *
     * 解析失败的单个文件**静默跳过**而不是整体失败：一个技能包里的坏文件不该让所有
     * 角色消失。但同 id 冲突时保留**先出现**的那个（技能列表本身有序，行为可预期），
     * 后面的丢弃——不静默覆盖，避免「装了 A 包角色被 B 包同名角色顶掉」这种难以排查的问题。
     */
    fun collect(skills: List<SkillConfig>): List<SubAgentRole> {
        val out = LinkedHashMap<String, SubAgentRole>()
        skills.filter { it.enabled }.forEach { skill ->
            skill.resources
                .filter { it.path.startsWith(AGENT_RESOURCE_DIR) && it.path.endsWith(".md") }
                .forEach { res ->
                    val role = parseAgentMarkdown(res.content)
                        // originId 存技能的**显示名**而非内部 id：它最终出现在设置页标签上
                        // （「来自 code-review-pack」），用户认的是名字不是 id。
                        ?.copy(originId = skill.name.ifBlank { skill.id })
                    if (role != null && role.id.isNotBlank()) {
                        out.putIfAbsent(role.id, role)
                    }
                }
        }
        return out.values.toList()
    }

    /**
     * 合并三层角色并算出最终生效清单。
     *
     * 用户层放在最后传入 [RoleOriginResolver.resolve]，即优先级最高——用户在界面上
     * 显式配的角色，不该被某个技能包里的同名定义顶掉。
     */
    fun resolve(
        skills: List<SkillConfig>,
        userRoles: List<SubAgentRole>
    ): RoleOriginResolver.Resolved = RoleOriginResolver.resolve(
        builtin = emptyList(),   // 内置角色暂无，留出参数位以便将来加而不改调用方
        distributed = collect(skills),
        user = userRoles.filter { it.origin == RoleOrigin.USER }
    )

    /** 只要生效清单（调用方不关心遮蔽信息时用）。 */
    fun effective(skills: List<SkillConfig>, userRoles: List<SubAgentRole>): List<SubAgentRole> =
        resolve(skills, userRoles).roles
}
