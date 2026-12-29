package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.RoleOrigin
import com.mobileagent.agent.SubAgentRole
import com.mobileagent.agent.userLayerOnly
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.IconPalette
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 子代理角色模板按需展示区（方案 C：底层保留，UI 极简按需显露）。
 *
 * 仅当存在生效角色（用户通过 AI 对话配置，或已安装技能包附带 `agents/<id>.md`）时渲染；
 * 提供统一 V2Group 折叠卡片、完整详情查看 BottomSheet 与用户层角色删除确认。
 */
@Composable
internal fun SubAgentRolesSection(
    enabled: Boolean,
    roles: List<SubAgentRole>,
    onSave: (List<SubAgentRole>) -> Unit
) {
    if (roles.isEmpty()) return

    var expanded by rememberSaveable { mutableStateOf(false) }
    var inspecting by remember { mutableStateOf<SubAgentRole?>(null) }
    var pendingDelete by remember { mutableStateOf<SubAgentRole?>(null) }

    val distributedCount = remember(roles) { roles.count { it.origin != RoleOrigin.USER } }
    val summary = if (distributedCount > 0) {
        stringResource(R.string.sub_roles_summary_with_dist, roles.size, distributedCount)
    } else {
        stringResource(R.string.sub_roles_summary_total, roles.size)
    }
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "subRolesArrow"
    )

    V2Group(
        title = stringResource(R.string.sub_group_roles),
        note = stringResource(R.string.sub_roles_managed_hint)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { expanded = !expanded }
                .padding(horizontal = Spacing.xl, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = IconPalette.container(),
                modifier = Modifier.size(38.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Groups,
                        contentDescription = null,
                        tint = IconPalette.onContainer(),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = Spacing.md)
            ) {
                Text(
                    text = stringResource(R.string.sub_group_roles),
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.rotate(arrowRotation)
            )
        }

        if (expanded) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                roles.forEach { role ->
                    RoleCompactCard(
                        role = role,
                        enabled = enabled,
                        onInspect = { inspecting = role },
                        onDelete = { pendingDelete = role }
                    )
                }
            }
        }
    }

    inspecting?.let { role ->
        SubAgentRoleDetailSheet(
            role = role,
            onDismiss = { inspecting = null }
        )
    }

    pendingDelete?.let { doomed ->
        AppAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.common_delete)) },
            text = {
                Text(
                    stringResource(
                        R.string.sub_roles_delete_desc,
                        doomed.name.ifBlank { doomed.id }
                    )
                )
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        pendingDelete = null
                        // 只回写用户层，避免把分发层角色固化进 prefs
                        onSave(roles.filterNot { it.id == doomed.id }.userLayerOnly())
                    }, danger = true) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun RoleCompactCard(
    role: SubAgentRole,
    enabled: Boolean,
    onInspect: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onInspect)
                .padding(start = Spacing.md, end = Spacing.xs, top = Spacing.sm, bottom = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    Text(
                        text = role.name.ifBlank { role.id },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (role.origin != RoleOrigin.USER) {
                        Surface(
                            shape = RoundedCornerShape(Radius.sm),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                text = roleOriginLabel(role),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                Text(
                    text = buildString {
                        append(role.id)
                        if (role.model.isNotBlank()) append(" · ").append(role.model)
                        if (role.tools.isNotEmpty()) {
                            append(" · ").append(stringResource(R.string.sub_roles_tool_count, role.tools.size))
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (role.systemPromptSuffix.isNotBlank()) {
                    Text(
                        text = role.systemPromptSuffix.replace('\n', ' '),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (role.isEditable) {
                IconButton(enabled = enabled, onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = stringResource(R.string.common_delete),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(end = Spacing.sm)
                )
            }
        }
    }
}

/** 角色详情查看 BottomSheet（支持用户层与分发层只读角色查看完整模型、工具与提示词）。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SubAgentRoleDetailSheet(
    role: SubAgentRole,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.page)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        Text(
                            text = role.name.ifBlank { role.id },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Surface(
                            shape = RoundedCornerShape(Radius.sm),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                text = roleOriginLabel(role),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = role.id,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.sub_roles_close))
                }
            }

            if (!role.isEditable) {
                Surface(
                    shape = RoundedCornerShape(Radius.md),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.sub_roles_readonly_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(Spacing.md)
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.sub_roles_field_model),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = role.model.ifBlank { stringResource(R.string.sub_roles_model_follow_default) },
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = if (role.model.isNotBlank()) FontFamily.Monospace else FontFamily.Default
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.sub_roles_detail_tools),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (role.tools.isEmpty()) {
                    Text(
                        text = stringResource(R.string.sub_roles_detail_tools_follow),
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        role.tools.forEach { toolName ->
                            Surface(
                                shape = RoundedCornerShape(Radius.sm),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = toolName,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.sub_roles_detail_prompt),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    shape = RoundedCornerShape(Radius.md),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = role.systemPromptSuffix.ifBlank {
                            stringResource(R.string.sub_roles_detail_prompt_empty)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (role.systemPromptSuffix.isNotBlank()) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(Spacing.md)
                    )
                }
            }
        }
    }
}

@Composable
private fun roleOriginLabel(role: SubAgentRole): String = when (role.origin) {
    RoleOrigin.USER -> stringResource(R.string.sub_roles_origin_user)
    RoleOrigin.BUILTIN -> stringResource(R.string.sub_roles_origin_builtin)
    RoleOrigin.DISTRIBUTED -> role.originId?.takeIf { it.isNotBlank() }
        ?.let { stringResource(R.string.sub_roles_origin_distributed, it) }
        ?: stringResource(R.string.sub_roles_origin_distributed_unknown)
}
