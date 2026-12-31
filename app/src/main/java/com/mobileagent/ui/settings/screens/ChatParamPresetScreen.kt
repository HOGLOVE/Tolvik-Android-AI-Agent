package com.mobileagent.ui.settings.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.ChatParamPreset
import com.mobileagent.model.ChatParamBindings
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.ChoiceRow
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.settings.V2Group
import androidx.compose.ui.text.font.FontFamily
import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 模型参数预设管理页（WP-3.2）。数据由 ViewModel 持有，本页只负责展示与回传意图。
 * 紧凑卡片式：每个预设一张卡，可直接编辑；底部分区把预设绑定到助手。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatParamPresetScreen(
    presets: List<ChatParamPreset>,
    bindings: ChatParamBindings,
    personas: List<PersonaEntity>,
    newId: () -> String,
    onSave: (ChatParamPreset) -> Unit,
    onDelete: (String) -> Unit,
    onBind: (Long, String?) -> Unit,
    onBack: () -> Unit
) {
    var editing by remember { mutableStateOf<ChatParamPreset?>(null) }
    var pendingDeletePreset by remember { mutableStateOf<ChatParamPreset?>(null) }
    var openBindPersonaId by remember { mutableStateOf<Long?>(null) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.param_preset_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = {
                        editing = ChatParamPreset(id = newId(), name = "")
                    }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.param_preset_add))
                    }
                }
            )
        }
    ) { padding ->
        val currentEditing = editing
        if (currentEditing != null) {
            androidx.compose.runtime.key(currentEditing.id) {
                PresetEditor(
                    preset = currentEditing,
                    onSave = { onSave(it); editing = null },
                    onCancel = { editing = null }
                )
            }
        } else {
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.param_preset_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (presets.isEmpty()) {
                    V2EmptyState(
                        icon = Icons.Default.Info,
                        message = stringResource(R.string.param_preset_empty)
                    )
                }

                presets.forEach { preset ->
                    // 只读绑定关系，用于卡片上的状态徽标；实际切换仍在下方绑定区完成。
                    val boundNames = personas
                        .filter { bindings.byPersona[it.id.toString()] == preset.id }
                        .map { it.name }
                    V2Group(title = preset.name) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
                            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                PresetParamPill(
                                    text = stringResource(R.string.param_preset_pill_temp, preset.temperature.toString()),
                                    monospace = true
                                )
                                PresetParamPill(
                                    text = stringResource(R.string.param_preset_pill_thinking, preset.thinkingLevel)
                                )
                                PresetParamPill(
                                    text = stringResource(R.string.param_preset_pill_verbosity, preset.verbosity)
                                )
                                PresetParamPill(
                                    text = stringResource(R.string.param_preset_pill_perf, preset.perfMode)
                                )
                            }
                            StatusBadge(
                                text = when {
                                    boundNames.isEmpty() -> stringResource(R.string.param_preset_unbound)
                                    boundNames.size == 1 -> boundNames.first()
                                    else -> "${boundNames.first()} +${boundNames.size - 1}"
                                },
                                accent = boundNames.isNotEmpty()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = { editing = preset }) {
                                    Text(stringResource(R.string.param_preset_edit))
                                }
                                TextButton(onClick = { pendingDeletePreset = preset }) {
                                    Text(
                                        text = stringResource(R.string.common_delete),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }

                if (presets.isNotEmpty() && personas.isNotEmpty()) {
                    V2Group(title = stringResource(R.string.param_preset_bind_title)) {
                        personas.forEachIndexed { idx, persona ->
                            if (idx > 0) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = Spacing.lg))
                            }
                            val boundId = bindings.byPersona[persona.id.toString()]
                            val boundName = boundId?.let { id ->
                                presets.firstOrNull { it.id == id }?.name
                            } ?: stringResource(R.string.param_preset_unbound)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = persona.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f)
                                )
                                Box {
                                    TextButton(onClick = { openBindPersonaId = persona.id }) {
                                        Text("$boundName ▾")
                                    }
                                    DropdownMenu(
                                        expanded = openBindPersonaId == persona.id,
                                        onDismissRequest = { openBindPersonaId = null }
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.param_preset_unbound_global)) },
                                            trailingIcon = if (boundId == null) {
                                                { Icon(Icons.Default.Check, contentDescription = null) }
                                            } else null,
                                            onClick = {
                                                openBindPersonaId = null
                                                onBind(persona.id, null)
                                            }
                                        )
                                        presets.forEach { preset ->
                                            DropdownMenuItem(
                                                text = { Text(preset.name) },
                                                trailingIcon = if (boundId == preset.id) {
                                                    { Icon(Icons.Default.Check, contentDescription = null) }
                                                } else null,
                                                onClick = {
                                                    openBindPersonaId = null
                                                    onBind(persona.id, preset.id)
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        } // else
    }

    pendingDeletePreset?.let { target ->
        val boundNames = personas
            .filter { bindings.byPersona[it.id.toString()] == target.id }
            .map { it.name }
        AppAlertDialog(
            onDismissRequest = { pendingDeletePreset = null },
            title = { Text(stringResource(R.string.param_preset_delete_title, target.name)) },
            text = {
                Text(
                    if (boundNames.isNotEmpty()) {
                        stringResource(R.string.param_preset_delete_bound_desc, boundNames.joinToString("、"))
                    } else {
                        stringResource(R.string.param_preset_delete_desc)
                    }
                )
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        pendingDeletePreset = null
                        onDelete(target.id)
                    },
                    danger = true
                ) {
                    Text(stringResource(R.string.common_delete))
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingDeletePreset = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun PresetParamPill(text: String, monospace: Boolean = false) {
    Surface(
        shape = RoundedCornerShape(Radius.sm),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PresetEditor(
    preset: ChatParamPreset,
    onSave: (ChatParamPreset) -> Unit,
    onCancel: () -> Unit
) {
    var name by rememberSaveable(preset.id) { mutableStateOf(preset.name) }
    var temperature by rememberSaveable(preset.id) { mutableStateOf(preset.temperature.toString()) }
    var thinking by rememberSaveable(preset.id) { mutableStateOf(preset.thinkingLevel) }
    var verbosity by rememberSaveable(preset.id) { mutableStateOf(preset.verbosity) }
    var perfMode by rememberSaveable(preset.id) { mutableStateOf(preset.perfMode) }
    val parsedTemperature = temperature.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..2.0 }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.param_preset_edit_title)) },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    TextButton(
                        enabled = parsedTemperature != null,
                        onClick = {
                            val validTemp = parsedTemperature ?: return@TextButton
                            onSave(
                                preset.copy(
                                    name = name.trim(),
                                    temperature = validTemp,
                                    thinkingLevel = thinking,
                                    verbosity = verbosity,
                                    perfMode = perfMode
                                )
                            )
                        }
                    ) { Text(stringResource(R.string.param_preset_save)) }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.param_preset_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = temperature,
                onValueChange = { temperature = it },
                label = { Text(stringResource(R.string.param_preset_temperature)) },
                singleLine = true,
                isError = parsedTemperature == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth()
            )
            ChoiceRow(
                label = stringResource(R.string.thinking_picker_title),
                options = ThinkingLevel.entries.map { it.name to stringResource(it.labelRes) },
                selected = thinking,
                onSelect = { thinking = it }
            )
            ChoiceRow(
                label = stringResource(R.string.param_preset_verbosity),
                options = listOf(
                    "CONCISE" to stringResource(R.string.param_preset_verbosity_concise),
                    "NORMAL" to stringResource(R.string.param_preset_verbosity_normal),
                    "DETAILED" to stringResource(R.string.param_preset_verbosity_detailed)
                ),
                selected = verbosity,
                onSelect = { verbosity = it }
            )
            ChoiceRow(
                label = stringResource(R.string.param_preset_perf),
                options = listOf(
                    "FAST" to stringResource(R.string.param_preset_perf_fast),
                    "GENTLE" to stringResource(R.string.param_preset_perf_gentle),
                    "SLOW" to stringResource(R.string.param_preset_perf_slow)
                ),
                selected = perfMode,
                onSelect = { perfMode = it }
            )
        }
    }
}
