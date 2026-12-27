package com.mobileagent.agent

import com.mobileagent.agent.tools.SkillTool
import com.mobileagent.model.SkillConfig

/** 技能包提供的工具来源（一个 skill 工具，按需加载正文）。 */
class SkillToolSource(private val skillsProvider: () -> List<SkillConfig>) : ToolSource {

    override val id: String = "skill"
    override val displayName: String = "技能"
    override val kind: SourceKind = SourceKind.SKILL

    override fun tools(): List<AgentTool> = listOf(SkillTool(skillsProvider))

    /** 内容指纹：启用的技能清单（正文与开关都进指纹，改了正文要重建工具）。 */
    override fun cacheKey(): Any = skillsProvider().filter { it.enabled }
}
