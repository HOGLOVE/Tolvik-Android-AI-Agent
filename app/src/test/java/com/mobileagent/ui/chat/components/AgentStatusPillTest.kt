package com.mobileagent.ui.chat.components

import com.mobileagent.agent.SubAgentState
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentStatusPillTest {
    @Test
    fun runningMemberKeepsTeamInRunningState() {
        assertEquals(
            AgentVisualStatus.RUNNING,
            aggregateAgentStatus(listOf(SubAgentState.DONE, SubAgentState.RUNNING))
        )
    }

    @Test
    fun errorTakesPrecedenceWhenNoMemberIsRunning() {
        assertEquals(
            AgentVisualStatus.ERROR,
            aggregateAgentStatus(listOf(SubAgentState.DONE, SubAgentState.ERROR))
        )
    }

    @Test
    fun allCanceledMembersProduceCanceledTeamState() {
        assertEquals(
            AgentVisualStatus.CANCELED,
            aggregateAgentStatus(listOf(SubAgentState.CANCELED, SubAgentState.CANCELED))
        )
    }

    @Test
    fun budgetStoppedMemberIsNotReportedAsDone() {
        // 预算停止降级为部分完成/预算告警：不显示绿色完成，但也不再整组判失败。
        assertEquals(
            AgentVisualStatus.BUDGET_WARNING,
            aggregateAgentStatus(listOf(SubAgentState.DONE, SubAgentState.BUDGET_STOPPED))
        )
        assertEquals(
            AgentVisualStatus.BUDGET_WARNING,
            aggregateAgentStatus(listOf(SubAgentState.BUDGET_STOPPED, SubAgentState.BUDGET_STOPPED))
        )
        // 真错误优先：预算告警不能盖过实际执行失败。
        assertEquals(
            AgentVisualStatus.ERROR,
            aggregateAgentStatus(listOf(SubAgentState.ERROR, SubAgentState.BUDGET_STOPPED))
        )
    }

    @Test
    fun emptyOrCompletedTeamDefaultsToDone() {
        assertEquals(AgentVisualStatus.DONE, aggregateAgentStatus(emptyList()))
        assertEquals(
            AgentVisualStatus.DONE,
            aggregateAgentStatus(listOf(SubAgentState.DONE, SubAgentState.CANCELED))
        )
    }
}
