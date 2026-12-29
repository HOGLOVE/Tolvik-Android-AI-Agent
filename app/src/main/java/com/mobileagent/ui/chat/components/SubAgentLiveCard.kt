package com.mobileagent.ui.chat.components

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
 * 单个子代理卡片：**恒折叠**，两行封顶（标题行 + 摘要行）。
 *
 * 1.21.45：卡片从对话列表尾部搬进发起它的助手气泡（工具块之后），同时取消明细展示。
 * 折叠前的三样东西按「搬进气泡后就会造成遮挡」删掉：
 * - 逐步工具列表（每步一行），一次 20 步的子代理能顶掉半屏；
 * - 流式尾巴 3 行，随 token 长高，会把气泡下方的最终回答推出视口；
 * - 任务原文 2 行 → 收进摘要行，超长省略。
 * 需要全过程在主会话的最终回答里看得到；卡片只负责「有没有在跑、跑完是什么结论」。
 */
@Composable
internal fun SubAgentLiveCard(
    run: SubAgentRun,
    onKill: (() -> Unit)? = null,
    defaultExpanded: Boolean = false
) {
    var confirming by remember(run.id) { mutableStateOf(false) }
    var userExpanded by remember(run.id) { mutableStateOf<Boolean?>(null) }
    val showSummary = userExpanded ?: (defaultExpanded || run.state == SubAgentState.RUNNING)
    AgentExecutionCard(
        status = when (run.state) {
            SubAgentState.RUNNING -> AgentVisualStatus.RUNNING
            SubAgentState.DONE -> AgentVisualStatus.DONE
            SubAgentState.ERROR -> AgentVisualStatus.ERROR
            SubAgentState.CANCELED -> AgentVisualStatus.CANCELED
            // 预算停止降级为预算告警：不按完成也不按失败呈现。
            SubAgentState.BUDGET_STOPPED -> AgentVisualStatus.BUDGET_WARNING
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().clickable { userExpanded = !showSummary }
        ) {
            Icon(
                imageVector = Icons.Default.Psychology,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(Spacing.xs))
            Text(
                text = run.role?.let { role ->
                    stringResource(R.string.subcard_title_with_role, role)
                } ?: stringResource(R.string.subcard_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            AgentStatusPill(
                status = when (run.state) {
                    SubAgentState.RUNNING -> AgentVisualStatus.RUNNING
                    SubAgentState.DONE -> AgentVisualStatus.DONE
                    SubAgentState.ERROR -> AgentVisualStatus.ERROR
                    SubAgentState.CANCELED -> AgentVisualStatus.CANCELED
                    SubAgentState.BUDGET_STOPPED -> AgentVisualStatus.BUDGET_WARNING
                },
                label = stringResource(
                    when (run.state) {
                        SubAgentState.DONE -> R.string.subcard_done
                        SubAgentState.ERROR -> R.string.subcard_failed
                        SubAgentState.CANCELED -> R.string.subcard_canceled
                        SubAgentState.RUNNING -> R.string.subcard_running
                        SubAgentState.BUDGET_STOPPED -> R.string.subcard_budget_stopped
                    }
                )
            )
            // 终止按钮只对在跑的 run 出现；点了先确认，避免误触中断长任务。
            // 折叠了明细也必须留着它——这是唯一的中断入口。
            if (run.state == SubAgentState.RUNNING && onKill != null) {
                IconButton(onClick = { confirming = true }, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.sub_kill),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        if (showSummary) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = summaryLine(run),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    if (confirming && onKill != null) {
        AppAlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.sub_kill_confirm_title)) },
            text = { Text(stringResource(R.string.sub_kill_confirm_body)) },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        confirming = false
                        onKill()
                    }, danger = true) {
                    Text(stringResource(R.string.sub_kill))
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { confirming = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

/**
 * 摘要行：`任务首行 · 步数` 或跑完后 `结论首行 · 步数`。
 *
 * 结论可能有几十行，只取第一行非空；两者都按 [SubAgentLiveCard] 的 maxLines=1 省略。
 * 结论还没生成（RUNNING）时退回任务原文，让用户知道这个子代理在做什么。
 */
@Composable
private fun summaryLine(run: SubAgentRun): String {
    val head = run.conclusion
        ?.lineSequence()
        ?.firstOrNull { it.isNotBlank() }
        ?.trim()
        ?: run.task.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    return listOfNotNull(
        head.takeIf { it.isNotBlank() },
        stringResource(R.string.subcard_steps, run.steps.size)
    ).joinToString(" · ")
}
