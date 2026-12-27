package com.mobileagent.ui.panels

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.StoredWorkspace
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.ui.workspace.AddLocalWorkspaceDialog
import com.mobileagent.ui.workspace.WorkspaceOption
import com.mobileagent.ui.workspace.activeWorkspaceBinding
import com.mobileagent.ui.workspace.buildWorkspaceOptions

/**
 * 聊天页工作区选择浮层：内置目录在前，随后本地工作区与外部 SAF 目录。
 * 选中项提交「工作区绑定字符串」（`local:<id>`、外部 uri、`local:`=内置），
 * 由 WorkspaceProvider.activate 统一解析。
 */
@Composable
fun WorkspacePickerSheet(
    localWorkspaces: List<LocalWorkspace>,
    workspaces: List<StoredWorkspace>,
    activeUri: String,
    activeLocalId: String,
    onSelect: (String) -> Unit,
    onAddLocal: (String) -> Unit,
    onAddExternal: () -> Unit,
    onBrowse: () -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit
) {
    var showAddLocal by remember { mutableStateOf(false) }

    AppBottomSheet(onDismiss = onDismiss, maxHeightFraction = 0.65f) {
        SheetTitle(stringResource(R.string.workspace_picker_title))

        val activeBinding = activeWorkspaceBinding(activeUri, activeLocalId)
        val internalName = stringResource(R.string.workspace_picker_internal)
        val (localOptions, externalOptions) = remember(internalName, localWorkspaces, workspaces) {
            val options = buildWorkspaceOptions(
                internalName = internalName,
                locals = localWorkspaces,
                externals = workspaces
            )
            options.partition { it.isLocal }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
        ) {
            SheetGroupHeader(stringResource(R.string.ws_group_local))
            localOptions.forEach { option ->
                WorkspaceRow(option = option, active = option.binding == activeBinding) {
                    onSelect(option.binding)
                }
                HorizontalDivider()
            }

            if (externalOptions.isNotEmpty()) {
                SheetGroupHeader(stringResource(R.string.ws_group_external))
                externalOptions.forEach { option ->
                    WorkspaceRow(option = option, active = option.binding == activeBinding) {
                        onSelect(option.binding)
                    }
                    HorizontalDivider()
                }
            }
        }

        Row(modifier = Modifier.padding(top = Spacing.sm)) {
            TextButton(onClick = { showAddLocal = true }) {
                Text(stringResource(R.string.ws_add_local))
            }
            TextButton(onClick = onAddExternal) {
                Text(stringResource(R.string.ws_add_external))
            }
        }
        Row {
            TextButton(onClick = onBrowse) {
                Text(stringResource(R.string.workspace_picker_browse))
            }
            TextButton(onClick = onManage) {
                Text(stringResource(R.string.workspace_picker_manage))
            }
        }
    }

    if (showAddLocal) {
        AddLocalWorkspaceDialog(
            existingNames = localWorkspaces.map { it.name } + stringResource(R.string.workspace_picker_internal),
            onConfirm = { name ->
                showAddLocal = false
                onAddLocal(name)
            },
            onDismiss = { showAddLocal = false }
        )
    }
}

@Composable
private fun SheetGroupHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = Spacing.md, bottom = Spacing.xs)
    )
}

@Composable
private fun WorkspaceRow(
    option: WorkspaceOption,
    active: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (option.isLocal) Icons.Default.Folder else Icons.Default.FolderOpen,
            contentDescription = null,
            tint = if (active) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(22.dp)
        )
        Text(
            text = option.name,
            style = MaterialTheme.typography.bodyLarge,
            color = if (active) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier
                .weight(1f)
                .padding(start = Spacing.md)
        )
        if (active) {
            Text(
                text = stringResource(R.string.workspace_picker_current),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}
