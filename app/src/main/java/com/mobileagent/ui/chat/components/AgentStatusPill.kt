package com.mobileagent.ui.chat.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mobileagent.agent.SubAgentState
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.ui.theme.LocalSemanticColors

/** Shared, compact status treatment for agent and team execution cards. */
internal enum class AgentVisualStatus { RUNNING, DONE, ERROR, CANCELED, BUDGET_WARNING }

/** Shared status-aware container for single-agent and team execution summaries. */
@Composable
internal fun AgentExecutionCard(
    status: AgentVisualStatus,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semanticColors = LocalSemanticColors.current
    val accent = when (status) {
        AgentVisualStatus.RUNNING -> scheme.primary
        AgentVisualStatus.DONE -> semanticColors.success
        AgentVisualStatus.ERROR -> scheme.error
        AgentVisualStatus.CANCELED -> scheme.outline
        AgentVisualStatus.BUDGET_WARNING -> semanticColors.warning
    }

    Surface(
        color = scheme.surfaceContainerLow,
        shape = RoundedCornerShape(Radius.md),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.28f)),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.sm + 2.dp, vertical = Spacing.sm),
            content = content
        )
    }
}

@Composable
internal fun AgentStatusPill(
    status: AgentVisualStatus,
    label: String,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val semanticColors = LocalSemanticColors.current
    val (color, containerColor) = when (status) {
        AgentVisualStatus.RUNNING -> scheme.primary to scheme.primaryContainer
        AgentVisualStatus.DONE -> semanticColors.success to semanticColors.successContainer
        AgentVisualStatus.ERROR -> scheme.error to scheme.errorContainer
        AgentVisualStatus.CANCELED -> scheme.onSurfaceVariant to scheme.surfaceVariant
        AgentVisualStatus.BUDGET_WARNING -> semanticColors.warning to semanticColors.warningContainer
    }

    Surface(
        color = containerColor,
        contentColor = color,
        shape = RoundedCornerShape(50),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (status == AgentVisualStatus.RUNNING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.5.dp,
                    color = color
                )
            } else {
                Spacer(
                    modifier = Modifier
                        .size(6.dp)
                        .background(color, CircleShape)
                )
            }
            Spacer(modifier = Modifier.width(5.dp))
            Text(text = label, style = MaterialTheme.typography.labelSmall)
        }
    }
}


/** Aggregates member states without changing or depending on the agent execution lifecycle. */
internal fun aggregateAgentStatus(states: List<SubAgentState>): AgentVisualStatus = when {
    states.any { it == SubAgentState.RUNNING } -> AgentVisualStatus.RUNNING
    // 真正的执行错误优先于预算告警：有成员真失败，团队仍算失败。
    states.any { it == SubAgentState.ERROR } -> AgentVisualStatus.ERROR
    // 预算停止降级为「部分完成/预算告警」：已完成的成员结果保留，团队不再整组判失败。
    states.any { it == SubAgentState.BUDGET_STOPPED } -> AgentVisualStatus.BUDGET_WARNING
    states.isNotEmpty() && states.all { it == SubAgentState.CANCELED } -> AgentVisualStatus.CANCELED
    else -> AgentVisualStatus.DONE
}
