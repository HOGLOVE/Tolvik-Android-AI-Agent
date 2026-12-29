package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.TaskTemplate
import com.mobileagent.model.TaskTemplates

@Composable
internal fun PersonaPickerDialog(
    personas: List<PersonaEntity>,
    selectedId: Long?,
    onSelect: (Long?) -> Unit,
    onDismiss: () -> Unit
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.task_pick_assistant)) },
        text = {
            Column {
                PersonaOptionRow(stringResource(R.string.assistant_picker_default), selectedId == null) { onSelect(null) }
                personas.forEach { persona ->
                    PersonaOptionRow(persona.name.ifBlank { stringResource(R.string.task_untitled_name) }, selectedId == persona.id) {
                        onSelect(persona.id)
                    }
                }
            }
        },
        confirmButton = {
            AppDialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}
/** Skill 选择弹窗：第一项是「不引用」，其后按名称列出可用的 Skill。 */
@Composable
internal fun SkillPickerDialog(
    skills: List<SkillConfig>,
    selectedId: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.task_pick_skill)) },
        text = {
            Column {
                PersonaOptionRow(stringResource(R.string.task_skill_none), selectedId == null) { onSelect(null) }
                skills.forEach { skill ->
                    PersonaOptionRow(
                        text = skill.name.ifBlank { skill.id },
                        selected = selectedId == skill.id
                    ) { onSelect(skill.id) }
                }
            }
        },
        confirmButton = {
            AppDialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}
@Composable
internal fun PersonaOptionRow(text: String, selected: Boolean, onClick: () -> Unit) {    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        fontFamily = FontFamily.Default,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp)
    )
}

/**
 * 定时任务模板选择弹窗（B3）。
 *
 * 只负责「选哪一个」，套用动作交给调用方：模板里的标题与载荷是资源 id，
 * 必须在 Composable 上下文里用 `stringResource` 解析，故在此处解析后回调。
 * 这样 [TaskTemplate.applyTo] 保持纯函数，可在 JVM 单测里直接验证。
 */
@Composable
internal fun TaskTemplatePickerDialog(
    onPick: (TaskTemplate, title: String, payload: String) -> Unit,
    onDismiss: () -> Unit
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(stringResource(R.string.task_template_title))
                Text(
                    text = stringResource(R.string.task_template_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                TaskTemplates.ALL.forEach { template ->
                    val title = stringResource(template.labelRes)
                    val payload = stringResource(template.payloadRes)
                    PersonaOptionRow(text = title, selected = false) {
                        onPick(template, title, payload)
                    }
                }
            }
        },
        confirmButton = {
            AppDialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}
