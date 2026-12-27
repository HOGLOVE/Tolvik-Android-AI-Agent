package com.mobileagent.ui.settings.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.ToolInfo
import com.mobileagent.model.AppSettings
import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.ModelOption
import com.mobileagent.model.PERSONA_MEMORY_GLOBAL_ONLY
import com.mobileagent.model.PERSONA_MEMORY_OFF
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.StoredWorkspace
import com.mobileagent.ui.common.LocalImage
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.ui.common.ResponsiveContentFrame

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiAssistantScreen(
    personas: List<PersonaEntity>,
    activeId: Long,
    globalSettings: AppSettings,
    tools: List<ToolInfo>,
    modelOptions: List<ModelOption>,
    workspaces: List<StoredWorkspace>,
    localWorkspaces: List<LocalWorkspace>,
    onSetActive: (Long) -> Unit,
    onAdd: (String, String) -> Unit,
    onUpdate: (PersonaEntity) -> Unit,
    onDelete: (Long) -> Unit,
    onPickAvatar: (PersonaEntity, Uri) -> Unit,
    onApplyGlobal: (AppSettings) -> Unit,
    onToggleTool: (String, Boolean) -> Unit,
    memories: List<MemoryEntity>,
    onAddMemory: (Long, String) -> Unit,
    onDeleteMemory: (Long) -> Unit,
    onOpenParamPresets: (() -> Unit)? = null,
    onBack: () -> Unit
) {
    var detailId by remember { mutableStateOf<Long?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var showDefault by remember { mutableStateOf(false) }

    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val target = personas.firstOrNull { it.id == detailId }
        if (uri != null && target != null) onPickAvatar(target, uri)
    }

    val detail = personas.firstOrNull { it.id == detailId }
    if (detail != null) {
        AssistantDetail(
            persona = detail,
            globalSettings = globalSettings,
            tools = tools,
            modelOptions = modelOptions,
            workspaces = workspaces,
            localWorkspaces = localWorkspaces,
            memories = memories,
            onAddMemory = { content -> onAddMemory(detail.id, content) },
            onDeleteMemory = onDeleteMemory,
            onUpdate = onUpdate,
            onDelete = {
                onDelete(detail.id)
                detailId = null
            },
            onPickAvatar = {
                imagePicker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            onBack = { detailId = null }
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.assistant_picker_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (onOpenParamPresets != null) {
                        TextButton(onClick = onOpenParamPresets) {
                            Text(stringResource(R.string.param_preset_title))
                        }
                    }
                    IconButton(onClick = { showAdd = true }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.asst_new))
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                
                .verticalScroll(rememberScrollState())
        ) {
            V2Group(title = stringResource(R.string.assistant_picker_manage)) {
                Column(
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PersonaRow(
                        name = stringResource(R.string.assistant_picker_default),
                        avatarPath = null,
                        active = activeId < 0,
                        onClick = { onSetActive(-1L) },
                        onOpen = { showDefault = true }
                    )
                    personas.forEach { persona ->
                        val memBadge = when (persona.normalizedMemoryMode()) {
                            PERSONA_MEMORY_OFF -> stringResource(R.string.asst_memory_status_off)
                            PERSONA_MEMORY_GLOBAL_ONLY -> stringResource(R.string.asst_memory_status_global)
                            else -> null
                        }
                        PersonaRow(
                            name = persona.name,
                            avatarPath = persona.avatarPath,
                            active = persona.id == activeId,
                            memoryBadge = memBadge,
                            onClick = { onSetActive(persona.id) },
                            onOpen = { detailId = persona.id }
                        )
                    }
                }
            }

            Text(
                text = stringResource(R.string.asst_list_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(20.dp)
            )
        }
            }
    }

    if (showAdd) {
        PersonaNameDialog(
            title = stringResource(R.string.asst_new_assistant),
            initialName = "",
            onConfirm = { name ->
                onAdd(name, "")
                showAdd = false
            },
            onDismiss = { showAdd = false }
        )
    }

    if (showDefault) {
        GlobalAssistantDetail(
            settings = globalSettings,
            tools = tools,
            modelOptions = modelOptions,
            onApply = onApplyGlobal,
            onToggleTool = onToggleTool,
            onBack = { showDefault = false }
        )
    }
}

@Composable
private fun PersonaRow(
    name: String,
    avatarPath: String?,
    active: Boolean,
    memoryBadge: String? = null,
    onClick: () -> Unit,
    onOpen: (() -> Unit)?
) {
    // 每个助手独立成卡；当前助手用 StatusBadge 显性标记，点击行为与原 Row 一致
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = if (active) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { if (onOpen != null) onOpen() else onClick() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(36.dp),
                contentAlignment = Alignment.Center
            ) {
                if (avatarPath != null) {
                    LocalImage(path = avatarPath, modifier = Modifier.size(36.dp).clip(CircleShape))
                } else {
                    Icon(Icons.Default.Psychology, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                )
                if (memoryBadge != null) {
                    StatusBadge(text = memoryBadge, accent = false)
                }
            }
            if (active) {
                StatusBadge(text = stringResource(R.string.workspace_picker_current), accent = true)
            } else {
                TextButton(onClick = onClick) { Text(stringResource(R.string.asst_set_current)) }
            }
        }
    }
}
