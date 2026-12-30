package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 助手详情页离页草稿快照的语义锁定。
 *
 * 对应缺陷：AssistantDetail 曾用 rememberUpdatedState 包 commitTextDrafts。它的 State 不随
 * persona.id 重建，persona.id 变化那次重组先把 State 刷成新助手的 lambda（同时 name / prompt
 * 已被 remember(persona.id) 重置为新助手值），旧 DisposableEffect 的 onDispose 调到的就是
 * 新 lambda → 旧助手未提交的 name / systemPrompt 草稿被静默丢弃。
 *
 * Compose 的「组合阶段先刷新 State、applyChanges 阶段才 dispose」时序在纯 JVM 层复现不了，
 * 这里直接锁定快照对象语义：id 切换后旧快照仍只提交旧助手自己的草稿，新助手不被写脏。
 */
class AssistantDraftTest {

    private fun persona(
        id: Long,
        name: String,
        prompt: String
    ) = PersonaEntity(
        id = id,
        name = name,
        systemPrompt = prompt,
        createdAt = 1_000L,
        updatedAt = 1_000L
    )

    @Test
    fun `persona id 切换后旧快照仍提交旧助手自己的草稿且不写脏新助手`() {
        val oldPersona = persona(1L, "旧助手", "旧提示词")
        val newPersona = persona(2L, "新助手", "新提示词")

        // 详情页打开旧助手时建立的快照（personaId 与草稿绑定），用户改了名称与提示词
        val ownerA = AssistantDraftSnapshot(
            personaId = oldPersona.id,
            persona = oldPersona,
            initial = AssistantTextDraft(name = oldPersona.name, systemPrompt = oldPersona.systemPrompt)
        )
        ownerA.draft = AssistantTextDraft(name = "旧助手改名", systemPrompt = "旧提示词已改")

        // 同一组合位置的 persona 换成新助手：新快照被新建并被输入改写成新助手的草稿
        val ownerB = AssistantDraftSnapshot(
            personaId = newPersona.id,
            persona = newPersona,
            initial = AssistantTextDraft(name = newPersona.name, systemPrompt = newPersona.systemPrompt)
        )
        ownerB.draft = AssistantTextDraft(name = "新助手改名", systemPrompt = "新提示词已改")

        // 两个快照各自独立，ownerB 的改写不会污染 ownerA
        assertEquals("旧助手改名", ownerA.draft.name)
        assertEquals("旧提示词已改", ownerA.draft.systemPrompt)
        assertEquals("新助手改名", ownerB.draft.name)

        // 旧 DisposableEffect 的 onDispose 提交的是 ownerA 快照
        val committedA = ownerA.updatedPersona()
        assertEquals(oldPersona.id, committedA!!.id)
        assertEquals("旧助手改名", committedA.name)
        assertEquals("旧提示词已改", committedA.systemPrompt)
        // 快照实体其余字段原样保留
        assertEquals(oldPersona.createdAt, committedA.createdAt)
        assertEquals(oldPersona.updatedAt, committedA.updatedAt)

        // 新助手自己的快照未被旧提交影响
        assertEquals(newPersona.id, ownerB.personaId)
        assertEquals(newPersona.id, ownerB.persona.id)
        assertEquals("新助手改名", ownerB.draft.name)
        assertEquals("新提示词已改", ownerB.draft.systemPrompt)

        // 新快照提交只落在新助手 id 上
        val committedB = ownerB.updatedPersona()
        assertEquals(newPersona.id, committedB!!.id)
        assertEquals("新助手改名", committedB.name)
        assertEquals("新提示词已改", committedB.systemPrompt)
    }

    @Test
    fun `名称草稿为空白时回落到该助手原名`() {
        val original = persona(7L, "原名", "原提示词")
        val snapshot = AssistantDraftSnapshot(
            personaId = original.id,
            persona = original,
            initial = AssistantTextDraft(name = "   ", systemPrompt = "改了提示词")
        )

        val committed = snapshot.updatedPersona()
        assertEquals("原名", committed!!.name)
        assertEquals("改了提示词", committed.systemPrompt)
        assertEquals(original.id, committed.id)
    }

    @Test
    fun `草稿与实体完全一致时不产生写入`() {
        val original = persona(9L, "助手", "提示词")
        val snapshot = AssistantDraftSnapshot(
            personaId = original.id,
            persona = original,
            initial = AssistantTextDraft(name = "助手", systemPrompt = "提示词")
        )

        assertNull(snapshot.updatedPersona())
    }

    @Test
    fun `消费提交后紧接 onDispose 不重复写库，继续修改可再次提交`() {
        val original = persona(11L, "原名", "原提示词")
        val snapshot = AssistantDraftSnapshot(
            personaId = original.id,
            persona = original,
            initial = AssistantTextDraft(name = "新名", systemPrompt = "新提示词")
        )

        val first = snapshot.consumeUpdatedPersona()
        assertEquals("新名", first?.name)
        assertEquals("新提示词", first?.systemPrompt)
        // 模拟返回键触发保存后，Room 尚未回灌即进入 onDispose：不得重复提交
        assertNull(snapshot.consumeUpdatedPersona())
        assertNull(snapshot.updatedPersona())

        // 若用户随后继续编辑，仍可正常检测并提交新改动
        snapshot.draft = AssistantTextDraft(name = "新名", systemPrompt = "二次修改")
        val second = snapshot.consumeUpdatedPersona()
        assertEquals("二次修改", second?.systemPrompt)
    }
}
