package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.DistributedRoles
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillOrigin
import com.mobileagent.model.SkillResource
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

@Composable
internal fun skillOriginLabel(origin: SkillOrigin): String = when (origin) {
    SkillOrigin.LOCAL -> stringResource(R.string.ext_skill_origin_local)
    SkillOrigin.IMPORTED -> stringResource(R.string.ext_skill_origin_imported)
    SkillOrigin.BUNDLED -> stringResource(R.string.ext_skill_origin_bundled)
    SkillOrigin.PLUGIN -> stringResource(R.string.ext_skill_origin_plugin)
}

/**
 * 技能详情 BottomSheet（贴合 V2Group 视觉体系）：
 * 展示元信息、来源标签、路径规则、完整正文（可复制）与附属脚本/角色文件只读预览；
 * 可编辑项提供「编辑 / 删除」，只读项提供「复制为本地副本」。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SkillDetailSheet(
    skill: SkillConfig,
    onSetEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDuplicateLocal: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val clipboard = LocalClipboardManager.current
    var copied by remember(skill.id) { mutableStateOf(false) }
    var previewResource by remember(skill.id) { mutableStateOf<SkillResource?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.page)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            // 标题行 + 来源标签
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(
                    text = skill.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                StatusBadge(
                    text = skillOriginLabel(skill.origin),
                    accent = skill.isReadOnlyOrigin
                )
                if (skill.isReadOnlyOrigin) {
                    StatusBadge(text = stringResource(R.string.ext_skill_readonly_badge), accent = true)
                }
            }

            if (skill.isReadOnlyOrigin) {
                Text(
                    text = stringResource(R.string.ext_skill_readonly_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // 基本信息
            V2Group(title = stringResource(R.string.ext_skill_detail_basic)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = skill.description.ifBlank { stringResource(R.string.ext_no_description) },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (skill.sourceLabel.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.ext_label_value, stringResource(R.string.ext_skill_detail_source), skill.sourceLabel),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                    Switch(checked = skill.enabled, onCheckedChange = onSetEnabled)
                }
            }

            // 路径触发规则
            if (skill.paths.isNotEmpty()) {
                V2Group(title = stringResource(R.string.ext_skill_detail_paths)) {
                    FlowRow(
                        modifier = Modifier.padding(Spacing.md),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        skill.paths.forEach { pattern ->
                            Surface(
                                shape = RoundedCornerShape(Radius.sm),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = pattern,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 正文内容
            V2Group(title = stringResource(R.string.ext_skill_detail_content)) {
                Column(modifier = Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = {
                                if (runCatching { clipboard.setText(AnnotatedString(skill.content)) }.isSuccess) {
                                    copied = true
                                }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.padding(end = 4.dp)
                            )
                            Text(
                                text = if (copied) {
                                    stringResource(R.string.ext_skill_detail_copied)
                                } else {
                                    stringResource(R.string.ext_skill_detail_copy_content)
                                }
                            )
                        }
                    }
                    Text(
                        text = skill.content.ifBlank { stringResource(R.string.ext_no_description) },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            // 附属脚本与资源
            if (skill.resources.isNotEmpty()) {
                V2Group(title = stringResource(R.string.ext_skill_detail_resources)) {
                    skill.resources.forEachIndexed { idx, res ->
                        if (idx > 0) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        }
                        val isRoleFile = res.path.startsWith(DistributedRoles.AGENT_RESOURCE_DIR) && res.path.endsWith(".md")
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { previewResource = res }
                                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = res.path,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${remember(res.content) { res.content.toByteArray(Charsets.UTF_8).size }} B",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isRoleFile) {
                                StatusBadge(text = stringResource(R.string.ext_skill_role_file_tag), accent = true)
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                }
            }

            // 底部动作区
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                if (skill.isReadOnlyOrigin) {
                    FilledTonalButton(
                        onClick = {
                            onDuplicateLocal()
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.ext_skill_duplicate_local))
                    }
                } else {
                    FilledTonalButton(
                        onClick = {
                            onDismiss()
                            onEdit()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.ext_edit))
                    }
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onDelete()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = stringResource(R.string.common_delete),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
    }

    previewResource?.let { res ->
        AppAlertDialog(
            onDismissRequest = { previewResource = null },
            title = {
                Text(
                    text = res.path,
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = res.content.ifBlank { stringResource(R.string.ext_skill_empty_file) },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
            },
            confirmButton = {
                AppDialogConfirmButton(onClick = { previewResource = null }) {
                    Text(stringResource(R.string.common_close))
                }
            }
        )
    }
}
