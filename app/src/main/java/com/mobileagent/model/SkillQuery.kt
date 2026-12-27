package com.mobileagent.model

/**
 * 技能列表的排序方式。技能没有「导入时间」字段（[SkillConfig] 只有 id/name/description/content/enabled），
 * 因此 [IMPORTED] 就是持久化列表的原顺序，即导入先后；[NAME] 按名称升序。
 */
enum class SkillSortOrder {
    /** 导入顺序（持久化列表原顺序）。 */
    IMPORTED,

    /** 名称升序（忽略大小写）。 */
    NAME
}

/**
 * 按关键词过滤技能：名称或描述包含关键词即命中（忽略大小写）。
 *
 * 为什么也匹配描述：技能多了以后用户往往记得「那个查回收站的技能」而不是它的确切名字，
 * 而描述正是技能目录里展示给用户看的那一句话。
 * 空白关键词原样返回（不过滤），保持调用方无需额外判空。
 */
fun filterSkills(skills: List<SkillConfig>, query: String): List<SkillConfig> {
    val keyword = query.trim()
    if (keyword.isEmpty()) return skills
    return skills.filter { skill ->
        skill.name.contains(keyword, ignoreCase = true) ||
            skill.description.contains(keyword, ignoreCase = true)
    }
}

/**
 * 排序技能。用 [sortedBy]（稳定排序）而不是先分组再拼接，保证同名同状态时不会打乱相对顺序，
 * 避免每次重组列表都跳一下。
 */
fun sortSkills(skills: List<SkillConfig>, order: SkillSortOrder): List<SkillConfig> = when (order) {
    SkillSortOrder.IMPORTED -> skills
    SkillSortOrder.NAME -> skills.sortedBy { it.name.lowercase() }
}

/** 过滤 + 排序一次完成；UI 只调这一个，避免两处各自拼装顺序不一致。 */
fun querySkills(
    skills: List<SkillConfig>,
    query: String,
    order: SkillSortOrder
): List<SkillConfig> = sortSkills(filterSkills(skills, query), order)
