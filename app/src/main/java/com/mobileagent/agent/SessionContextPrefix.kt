package com.mobileagent.agent

import java.util.LinkedHashMap

/**
 * 会话级 append-only 记忆与技能前缀（方案 2）。
 *
 * 目的：多轮追问时，首轮召回的 memories / skillRelevantText 若在下轮直接替换或消失，
 * 会导致历史前缀断裂。本类在同一次会话内冻结首次非空基线，后续轮次只将新增差量
 * （deltaMemories / deltaSkillText）追加到历史尾部，基线部分保持不变。
 *
 * 刻意挂在 AgentRunner 实例而非全局静态 Map 上：
 * - 应用内同一 AgentRunner 跨轮复用时直接生效；
 * - 单测各自构造 AgentRunner 时天然隔离，不会跨用例串扰。
 */
internal class SessionContextPrefix(private val maxSessions: Int = 64) {

    data class FrozenEntry(
        val baseMemories: List<String>,
        val baseSkillText: String?
    )

    data class Resolved(
        val baseMemories: List<String>,
        val deltaMemories: List<String>,
        val baseSkillText: String?,
        val deltaSkillText: String?
    )

    private val entries = object : LinkedHashMap<Long, FrozenEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, FrozenEntry>?): Boolean =
            size > maxSessions
    }

    @Synchronized
    fun resolve(
        sessionId: Long,
        memories: List<String>,
        skillRelevantText: String?
    ): Resolved {
        val normalizedSkill = skillRelevantText?.takeIf { it.isNotBlank() }
        val existing = entries[sessionId]
        if (existing == null) {
            if (memories.isNotEmpty() || normalizedSkill != null) {
                entries[sessionId] = FrozenEntry(
                    baseMemories = memories.toList(),
                    baseSkillText = normalizedSkill
                )
            }
            return Resolved(
                baseMemories = memories,
                deltaMemories = emptyList(),
                baseSkillText = normalizedSkill,
                deltaSkillText = null
            )
        }
        val baseMemories = existing.baseMemories.ifEmpty { memories }
        val baseSkill = existing.baseSkillText ?: normalizedSkill
        if (baseMemories !== existing.baseMemories || baseSkill != existing.baseSkillText) {
            entries[sessionId] = FrozenEntry(baseMemories = baseMemories.toList(), baseSkillText = baseSkill)
        }
        val baseSet = baseMemories.toSet()
        val deltaMemories = memories.filter { it !in baseSet }
        val deltaSkill = normalizedSkill?.takeIf { it != baseSkill }
        return Resolved(
            baseMemories = baseMemories,
            deltaMemories = deltaMemories,
            baseSkillText = baseSkill,
            deltaSkillText = deltaSkill
        )
    }

    @Synchronized
    fun clear(sessionId: Long) {
        entries.remove(sessionId)
    }
}
