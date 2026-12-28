package com.mobileagent.ui.workspace

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFolderUpload
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.MoreVert
import com.mobileagent.ui.settings.V2EmptyState
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.data.workspace.validateLocalWorkspaceName
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.common.rememberImageBytes
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Spacing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceListScreen(
    workspaces: List<WorkspaceItem>,
    activeUri: String,
    activeLocalId: String,
    message: String?,
    onOpenLocal: (String) -> Unit,
    onOpenExternal: (String) -> Unit,
    onActivateLocal: (String) -> Unit,
    onActivateExternal: (String) -> Unit,
    onAddLocal: (String) -> Unit,
    onAddExternal: (android.net.Uri) -> Unit,
    onRenameLocal: (String, String) -> Unit,
    onDeleteLocal: (String, Boolean) -> Unit,
    onRemoveExternal: (String) -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit
) {
    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) onAddExternal(uri)
    }

    val snackbarHostState = remember { SnackbarHostState() }
    var showAddMenu by remember { mutableStateOf(false) }
    var showAddLocalDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<WorkspaceItem?>(null) }
    var deleteTarget by remember { mutableStateOf<WorkspaceItem?>(null) }

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            onDismissMessage()
        }
    }

    val localItems = remember(workspaces) { workspaces.filter { it.uri.isEmpty() } }
    val externalItems = remember(workspaces) { workspaces.filter { it.uri.isNotEmpty() } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.workspace_picker_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { showAddMenu = true }) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.ws_add))
                        }
                        DropdownMenu(
                            expanded = showAddMenu,
                            onDismissRequest = { showAddMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ws_add_local)) },
                                leadingIcon = {
                                    Icon(Icons.Default.CreateNewFolder, contentDescription = null)
                                },
                                onClick = {
                                    showAddMenu = false
                                    showAddLocalDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ws_add_external)) },
                                leadingIcon = {
                                    Icon(Icons.Default.FolderOpen, contentDescription = null)
                                },
                                onClick = {
                                    showAddMenu = false
                                    picker.launch(null)
                                }
                            )
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
            ) {
                if (localItems.isNotEmpty()) {
                    V2Group(title = stringResource(R.string.ws_group_local)) {
                        localItems.forEach { item ->
                            val active = activeUri.isEmpty() && item.localId == activeLocalId
                            WorkspaceItemRow(
                                name = item.name,
                                isLocal = true,
                                active = active,
                                onClick = { onOpenLocal(item.localId) },
                                onSetActive = { onActivateLocal(item.localId) },
                                trailing = {
                                    if (item.isInternal) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.outline
                                        )
                                    } else {
                                        LocalWorkspaceRowMenu(
                                            onRename = { renameTarget = item },
                                            onDelete = { deleteTarget = item }
                                        )
                                    }
                                }
                            )
                            HorizontalDivider(modifier = Modifier.padding(horizontal = Spacing.lg))
                        }
                    }
                }

                if (externalItems.isNotEmpty()) {
                    V2Group(title = stringResource(R.string.ws_group_external)) {
                        externalItems.forEach { item ->
                            val active = item.uri == activeUri
                            WorkspaceItemRow(
                                name = item.name,
                                isLocal = false,
                                active = active,
                                onClick = { onOpenExternal(item.uri) },
                                onSetActive = { onActivateExternal(item.uri) },
                                trailing = {
                                    IconButton(onClick = { onRemoveExternal(item.uri) }) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = stringResource(R.string.ws_remove),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            )
                            HorizontalDivider(modifier = Modifier.padding(horizontal = Spacing.lg))
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.ws_manage_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp)
                )
            }
        }
    }

    if (showAddLocalDialog) {
        AddLocalWorkspaceDialog(
            existingNames = localItems.map { it.name },
            onConfirm = { name ->
                showAddLocalDialog = false
                onAddLocal(name)
            },
            onDismiss = { showAddLocalDialog = false }
        )
    }

    renameTarget?.let { target ->
        RenameLocalWorkspaceDialog(
            currentName = target.name,
            existingNames = localItems.filter { it.localId != target.localId }.map { it.name },
            onConfirm = { name ->
                renameTarget = null
                onRenameLocal(target.localId, name)
            },
            onDismiss = { renameTarget = null }
        )
    }

    deleteTarget?.let { target ->
        DeleteLocalWorkspaceDialog(
            name = target.name,
            onConfirm = { deleteFiles ->
                deleteTarget = null
                onDeleteLocal(target.localId, deleteFiles)
            },
            onDismiss = { deleteTarget = null }
        )
    }
}

@Composable
private fun WorkspaceItemRow(
    name: String,
    isLocal: Boolean,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = Spacing.page, vertical = 14.dp),
    onSetActive: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onSetActive != null) {
            RadioButton(
                selected = active,
                onClick = { if (!active) onSetActive() }
            )
        }
        Icon(
            imageVector = if (isLocal) {
                Icons.Default.Folder
            } else {
                Icons.Default.FolderOpen
            },
            contentDescription = null,
            tint = if (active) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 16.dp)
        ) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (active) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1
            )
            Text(
                text = if (active) stringResource(R.string.provider_in_use) else stringResource(R.string.ws_click_browse),
                style = MaterialTheme.typography.bodySmall,
                color = if (active) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
        trailing?.invoke()
    }
}

@Composable
private fun LocalWorkspaceRowMenu(onRename: () -> Unit, onDelete: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.ws_more))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.ws_rename)) },
                leadingIcon = {
                    Icon(Icons.Default.Edit, contentDescription = null)
                },
                onClick = {
                    expanded = false
                    onRename()
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.common_delete)) },
                leadingIcon = {
                    Icon(Icons.Default.Delete, contentDescription = null)
                },
                onClick = {
                    expanded = false
                    onDelete()
                }
            )
        }
    }
}

/** 添加本地工作区对话框；名称留空表示自动生成，非空时内联校验非法字符与重名。 */
@Composable
internal fun AddLocalWorkspaceDialog(
    existingNames: List<String>,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by rememberSaveable { mutableStateOf("") }
    val nameInvalid = name.isNotBlank() && validateLocalWorkspaceName(name, existingNames).isFailure

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_create_local_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                isError = nameInvalid,
                label = { Text(stringResource(R.string.ws_name_label)) },
                placeholder = { Text(stringResource(R.string.ws_name_placeholder)) },
                supportingText = {
                    Text(
                        if (nameInvalid) {
                            stringResource(R.string.wspick_name_invalid)
                        } else {
                            stringResource(R.string.ws_name_auto_hint)
                        }
                    )
                }
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name) },
                enabled = !nameInvalid
            ) {
                Text(stringResource(R.string.ws_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

@Composable
private fun RenameLocalWorkspaceDialog(
    currentName: String,
    existingNames: List<String>,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember(currentName) { mutableStateOf(currentName) }
    val valid = name.isNotBlank() && validateLocalWorkspaceName(name, existingNames).isSuccess

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_rename)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                isError = name.isNotBlank() && !valid,
                label = { Text(stringResource(R.string.ws_name_label)) }
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name.trim()) },
                enabled = valid
            ) {
                Text(stringResource(R.string.ws_rename))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

@Composable
private fun DeleteLocalWorkspaceDialog(
    name: String,
    onConfirm: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    // 默认勾选：不勾就会只移出列表、目录留成孤儿（应用内无入口找回）
    var deleteFiles by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_delete_title)) },
        text = {
            Column {
                Text(stringResource(R.string.ws_delete_message, name))
                Row(
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .clickable { deleteFiles = !deleteFiles },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = deleteFiles, onCheckedChange = { deleteFiles = it })
                    Text(
                        text = stringResource(R.string.ws_delete_files_option),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(deleteFiles) }) {
                Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceScreen(
    state: WorkspaceUiState,
    onOpenDir: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onSave: () -> Unit,
    onNewFile: (String) -> Unit,
    onDelete: (String) -> Unit,
    onNavigateUp: () -> Unit,
    onContentChange: (String) -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit,
    onPickWorkspace: (android.net.Uri) -> Unit,
    onActivateWorkspace: (String) -> Unit,
    onActivateLocalWorkspace: (String) -> Unit,
    onRemoveWorkspace: (String) -> Unit,
    onClosePreview: () -> Unit,
    /** 打开「改动历史」（1.19.3）。 */
    onOpenHistory: () -> Unit = {}
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showWorkspacePicker by remember { mutableStateOf(false) }
    var pendingLeave by remember { mutableStateOf<(() -> Unit)?>(null) }

    // 有未保存改动时先弹窗确认，避免切换目录/文件时静默丢失编辑
    val guarded: (() -> Unit) -> Unit = { action ->
        if (state.dirty) pendingLeave = action else action()
    }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) onPickWorkspace(uri)
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbarHostState.showSnackbar(it)
            onDismissMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column(
                        modifier = Modifier.clickable { showWorkspacePicker = true }
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (state.currentDir.isBlank()) stringResource(R.string.workspace_picker_title) else state.currentDir,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = if (state.writable) state.locationName else stringResource(R.string.tools_readonly_suffix, state.locationName),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (state.previewPath != null) onClosePreview() else guarded { onBack() }
                        }
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (state.editingPath == null && state.previewPath == null && state.currentDir.isNotBlank()) {
                        IconButton(onClick = { guarded { onNavigateUp() } }) {
                            Icon(Icons.Default.DriveFolderUpload, contentDescription = stringResource(R.string.ws_parent_dir))
                        }
                    }
                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.ws_more))
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ws_add_external)) },
                                leadingIcon = {
                                    Icon(Icons.Default.FolderOpen, contentDescription = null)
                                },
                                onClick = {
                                    showMenu = false
                                    picker.launch(null)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ws_switch)) },
                                leadingIcon = {
                                    Icon(Icons.Default.SwapHoriz, contentDescription = null)
                                },
                                onClick = {
                                    showMenu = false
                                    showWorkspacePicker = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.snap_title)) },
                                leadingIcon = {
                                    Icon(Icons.Default.History, contentDescription = null)
                                },
                                onClick = {
                                    showMenu = false
                                    // 有未保存改动时先确认：跳走会丢掉编辑中的内容
                                    guarded(onOpenHistory)
                                }
                            )
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            if (state.editingPath == null && state.previewPath == null && state.writable) {
                FloatingActionButton(onClick = { guarded { showNewFileDialog = true } }) {
                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.ws_new_file))
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Box(modifier = Modifier.fillMaxSize()) {
            val preview = state.previewPath
            val editing = state.editingPath
            if (preview != null) {
                ImagePreviewPane(path = preview, bytes = state.previewBytes, onClose = onClosePreview)
            } else if (editing != null) {
                EditorPane(
                    path = editing,
                    content = state.editingContent,
                    onContentChange = onContentChange,
                    onSave = onSave
                )
            } else {
                FileList(
                    entries = state.entries,
                    onOpenDir = { guarded { onOpenDir(it) } },
                    onOpenFile = { guarded { onOpenFile(it) } },
                    onDelete = onDelete
                )
            }
        }
        }
    }

    if (showWorkspacePicker) {
        WorkspacePickerDialog(
            workspaces = state.workspaces,
            activeUri = state.browsingUri,
            activeLocalId = state.browsingLocalId,
            onSelect = { item ->
                showWorkspacePicker = false
                guarded {
                    if (item.uri.isNotEmpty()) onActivateWorkspace(item.uri) else onActivateLocalWorkspace(item.localId)
                }
            },
            onRemove = onRemoveWorkspace,
            onAdd = {
                showWorkspacePicker = false
                picker.launch(null)
            },
            onDismiss = { showWorkspacePicker = false }
        )
    }

    if (showNewFileDialog) {
        NewFileDialog(
            onConfirm = { name ->
                showNewFileDialog = false
                onNewFile(name)
            },
            onDismiss = { showNewFileDialog = false }
        )
    }

    pendingLeave?.let { action ->
        AlertDialog(
            onDismissRequest = { pendingLeave = null },
            title = { Text(stringResource(R.string.ws_unsaved_title)) },
            text = { Text(stringResource(R.string.ws_unsaved_message)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingLeave = null
                    action()
                }) { Text(stringResource(R.string.ws_discard)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingLeave = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

@Composable
private fun WorkspacePickerDialog(
    workspaces: List<WorkspaceItem>,
    activeUri: String,
    activeLocalId: String,
    onSelect: (WorkspaceItem) -> Unit,
    onRemove: (String) -> Unit,
    onAdd: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_picker_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                workspaces.forEach { item ->
                    val active = if (item.uri.isEmpty()) {
                        activeUri.isEmpty() && item.localId == activeLocalId
                    } else {
                        item.uri == activeUri
                    }
                    WorkspaceItemRow(
                        name = item.name,
                        isLocal = item.uri.isEmpty(),
                        active = active,
                        onClick = { onSelect(item) },
                        contentPadding = PaddingValues(vertical = 10.dp),
                        trailing = if (item.uri.isNotEmpty()) {
                            {
                                IconButton(onClick = { onRemove(item.uri) }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = stringResource(R.string.ws_remove),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        } else {
                            null
                        }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAdd) { Text(stringResource(R.string.ws_add_external)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
        }
    )
}

@Composable
private fun FileList(
    entries: List<Workspace.Entry>,
    onOpenDir: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onDelete: (String) -> Unit
) {
    if (entries.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            V2EmptyState(
                icon = Icons.Default.FolderOpen,
                message = stringResource(R.string.ws_empty)
            )
        }
        return
    }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(entries, key = { it.path }) { entry ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (entry.isDirectory) "📁 ${entry.name}" else "📄 ${entry.name}",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .weight(1f)
                        .clickable {
                            if (entry.isDirectory) onOpenDir(entry.path) else onOpenFile(entry.path)
                        }
                        .padding(vertical = 10.dp)
                )
                if (!entry.isDirectory) {
                    Text(
                        text = "${entry.size} B",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = { onDelete(entry.path) }) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.common_delete),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun EditorPane(
    path: String,
    content: String,
    onContentChange: (String) -> Unit,
    onSave: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = path,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onSave) {
                Icon(Icons.Default.Edit, contentDescription = null)
                Text(stringResource(R.string.provider_save), modifier = Modifier.padding(start = 4.dp))
            }
        }
        OutlinedTextField(
            value = content,
            onValueChange = onContentChange,
            modifier = Modifier.fillMaxSize(),
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
    }
}

@Composable
private fun ImagePreviewPane(path: String, bytes: ByteArray?, onClose: () -> Unit) {
    val bitmap = rememberImageBytes(bytes)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = path,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
        Spacer(modifier = Modifier.height(12.dp))
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = path,
                modifier = Modifier.fillMaxWidth(),
                contentScale = ContentScale.Fit
            )
        } else {
            Text(
                text = stringResource(R.string.ws_preview_failed),
                style = MaterialTheme.typography.bodyMedium
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onClose) { Text(stringResource(R.string.ws_close_preview)) }
    }
}

@Composable
private fun NewFileDialog(onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_new_file)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.ws_file_name)) },
                placeholder = { Text("notes.md") }
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name.trim()) },
                enabled = name.isNotBlank()
            ) { Text(stringResource(R.string.ws_create)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}
