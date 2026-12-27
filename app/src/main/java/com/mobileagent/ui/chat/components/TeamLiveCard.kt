package com.mobileagent.ui.chat.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.SubAgentRun
import com.mobileagent.agent.SubAgentState
import com.mobileagent.ui.theme.Spacing

/**
 * 团队卡片：**恒折叠**，只显示标题 + 成员数 + 每人一行摘要。
 *
 * 1.21.45：卡片从对话列表尾部搬进发起它的助手气泡（工具块之后），同时取消展开。
 * 两个理由：①卡片现在挂在气泡里，展开会把同一次提问的后续内容顶出视口，
 * 而贴底守卫只认列表末项，救不回来；②6 个成员的全文本身就能吃掉一屏。
 * 需要全文看主会话里的团队汇总结论即可。
 */
@Composable
internal fun TeamLiveCard(
    title: String,
    members: List<SubAgentRun>,
    defaultExpanded: Boolean = false
) {
    val teamStatus = remember(members) { aggregateAgentStatus(members.map { it.state }) }
    val anyRunning = teamStatus == AgentVisualStatus.RUNNING
    var userExpanded by remember(title, members.size) { mutableStateOf<Boolean?>(null) }
    val showMembers = userExpanded ?: (defaultExpanded || anyRunning)
    AgentExecutionCard(
        status = teamStatus,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().clickable { userExpanded = !showMembers }
        ) {
            Icon(
                imageVector = Icons.Default.Groups,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(end = Spacing.xs)
            )
            Text(
                text = if (title.isBlank()) {
                    stringResource(R.string.teamcard_untitled)
                } else {
                    stringResource(R.string.teamcard_title, title)
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            AgentStatusPill(
                status = teamStatus,
                label = stringResource(teamStatusLabel(teamStatus))
            )
            Spacer(modifier = Modifier.width(Spacing.xs))
            Text(
                text = stringResource(R.string.teamcard_members, members.size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline
            )
        }

        if (showMembers) members.forEach { member ->
            Spacer(modifier = Modifier.height(6.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                member.role?.takeIf { it.isNotBlank() }?.let { role ->
                    Text(
                        text = role,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 96.dp)
                    )
                    Spacer(modifier = Modifier.width(Spacing.xs))
                }
                AgentStatusPill(
                    status = memberVisualStatus(member),
                    label = stringResource(memberStatusLabel(member))
                )
                Spacer(modifier = Modifier.width(Spacing.sm))
                Text(
                    text = memberSummaryLine(member),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

/**
 * 成员一行摘要：`结论首行 · N 步`；角色与执行状态由同一行左侧独立呈现。
 *
 * 结论可能多行，只取第一行非空行并硬截断——折叠态下卡片高度必须可预期，
 * 否则「一行摘要」会被长结论撑成三行。跑完前没有 conclusion，摘要只显示步数。
 */
@Composable
private fun memberSummaryLine(member: SubAgentRun): String {
    val steps = stringResource(R.string.subcard_steps, member.steps.size)
    val body = member.conclusion
        ?.lineSequence()
        ?.firstOrNull { it.isNotBlank() }
        ?.trim()
        ?.take(SUMMARY_MAX_CHARS)
    return listOfNotNull(body, steps).joinToString(" · ")
}

private fun memberVisualStatus(member: SubAgentRun): AgentVisualStatus = when (member.state) {
    SubAgentState.RUNNING -> AgentVisualStatus.RUNNING
    SubAgentState.DONE -> AgentVisualStatus.DONE
    SubAgentState.ERROR -> AgentVisualStatus.ERROR
    SubAgentState.CANCELED -> AgentVisualStatus.CANCELED
    // 预算停止降级为预算告警：不画成绿色完成，但也不再按失败呈现。
    SubAgentState.BUDGET_STOPPED -> AgentVisualStatus.BUDGET_WARNING
}

private fun memberStatusLabel(member: SubAgentRun): Int = when (member.state) {
    SubAgentState.RUNNING -> R.string.subcard_running
    SubAgentState.DONE -> R.string.subcard_done
    SubAgentState.ERROR -> R.string.subcard_failed
    SubAgentState.CANCELED -> R.string.subcard_canceled
    SubAgentState.BUDGET_STOPPED -> R.string.subcard_budget_stopped
}

/** 摘要里结论部分的最大字符数：超出即截断（折叠态高度必须可预期）。 */
private const val SUMMARY_MAX_CHARS = 40

private fun teamStatusLabel(status: AgentVisualStatus): Int = when (status) {
    AgentVisualStatus.RUNNING -> R.string.subcard_running
    AgentVisualStatus.DONE -> R.string.subcard_done
    AgentVisualStatus.ERROR -> R.string.subcard_failed
    AgentVisualStatus.CANCELED -> R.string.subcard_canceled
    AgentVisualStatus.BUDGET_WARNING -> R.string.team_budget_warning
}
