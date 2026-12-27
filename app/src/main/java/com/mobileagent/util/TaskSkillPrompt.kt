package com.mobileagent.util

import com.mobileagent.model.SkillConfig

/**
 * 定时任务引用 Skill 时的提示词拼装（纯函数，便于单测）。
 *
 * 规则：
 * - [skillId] 为空 / 在 [skills] 里找不到 / 该 Skill 被禁用 → 原样返回 [payload]，
 *   等价于「没引用 Skill」，升级前后的任务行为不变。
 * - Skill 正文为空时也只返回原文（没有可注入的内容）。
 * - 前缀与 payload 之间隔一个空行，方便模型区分「这是技能说明」和「这是本次要办的事」。
 */
object TaskSkillPrompt {

    fun build(payload: String, skillId: String?, skills: List<SkillConfig>): String {
        val id = skillId?.takeIf { it.isNotBlank() } ?: return payload
        val skill = skills.firstOrNull { it.id == id && it.enabled } ?: return payload
        val body = skill.content.trim()
        if (body.isEmpty()) return payload
        return buildString {
            append("[Skill: ").append(skill.name.ifBlank { skill.id }).append("]\n")
            append(body)
            append("\n\n")
            append(payload)
        }
    }
}
