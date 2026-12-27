package com.mobileagent.ui.chat

import com.mobileagent.agent.SubAgentRun
import com.mobileagent.agent.SubAgentState
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.STATUS_OK
import com.mobileagent.ui.chat.components.AssistantRound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 子代理卡片的归属切分（1.21.45）。
 *
 * 卡片从列表尾部搬进气泡后，「哪张卡挂在哪条消息下」全靠这里的切分逻辑，
 * 切错的后果是卡片跑到别人提问下面，比全堆在尾部更难解释。
 */
class SubAgentCardsTest {

    private fun run(
        id: Long,
        owner: Long? = null,
        teamId: Long? = null,
        task: String = "任务 $id",
        conclusion: String? = null,
        state: SubAgentState = SubAgentState.RUNNING
    ) = SubAgentRun(
        id = id,
        task = task,
        state = state,
        round = 0,
        steps = emptyList(),
        text = "",
        conclusion = conclusion,
        role = null,
        teamId = teamId,
        ownerMessageId = owner
    )

    @Test
    fun `无归属的 run 不进入任何消息的卡片`() {
        val runs = listOf(run(1, owner = null), run(2, owner = 100))

        assertTrue(runs.cardsFor(100).none { it is SubAgentCardRef.Single && it.run.id == 1L })
        assertEquals(1, runs.cardsFor(100).size)
    }

    @Test
    fun `别的消息名下的 run 不串门`() {
        val runs = listOf(run(1, owner = 100), run(2, owner = 200))

        assertEquals(listOf(1L), runs.cardsFor(100).map { (it as SubAgentCardRef.Single).run.id })
        assertEquals(listOf(2L), runs.cardsFor(200).map { (it as SubAgentCardRef.Single).run.id })
        assertTrue(runs.cardsFor(999).isEmpty())
    }

    @Test
    fun `同一 teamId 的成员合成一张团队卡且标题取首成员任务首行`() {
        val runs = listOf(
            run(1, owner = 7, teamId = 9, task = "查资料\n细节"),
            run(2, owner = 7, teamId = 9, task = "写代码"),
            run(3, owner = 7, teamId = 9, task = "复核")
        )

        val cards = runs.cardsFor(7)
        assertEquals(1, cards.size)
        val team = cards.single() as SubAgentCardRef.Team
        assertEquals(9L, team.teamId)
        assertEquals("查资料", team.title)
        assertEquals(listOf(1L, 2L, 3L), team.members.map { it.id })
    }

    @Test
    fun `独立子代理在前 团队卡在后 各自按 id 升序`() {
        val runs = listOf(
            run(5, owner = 7, teamId = 9),
            run(3, owner = 7),
            run(4, owner = 7)
        )

        val cards = runs.cardsFor(7)
        assertEquals(3, cards.size)
        assertEquals(3L, (cards[0] as SubAgentCardRef.Single).run.id)
        assertEquals(4L, (cards[1] as SubAgentCardRef.Single).run.id)
        assertTrue(cards[2] is SubAgentCardRef.Team)
    }

    @Test
    fun `两个不同团队各自成卡 按 teamId 升序`() {
        val runs = listOf(
            run(1, owner = 7, teamId = 20),
            run(2, owner = 7, teamId = 10),
            run(3, owner = 7, teamId = 10)
        )

        val teams = runs.cardsFor(7).filterIsInstance<SubAgentCardRef.Team>()
        assertEquals(listOf(10L, 20L), teams.map { it.teamId })
        assertEquals(2, teams[0].members.size)
        assertEquals(1, teams[1].members.size)
    }

    @Test
    fun `合并组按整组 id 收卡片 团队不被拆开`() {
        // 中间轮 11 发起 run_team，最终轮 12 什么都没派
        val runs = listOf(
            run(1, owner = 11, teamId = 9),
            run(2, owner = 11, teamId = 9)
        )

        val cards = runs.cardsForAll(listOf(11, 12))
        assertEquals(1, cards.size)
        assertEquals(2, (cards.single() as SubAgentCardRef.Team).members.size)
    }

    @Test
    fun `归属未知的 run 走兜底路径`() {
        val runs = listOf(run(1, owner = null), run(2, owner = 100))

        assertEquals(listOf(1L), runs.orphanCards().map { (it as SubAgentCardRef.Single).run.id })
    }

    @Test
    fun `兜底卡片 key 稳定且不与有归属的冲突`() {
        assertEquals("subagent-3", SubAgentCardRef.Single(run(3)).listKey())
        assertEquals("team-9", SubAgentCardRef.Team(9, "", emptyList()).listKey())
    }

    @Test
    fun `空列表不产生卡片`() {
        assertTrue(emptyList<SubAgentRun>().cardsFor(1).isEmpty())
        assertTrue(emptyList<SubAgentRun>().cardsForAll(emptyList()).isEmpty())
        assertTrue(emptyList<SubAgentRun>().orphanCards().isEmpty())
    }

    private fun toolBlock(index: Int, vararg messageIds: Long): ToolBlock = ToolBlock(
        index = index,
        rounds = messageIds.map { id ->
            AssistantRound(
                message = MessageEntity(
                    id = id,
                    sessionId = 1L,
                    role = ROLE_ASSISTANT,
                    content = "",
                    toolCallsJson = null,
                    toolCallId = null,
                    name = null,
                    model = null,
                    status = STATUS_OK,
                    createdAt = id
                ),
                calls = emptyList(),
                images = emptyList()
            )
        }
    )

    @Test
    fun `按命令块分桶时 Single 与 Team 精确落入发起块且不重复`() {
        val blocks = listOf(toolBlock(0, 10L), toolBlock(1, 20L, 21L))
        val cards = listOf(
            run(1, owner = 10L),
            run(2, owner = 20L, teamId = 7L),
            run(3, owner = 20L, teamId = 7L),
            run(4, owner = 99L)
        ).toCards()

        val partition = partitionSubAgentCardsByBlock(blocks, cards)

        assertEquals(listOf(1L), partition.byBlockIndex[0]?.map { (it as SubAgentCardRef.Single).run.id })
        assertEquals(1, partition.byBlockIndex[1]?.size)
        assertEquals(7L, (partition.byBlockIndex[1]?.single() as SubAgentCardRef.Team).teamId)
        assertEquals(listOf(4L), partition.unmatched.map { (it as SubAgentCardRef.Single).run.id })
    }

    @Test
    fun `全部命中命令块时 unmatched 为空 不会在底部多出汇总条`() {
        val blocks = listOf(toolBlock(0, 10L), toolBlock(1, 20L))
        val cards = listOf(
            run(1, owner = 20L, state = SubAgentState.DONE),
            run(2, owner = 20L, state = SubAgentState.DONE)
        ).toCards()

        val partition = partitionSubAgentCardsByBlock(blocks, cards)

        assertTrue("第 0 块未发起子代理应无卡片", partition.byBlockIndex[0].isNullOrEmpty())
        assertEquals(2, partition.byBlockIndex[1]?.size)
        assertTrue("全部命中发起块后底部兜底区应为空", partition.unmatched.isEmpty())
    }
}
