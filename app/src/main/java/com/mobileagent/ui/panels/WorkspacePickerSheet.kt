package com.mobileagent.ui.panels

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.StoredWorkspace
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.theme.Radius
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
    var query by remember { mutableStateOf("") }
    val trimmedQuery = query.trim().lowercase(java.util.Locale.ROOT)

    AppBottomSheet(onDismiss = onDismiss, maxHeightFraction = 0.68f) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.workspace_picker_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onManage) {
                Text(stringResource(R.string.workspace_picker_manage))
            }
        }

        val activeBinding = activeWorkspaceBinding(activeUri, activeLocalId)
        val internalName = stringResource(R.string.workspace_picker_internal)
        val allOptions = remember(internalName, localWorkspaces, workspaces) {
            buildWorkspaceOptions(
                internalName = internalName,
                locals = localWorkspaces,
                externals = workspaces
            )
        }
        val (localOptions, externalOptions) = remember(allOptions, trimmedQuery) {
            val filtered = if (trimmedQuery.isEmpty()) allOptions
            else allOptions.filter { it.name.lowercase(java.util.Locale.ROOT).contains(trimmedQuery) }
            filtered.partition { it.isLocal }
        }

        if (allOptions.size >= 5) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.ws_search_hint)) },
                leadingIcon = {
                    Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(20.dp))
                },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.mp_search_clear),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(Radius.md),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = Spacing.sm)
            )
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(bottom = Spacing.xs)
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            if (localOptions.isNotEmpty()) {
                SheetGroupHeader(stringResource(R.string.ws_group_local))
                localOptions.forEach { option ->
                    WorkspaceRow(option = option, active = option.binding == activeBinding) {
                        onSelect(option.binding)
                    }
                }
            }

            if (externalOptions.isNotEmpty()) {
                SheetGroupHeader(stringResource(R.string.ws_group_external))
                externalOptions.forEach { option ->
                    WorkspaceRow(option = option, active = option.binding == activeBinding) {
                        onSelect(option.binding)
                    }
                }
            }

            if (trimmedQuery.isNotEmpty() && localOptions.isEmpty() && externalOptions.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Spacing.lg),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Icon(
                        Icons.Default.SearchOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(28.dp)
                    )
                    Text(
                        text = stringResource(R.string.ws_search_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    FilledTonalButton(onClick = { query = "" }) {
                        Text(stringResource(R.string.mp_clear_search))
                    }
                }
            }
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(top = Spacing.sm, bottom = Spacing.sm)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            FilledTonalButton(
                onClick = { showAddLocal = true },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.CreateNewFolder, contentDescription = null, modifier = Modifier.size(16.dp))
                Text(
                    text = stringResource(R.string.ws_add_local),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = Spacing.xs)
                )
            }
            FilledTonalButton(
                onClick = onAddExternal,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                Text(
                    text = stringResource(R.string.ws_add_external),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = Spacing.xs)
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Spacing.xs),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = onBrowse) {
                Text(stringResource(R.string.workspace_picker_browse))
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
        modifier = Modifier.padding(top = Spacing.sm, bottom = Spacing.xs)
    )
}

@Composable
private fun WorkspaceRow(
    option: WorkspaceOption,
    active: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = if (active) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0f)
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.md))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = if (active) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (option.isLocal) Icons.Default.Folder else Icons.Default.FolderOpen,
                        contentDescription = null,
                        tint = if (active) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Text(
                text = option.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                color = if (active) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = Spacing.md)
            )
            if (active) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    StatusBadge(
                        text = stringResource(R.string.workspace_picker_current),
                        accent = true
                    )
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}
