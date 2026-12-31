package com.mobileagent.ui.settings.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.R
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.SCHEDULE_DAILY
import com.mobileagent.model.SCHEDULE_INTERVAL
import com.mobileagent.model.SCHEDULE_WEEKLY
import com.mobileagent.model.ScheduledTaskEntity
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.TASK_TYPE_AI
import com.mobileagent.ui.settings.ChoiceRow
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Card
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Spacing
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import com.mobileagent.ui.theme.LocalSemanticColors
import com.mobileagent.ui.theme.Radius
import com.mobileagent.model.TASK_TYPE_SHELL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduledTasksScreen(
    tasks: List<ScheduledTaskEntity>,
    runs: List<com.mobileagent.model.ScheduledRunEntity> = emptyList(),
    personas: List<PersonaEntity>,
    skills: List<SkillConfig>,
    onSave: (ScheduledTaskEntity) -> Unit,
    onDelete: (Long) -> Unit,
    onToggle: (ScheduledTaskEntity, Boolean) -> Unit,
    onRunNow: (Long) -> Unit,
    onClearHistory: (Long) -> Unit = {},
    onBack: () -> Unit
) {
    var editing by remember { mutableStateOf<ScheduledTaskEntity?>(null) }
    var deletingTask by remember { mutableStateOf<ScheduledTaskEntity?>(null) }
    var showTemplates by remember { mutableStateOf(false) }

    if (showTemplates) {
        TaskTemplatePickerDialog(
            onPick = { template, title, payload ->
                showTemplates = false
                editing = template.applyTo(newTask(), title, payload, System.currentTimeMillis())
            },
            onDismiss = { showTemplates = false }
        )
    }

    editing?.let { current ->
        androidx.compose.runtime.key(current.id) {
            TaskEditor(
                task = current,
                personas = personas,
                skills = skills,
                onSave = { onSave(it); editing = null },
                onCancel = { editing = null }
            )
        }
        return
    }

    val context = LocalContext.current
    val needsPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_scheduled_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = { showTemplates = true }) {
                        Icon(Icons.Default.DateRange, contentDescription = stringResource(R.string.task_template_title))
                    }
                    IconButton(onClick = { editing = newTask() }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.task_add))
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
                val semantic = LocalSemanticColors.current
                val scheme = MaterialTheme.colorScheme
                if (needsPermission) {
                    Surface(
                        color = semantic.warningContainer,
                        contentColor = semantic.warning,
                        shape = RoundedCornerShape(Radius.md),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.task_allow_notification),
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                                Text(stringResource(R.string.task_allow_notification_action))
                            }
                        }
                    }
                }

                V2Group(title = stringResource(R.string.settings_v2_group_automation)) {
                    if (tasks.isEmpty()) {
                        V2EmptyState(
                            icon = Icons.Default.DateRange,
                            message = stringResource(R.string.task_empty)
                        )
                    }

                    val runsByTask = remember(runs) {
                        runs.groupBy { it.taskId }.mapValues { it.value.take(8) }
                    }
                    val locale = Locale.getDefault()
                    val timeFmt = remember(locale) { SimpleDateFormat("MM-dd HH:mm", locale) }
                    tasks.forEach { task ->
                        androidx.compose.runtime.key(task.id) {
                        V2Card(
                            modifier = Modifier
                                .padding(horizontal = Spacing.lg, vertical = Spacing.md)
                        ) {
                            Column(modifier = Modifier.padding(Spacing.lg)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(text = task.title, style = MaterialTheme.typography.bodyLarge)
                                        Text(
                                            text = stringResource(R.string.task_meta, typeLabel(task), scheduleLabel(task)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = scheme.onSurfaceVariant
                                        )
                                    }
                                    StatusBadge(
                                        text = stringResource(
                                            if (task.enabled) R.string.provider_enabled else R.string.provider_disabled
                                        ),
                                        accent = task.enabled
                                    )
                                    Switch(
                                        checked = task.enabled,
                                        onCheckedChange = { onToggle(task, it) },
                                        modifier = Modifier.padding(start = Spacing.sm)
                                    )
                                }
                                if (!task.lastResult.isNullOrBlank()) {
                                    Text(
                                        text = stringResource(R.string.task_last_result, formatTime(task.lastRunAt, timeFmt), task.lastResult),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                        maxLines = 3,
                                        modifier = Modifier.padding(top = Spacing.md)
                                    )
                                }
                                // WP-3.3：任务执行历史（最多展示最近 8 条，按 startedAt 倒序）
                                val taskHistory = runsByTask[task.id].orEmpty()
                                if (taskHistory.isNotEmpty()) {
                                    var historyExpanded by remember(task.id) { mutableStateOf(false) }
                                    TextButton(onClick = { historyExpanded = !historyExpanded }) {
                                        Text(stringResource(R.string.task_history_title, taskHistory.size))
                                    }
                                    AnimatedVisibility(visible = historyExpanded) {
                                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                                            taskHistory.forEach { run ->
                                                Row(
                                                    modifier = Modifier.fillMaxWidth().padding(start = Spacing.sm),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Surface(
                                                        color = if (run.ok) semantic.successContainer else scheme.errorContainer,
                                                        contentColor = if (run.ok) semantic.success else scheme.error,
                                                        shape = RoundedCornerShape(50)
                                                    ) {
                                                        Text(
                                                            text = stringResource(if (run.ok) R.string.task_history_ok else R.string.task_history_fail),
                                                            style = MaterialTheme.typography.labelSmall,
                                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                                        )
                                                    }
                                                    Text(
                                                        text = "${formatTime(run.startedAt, timeFmt)} · ${run.result}",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = if (run.ok) scheme.onSurfaceVariant else scheme.error,
                                                        maxLines = 2,
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                }
                                            }
                                            TextButton(onClick = { onClearHistory(task.id) }) {
                                                Text(stringResource(R.string.task_history_clear))
                                            }
                                        }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                                    TextButton(onClick = { onRunNow(task.id) }) { Text(stringResource(R.string.task_run_now)) }
                                    TextButton(onClick = { editing = task }) { Text(stringResource(R.string.task_edit)) }
                                    TextButton(onClick = { deletingTask = task }) { Text(stringResource(R.string.common_delete)) }
                                }
                            }
                        }
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.task_help_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(Spacing.xl)
                )
            }
        }
    }

    deletingTask?.let { target ->
        AppAlertDialog(
            onDismissRequest = { deletingTask = null },
            title = { Text(stringResource(R.string.task_delete_title)) },
            text = { Text(stringResource(R.string.task_delete_confirm, target.title)) },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        deletingTask = null
                        onDelete(target.id)
                    },
                    danger = true
                ) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { deletingTask = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TaskEditor(
    task: ScheduledTaskEntity,
    personas: List<PersonaEntity>,
    skills: List<SkillConfig>,
    onSave: (ScheduledTaskEntity) -> Unit,
    onCancel: () -> Unit
) {
    var title by rememberSaveable(task.id) { mutableStateOf(task.title) }
    val untitledTask = stringResource(R.string.task_untitled)
    var type by rememberSaveable(task.id) { mutableStateOf(task.type) }
    var payload by rememberSaveable(task.id) { mutableStateOf(task.payload) }
    var personaId by rememberSaveable(task.id) { mutableStateOf(task.personaId) }
    var skillId by rememberSaveable(task.id) { mutableStateOf(task.skillId) }
    var scheduleType by rememberSaveable(task.id) { mutableStateOf(task.scheduleType) }
    var timeText by rememberSaveable(task.id) { mutableStateOf(formatTimeInput(task.hour, task.minute)) }
    var intervalText by rememberSaveable(task.id) { mutableStateOf(task.intervalMinutes.toString()) }
    var weekday by rememberSaveable(task.id) { mutableIntStateOf(task.weekday) }
    var enabled by rememberSaveable(task.id) { mutableStateOf(task.enabled) }
    var showPersonaPicker by remember { mutableStateOf(false) }
    var showSkillPicker by remember { mutableStateOf(false) }

    val personaName = personas.firstOrNull { it.id == personaId }?.name ?: stringResource(R.string.assistant_picker_default)
    val skillName = skillId?.let { id -> skills.firstOrNull { it.id == id }?.name }
        ?: stringResource(R.string.task_skill_none)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (task.id == 0L) R.string.task_new_title else R.string.task_edit_title)) },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    val needsTime = scheduleType == SCHEDULE_DAILY || scheduleType == SCHEDULE_WEEKLY
                    val parsedTime = parseTimeOrNull(timeText)
                    val parsedInterval = intervalText.toIntOrNull()?.takeIf { it in 15..10080 }
                    val intervalValid = scheduleType != SCHEDULE_INTERVAL || parsedInterval != null
                    TextButton(
                        enabled = (!needsTime || parsedTime != null) && intervalValid,
                        onClick = {
                        val (hour, minute) = parsedTime ?: (task.hour to task.minute)
                        onSave(
                            task.copy(
                                title = title.trim().ifBlank { untitledTask },
                                type = type,
                                payload = payload,
                                personaId = if (type == TASK_TYPE_AI) personaId else null,
                                skillId = if (type == TASK_TYPE_AI) skillId else null,
                                scheduleType = scheduleType,
                                hour = hour,
                                minute = minute,
                                intervalMinutes = parsedInterval ?: task.intervalMinutes.coerceIn(15, 10080),
                                weekday = weekday.coerceIn(1, 7),
                                enabled = enabled,
                                createdAt = if (task.createdAt == 0L) System.currentTimeMillis() else task.createdAt,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }) { Text(stringResource(R.string.task_save)) }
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
                value = title,
                onValueChange = { title = it },
                label = { Text(stringResource(R.string.task_field_title)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            ChoiceRow(
                label = stringResource(R.string.task_field_type),
                options = listOf(
                    TASK_TYPE_AI to stringResource(R.string.task_type_ai),
                    TASK_TYPE_SHELL to stringResource(R.string.task_type_shell)
                ),
                selected = type,
                onSelect = { type = it }
            )

            OutlinedTextField(
                value = payload,
                onValueChange = { payload = it },
                label = { Text(stringResource(if (type == TASK_TYPE_AI) R.string.task_field_prompt else R.string.task_field_shell)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 100.dp),
                minLines = 3
            )

            if (type == TASK_TYPE_AI) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showPersonaPicker = true }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.task_field_assistant), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Text(
                        text = personaName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // 引用 Skill：可选，选了就把 SKILL.md 正文作为提示词前缀
                if (skills.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showSkillPicker = true }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(R.string.task_field_skill),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = skillName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            HorizontalDivider()

            ChoiceRow(
                label = stringResource(R.string.task_field_schedule),
                options = listOf(
                    SCHEDULE_DAILY to stringResource(R.string.task_schedule_daily),
                    SCHEDULE_WEEKLY to stringResource(R.string.task_schedule_weekly),
                    SCHEDULE_INTERVAL to stringResource(R.string.task_schedule_interval)
                ),
                selected = scheduleType,
                onSelect = { scheduleType = it }
            )

            if (scheduleType == SCHEDULE_DAILY || scheduleType == SCHEDULE_WEEKLY) {
                OutlinedTextField(
                    value = timeText,
                    onValueChange = { timeText = it },
                    label = { Text(stringResource(R.string.task_field_time)) },
                    isError = parseTimeOrNull(timeText) == null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (scheduleType == SCHEDULE_WEEKLY) {
                ChoiceRow(
                    label = stringResource(R.string.task_field_weekday),
                    options = listOf(
                        "1" to stringResource(R.string.task_weekday_mon),
                        "2" to stringResource(R.string.task_weekday_tue),
                        "3" to stringResource(R.string.task_weekday_wed),
                        "4" to stringResource(R.string.task_weekday_thu),
                        "5" to stringResource(R.string.task_weekday_fri),
                        "6" to stringResource(R.string.task_weekday_sat),
                        "7" to stringResource(R.string.task_weekday_sun)
                    ),
                    selected = weekday.toString(),
                    onSelect = { weekday = it.toIntOrNull() ?: 1 }
                )
            }

            if (scheduleType == SCHEDULE_INTERVAL) {
                val intervalError = intervalText.toIntOrNull()?.let { it !in 15..10080 } ?: true
                OutlinedTextField(
                    value = intervalText,
                    onValueChange = { intervalText = it.filter { c -> c.isDigit() }.take(5) },
                    label = { Text(stringResource(R.string.task_field_interval)) },
                    isError = intervalError,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.task_field_enabled), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
        }
    }

    if (showPersonaPicker) {
        PersonaPickerDialog(
            personas = personas,
            selectedId = personaId,
            onSelect = { personaId = it; showPersonaPicker = false },
            onDismiss = { showPersonaPicker = false }
        )
    }

    if (showSkillPicker) {
        SkillPickerDialog(
            skills = skills,
            selectedId = skillId,
            onSelect = { skillId = it; showSkillPicker = false },
            onDismiss = { showSkillPicker = false }
        )
    }
}

private fun newTask(): ScheduledTaskEntity {
    val now = System.currentTimeMillis()
    return ScheduledTaskEntity(
        title = "",
        type = TASK_TYPE_AI,
        payload = "",
        personaId = null,
        scheduleType = SCHEDULE_DAILY,
        hour = 8,
        minute = 0,
        intervalMinutes = 60,
        enabled = true,
        createdAt = now,
        updatedAt = now
    )
}

@Composable
private fun typeLabel(task: ScheduledTaskEntity): String =
    stringResource(if (task.type == TASK_TYPE_SHELL) R.string.task_type_shell else R.string.task_type_ai)

@Composable
private fun scheduleLabel(task: ScheduledTaskEntity): String = when (task.scheduleType) {
    SCHEDULE_INTERVAL -> stringResource(R.string.task_schedule_every_minutes, task.intervalMinutes)
    SCHEDULE_WEEKLY -> stringResource(
        R.string.task_schedule_weekly_time,
        weekdayLabel(task.weekday),
        stringResource(R.string.task_hour_minute, task.hour, task.minute)
    )
    else -> stringResource(
        R.string.task_schedule_daily_time,
        stringResource(R.string.task_hour_minute, task.hour, task.minute)
    )
}

@Composable
private fun weekdayLabel(weekday: Int): String = when (weekday) {
    2 -> stringResource(R.string.task_weekday_tue)
    3 -> stringResource(R.string.task_weekday_wed)
    4 -> stringResource(R.string.task_weekday_thu)
    5 -> stringResource(R.string.task_weekday_fri)
    6 -> stringResource(R.string.task_weekday_sat)
    7 -> stringResource(R.string.task_weekday_sun)
    else -> stringResource(R.string.task_weekday_mon)
}

internal fun formatTimeInput(hour: Int, minute: Int): String =
    String.format(Locale.US, "%02d:%02d", hour, minute)

internal fun parseTimeOrNull(text: String): Pair<Int, Int>? {
    val parts = text.trim().split(":")
    if (parts.size != 2) return null
    val hour = parts[0].toIntOrNull() ?: return null
    val minute = parts[1].toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return hour to minute
}

private fun formatTime(millis: Long?, formatter: SimpleDateFormat): String {
    if (millis == null || millis <= 0L) return "—"
    return formatter.format(Date(millis))
}
