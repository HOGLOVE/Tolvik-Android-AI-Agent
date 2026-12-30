package com.mobileagent.model

/** 助手详情页的文本草稿（名称 + 系统提示词），离开页面时一次性提交。 */
data class AssistantTextDraft(
    val name: String,
    val systemPrompt: String
)

/**
 * 助手详情页离页提交用的草稿快照：personaId 与草稿值绑定在同一个对象上。
 *
 * 不能用 rememberUpdatedState 代替：它的 State 跨 persona.id 复用，persona.id 变化的那次
 * 重组会先把 value 刷成新助手的草稿（同时 name / prompt 已被 remember(persona.id) 重置为
 * 新助手值），随后旧 DisposableEffect 的 onDispose 调到的就是新闭包，旧助手未提交的
 * name / systemPrompt 草稿被静默丢弃（不落库、也不写坏新助手）。这里让快照对象随
 * persona.id 重建，旧 effect 闭包持有旧对象，提交的永远是旧助手自己的草稿。
 *
 * [persona] 是同一 id 的最新实体：详情页期间其它字段（温度、工具等）落库后会刷新，
 * 但 id 变了就不再跟进——旧快照只属于旧助手。
 */
class AssistantDraftSnapshot(
    val personaId: Long,
    persona: PersonaEntity,
    initial: AssistantTextDraft
) {
    var persona: PersonaEntity = persona
    var draft: AssistantTextDraft = initial

    /**
     * 把草稿应用到快照所属的助手：name 空串回落该助手原名，其余字段沿用快照实体。
     * 草稿没变化（或没有可写字段）返回 null，调用方据此跳过写入。
     */
    fun updatedPersona(): PersonaEntity? {
        val base = persona
        val updated = base.copy(
            name = draft.name.trim().ifEmpty { base.name },
            systemPrompt = draft.systemPrompt
        )
        return if (updated != base) updated else null
    }

    /**
     * 消费并推进基线实体：在点击「保存」或返回触发异步写库后，立刻把基线推进到已提交版本，
     * 防止紧接着发生的 `onDispose` 在 Room 尚未回灌前再次提交同一份更新造成重复写库。
     */
    fun consumeUpdatedPersona(): PersonaEntity? {
        val updated = updatedPersona() ?: return null
        persona = updated
        return updated
    }
}
