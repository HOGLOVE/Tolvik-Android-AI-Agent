package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.tools.sanitizeZipEntryPath
import com.mobileagent.agent.tools.validateSkillResources
import com.mobileagent.model.McpServerConfig
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginToolSpec
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillResource
import com.mobileagent.model.TRANSPORT_HTTP
import com.mobileagent.model.TRANSPORT_STDIO
import com.mobileagent.ui.settings.ChoiceRow
import com.mobileagent.ui.settings.V2Card
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.theme.Spacing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Composable
internal fun Placeholder(text: String) {
    V2EmptyState(
        icon = Icons.Default.Info,
        message = text
    )
}

@Composable
internal fun McpServerEditor(
    server: McpServerConfig,
    onSave: (McpServerConfig) -> Unit,
    onCancel: () -> Unit
) {
    var name by rememberSaveable(server.id) { mutableStateOf(server.name) }
    var transport by rememberSaveable(server.id) { mutableStateOf(server.transport) }
    var url by rememberSaveable(server.id) { mutableStateOf(server.url) }
    var command by rememberSaveable(server.id) { mutableStateOf(server.command) }
    var headers by rememberSaveable(server.id) { mutableStateOf(server.headers) }
    val isStdio = transport == TRANSPORT_STDIO
    AppAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (server.name.isBlank()) stringResource(R.string.ext_add_mcp) else stringResource(R.string.ext_edit_mcp)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.provider_add_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                ChoiceRow(
                    label = stringResource(R.string.ext_label_transport),
                    options = listOf(TRANSPORT_HTTP to "HTTP", TRANSPORT_STDIO to stringResource(R.string.ext_transport_local_stdio)),
                    selected = transport,
                    onSelect = { transport = it }
                )
                if (isStdio) {
                    OutlinedTextField(
                        value = command,
                        onValueChange = { command = it },
                        label = { Text(stringResource(R.string.ext_label_command)) },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text(stringResource(R.string.ext_label_service_url)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = headers,
                        onValueChange = { headers = it },
                        label = { Text(stringResource(R.string.ext_label_headers)) },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            val trimmedUrl = url.trim()
            val trimmedCmd = command.trim()
            val httpUrlValid = runCatching {
                val parsed = java.net.URI(trimmedUrl)
                (parsed.scheme.equals("http", ignoreCase = true) || parsed.scheme.equals("https", ignoreCase = true)) &&
                    !parsed.host.isNullOrBlank()
            }.getOrDefault(false)
            AppDialogConfirmButton(
                onClick = {
                    onSave(
                        server.copy(
                            name = name.trim().ifBlank { trimmedUrl.ifBlank { trimmedCmd } },
                            transport = transport,
                            url = trimmedUrl,
                            command = trimmedCmd,
                            headers = headers
                        )
                    )
                },
                enabled = if (isStdio) trimmedCmd.isNotBlank() else httpUrlValid
            ) { Text(stringResource(R.string.provider_save)) }
        },
        dismissButton = { AppDialogDismissButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) } }
    )
}

/**
 * 技能新建/编辑器：支持名称、描述、路径触发规则（paths）、正文以及附属脚本/配置文件的在线编辑。
 */
@Composable
internal fun SkillEditor(
    skill: SkillConfig,
    isNew: Boolean = false,
    existingNames: Set<String> = emptySet(),
    onSave: (SkillConfig) -> Unit,
    onCancel: () -> Unit
) {
    var name by remember(skill.id) { mutableStateOf(skill.name) }
    var description by remember(skill.id) { mutableStateOf(skill.description) }
    var pathsText by remember(skill.id) { mutableStateOf(skill.paths.joinToString("\n")) }
    var content by remember(skill.id) { mutableStateOf(skill.content) }
    val resources = remember(skill.id) { mutableStateListOf<SkillResource>().apply { addAll(skill.resources) } }

    // 附属文件编辑态：index == -1 表示新增
    var editingResourceIndex by remember { mutableStateOf<Int?>(null) }
    val nameDuplicate = name.trim().let { it.isNotEmpty() && it in existingNames }
    val resourceValidationError by remember(resources) {
        derivedStateOf { validateSkillResources(resources.toList()) }
    }

    AppAlertDialog(
        onDismissRequest = onCancel,
        title = {
            Text(
                if (isNew) stringResource(R.string.ext_skill_create_title)
                else stringResource(R.string.ext_edit_skill)
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.provider_add_name)) },
                    isError = nameDuplicate,
                    supportingText = if (nameDuplicate) {
                        { Text(stringResource(R.string.ext_skill_name_duplicate)) }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(stringResource(R.string.ext_label_description)) },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = pathsText,
                    onValueChange = { pathsText = it },
                    label = { Text(stringResource(R.string.ext_skill_label_paths)) },
                    placeholder = { Text(stringResource(R.string.ext_skill_paths_placeholder)) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text(stringResource(R.string.ext_label_content)) },
                    minLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )

                // 附属脚本/配置文件在线编辑区
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.ext_skill_resources_editor_title, resources.size),
                        style = MaterialTheme.typography.titleSmall
                    )
                    TextButton(onClick = { editingResourceIndex = -1 }) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Text(stringResource(R.string.ext_skill_resources_add))
                    }
                }
                resourceValidationError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (resources.isEmpty()) {
                    Text(
                        text = stringResource(R.string.ext_skill_resources_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    V2Card {
                        resources.forEachIndexed { idx, res ->
                            key(res.path) {
                                val byteSize = remember(res.content) { res.content.toByteArray(Charsets.UTF_8).size }
                                if (idx > 0) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { editingResourceIndex = idx }
                                        .padding(start = Spacing.md, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs),
                                    verticalAlignment = Alignment.CenterVertically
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
                                            text = "$byteSize B",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    IconButton(onClick = { if (idx in resources.indices) resources.removeAt(idx) }) {
                                        Icon(
                                            imageVector = Icons.Default.DeleteOutline,
                                            contentDescription = stringResource(R.string.common_delete),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            AppDialogConfirmButton(
                onClick = {
                    val parsedPaths = pathsText
                        .lineSequence()
                        .flatMap { it.split(',').asSequence() }
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .toList()
                    onSave(
                        skill.copy(
                            name = name.trim(),
                            description = description.trim(),
                            paths = parsedPaths,
                            content = content,
                            resources = resources.toList()
                        )
                    )
                },
                enabled = name.isNotBlank() && !nameDuplicate && resourceValidationError == null
            ) { Text(stringResource(R.string.provider_save)) }
        },
        dismissButton = { AppDialogDismissButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) } }
    )

    editingResourceIndex?.let { idx ->
        val initial = if (idx in resources.indices) resources[idx] else SkillResource("", "")
        val otherPaths = resources.mapIndexedNotNull { i, r ->
            if (i == idx) null else sanitizeZipEntryPath(r.path)
        }.toSet()
        SkillResourceEditorDialog(
            initial = initial,
            isNew = idx !in resources.indices,
            existingPaths = otherPaths,
            onSave = { updated ->
                if (idx in resources.indices) resources[idx] = updated else resources.add(updated)
                editingResourceIndex = null
            },
            onCancel = { editingResourceIndex = null }
        )
    }
}

@Composable
private fun SkillResourceEditorDialog(
    initial: SkillResource,
    isNew: Boolean,
    existingPaths: Set<String> = emptySet(),
    onSave: (SkillResource) -> Unit,
    onCancel: () -> Unit
) {
    var path by rememberSaveable(initial.path) { mutableStateOf(initial.path) }
    var content by rememberSaveable(initial.path) { mutableStateOf(initial.content) }
    val normalizedPath = sanitizeZipEntryPath(path.trim())
    val duplicatePath = normalizedPath != null && normalizedPath in existingPaths
    val duplicateMsg = stringResource(R.string.ext_skill_resource_path_duplicate)
    val error = validateSkillResources(listOf(SkillResource(path.trim(), content)))
        ?: if (duplicatePath) duplicateMsg else null

    AppAlertDialog(
        onDismissRequest = onCancel,
        title = {
            Text(
                if (isNew) stringResource(R.string.ext_skill_resource_add_title)
                else stringResource(R.string.ext_skill_resource_edit_title)
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text(stringResource(R.string.ext_skill_resource_path_label)) },
                    placeholder = { Text(stringResource(R.string.ext_skill_resource_path_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (path.isNotBlank() && error != null) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text(stringResource(R.string.ext_skill_resource_content_label)) },
                    minLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            AppDialogConfirmButton(
                onClick = { onSave(SkillResource(path.trim(), content)) },
                enabled = path.isNotBlank() && error == null
            ) { Text(stringResource(R.string.provider_save)) }
        },
        dismissButton = { AppDialogDismissButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) } }
    )
}

/**
 * 声明式插件清单编辑器：支持编辑名称、描述、工具前缀段、系统提示词以及 HTTP 工具列表。
 * 代码类（JS / Dynamic）插件不可调用此编辑器。
 */
@Composable
internal fun DeclarativePluginEditor(
    manifest: PluginManifest,
    onSave: (PluginManifest) -> Unit,
    onCancel: () -> Unit
) {
    var name by remember(manifest.id) { mutableStateOf(manifest.name) }
    var description by remember(manifest.id) { mutableStateOf(manifest.description) }
    var toolPrefix by remember(manifest.id) { mutableStateOf(manifest.toolPrefix) }
    var prompt by remember(manifest.id) { mutableStateOf(manifest.prompt) }
    val tools = remember(manifest.id) { mutableStateListOf<PluginToolSpec>().apply { addAll(manifest.tools) } }
    var editingToolIndex by remember { mutableStateOf<Int?>(null) }

    AppAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.ext_plugin_edit_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.provider_add_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(stringResource(R.string.ext_label_description)) },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = toolPrefix,
                    onValueChange = { toolPrefix = it },
                    label = { Text(stringResource(R.string.ext_plugin_label_tool_prefix)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text(stringResource(R.string.ext_plugin_label_prompt)) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.ext_plugin_tools_section, tools.size),
                        style = MaterialTheme.typography.titleSmall
                    )
                    TextButton(onClick = { editingToolIndex = -1 }) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Text(stringResource(R.string.ext_plugin_add_tool))
                    }
                }
                if (tools.isNotEmpty()) {
                    V2Card {
                        tools.forEachIndexed { idx, spec ->
                            if (idx > 0) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { editingToolIndex = idx }
                                    .padding(start = Spacing.md, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = spec.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${spec.method} ${spec.url.ifBlank { stringResource(R.string.ext_plugin_tool_no_url) }}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(onClick = { if (idx in tools.indices) tools.removeAt(idx) }) {
                                    Icon(
                                        imageVector = Icons.Default.DeleteOutline,
                                        contentDescription = stringResource(R.string.common_delete),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            AppDialogConfirmButton(
                onClick = {
                    onSave(
                        manifest.copy(
                            name = name.trim(),
                            description = description.trim(),
                            toolPrefix = toolPrefix.trim(),
                            prompt = prompt,
                            tools = tools.toList()
                        )
                    )
                },
                enabled = name.isNotBlank()
            ) { Text(stringResource(R.string.provider_save)) }
        },
        dismissButton = { AppDialogDismissButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) } }
    )

    editingToolIndex?.let { idx ->
        val initial = if (idx in tools.indices) {
            tools[idx]
        } else {
            PluginToolSpec(name = "", parametersJson = """{"type":"object","properties":{}}""")
        }
        val otherToolNames = tools.mapIndexedNotNull { i, t ->
            if (i == idx) null else t.name.trim()
        }.toSet()
        DeclarativeToolEditorDialog(
            initial = initial,
            existingToolNames = otherToolNames,
            onSave = { updated ->
                if (idx in tools.indices) tools[idx] = updated else tools.add(updated)
                editingToolIndex = null
            },
            onCancel = { editingToolIndex = null }
        )
    }
}

private val ALLOWED_HTTP_METHODS = setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD")

@Composable
private fun DeclarativeToolEditorDialog(
    initial: PluginToolSpec,
    existingToolNames: Set<String> = emptySet(),
    onSave: (PluginToolSpec) -> Unit,
    onCancel: () -> Unit
) {
    var name by remember(initial) { mutableStateOf(initial.name) }
    var description by remember(initial) { mutableStateOf(initial.description) }
    var method by remember(initial) { mutableStateOf(initial.method.ifBlank { "GET" }) }
    var url by remember(initial) { mutableStateOf(initial.url) }
    var headers by remember(initial) { mutableStateOf(initial.headers) }
    var bodyTemplate by remember(initial) { mutableStateOf(initial.bodyTemplate) }
    var parametersJson by remember(initial) { mutableStateOf(initial.parametersJson.ifBlank { "{}" }) }

    val nameDuplicate = name.trim().let { it.isNotEmpty() && it in existingToolNames }
    val methodValid = method.trim().uppercase().let { it.isEmpty() || it in ALLOWED_HTTP_METHODS }
    val schemaValid = remember(parametersJson) {
        runCatching { Json.parseToJsonElement(parametersJson) is JsonObject }.getOrDefault(false)
    }

    AppAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.ext_plugin_tool_edit_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.ext_plugin_tool_name)) },
                    isError = nameDuplicate,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(stringResource(R.string.ext_label_description)) },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = method,
                    onValueChange = { method = it.uppercase() },
                    label = { Text(stringResource(R.string.ext_plugin_tool_method)) },
                    isError = !methodValid,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.ext_plugin_tool_url)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = headers,
                    onValueChange = { headers = it },
                    label = { Text(stringResource(R.string.ext_plugin_tool_headers)) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = bodyTemplate,
                    onValueChange = { bodyTemplate = it },
                    label = { Text(stringResource(R.string.ext_plugin_tool_body)) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = parametersJson,
                    onValueChange = { parametersJson = it },
                    label = { Text(stringResource(R.string.ext_plugin_tool_params)) },
                    isError = !schemaValid,
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            AppDialogConfirmButton(
                onClick = {
                    onSave(
                        initial.copy(
                            name = name.trim(),
                            description = description.trim(),
                            method = method.trim().ifBlank { "GET" },
                            url = url.trim(),
                            headers = headers,
                            bodyTemplate = bodyTemplate,
                            parametersJson = parametersJson.trim()
                        )
                    )
                },
                enabled = name.isNotBlank() && !nameDuplicate && methodValid && schemaValid
            ) { Text(stringResource(R.string.provider_save)) }
        },
        dismissButton = { AppDialogDismissButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) } }
    )
}
