package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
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
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.extension.PluginFileEntry
import com.mobileagent.agent.plugin.PluginIntegrity
import com.mobileagent.agent.pluginToolName
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PLUGIN_DYNAMIC
import com.mobileagent.model.PLUGIN_JS
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.pluginProviderId
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 插件详情页（V2Group 风格）：
 * 展示清单元信息、启停/信任/撤销信任、暴露工具与供应商/联网能力、包内文件与只读源码检视，
 * 声明式插件支持在线编辑清单与 HTTP 工具，卸载提供二次确认与影响提示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginDetailScreen(
    plugin: InstalledPlugin?,
    activeProviderId: String,
    preferredReadUrlAdapter: String,
    message: String? = null,
    onDismissMessage: () -> Unit = {},
    onSetEnabled: (InstalledPlugin, Boolean) -> Unit,
    onTrust: (InstalledPlugin) -> Unit,
    onRevokeTrust: (InstalledPlugin) -> Unit,
    onUpdateDeclarative: (String, PluginManifest) -> Unit,
    onOpenPluginUi: (String) -> Unit,
    onOpenProviderDetail: (String) -> Unit,
    onDelete: (String) -> Unit,
    onListFiles: suspend (String) -> List<PluginFileEntry>,
    onReadFile: suspend (String, String) -> Result<String>,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val pluginId = plugin?.manifest?.id
    var files by remember(pluginId) { mutableStateOf<List<PluginFileEntry>>(emptyList()) }
    val latestPluginId by rememberUpdatedState(plugin?.manifest?.id)
    var previewTitle by remember(pluginId) { mutableStateOf<String?>(null) }
    var previewBody by remember(pluginId) { mutableStateOf<String?>(null) }
    var showTrustDialog by rememberSaveable(pluginId) { mutableStateOf(false) }
    var showRevokeDialog by rememberSaveable(pluginId) { mutableStateOf(false) }
    var showUninstallDialog by rememberSaveable(pluginId) { mutableStateOf(false) }
    var editingDeclarative by rememberSaveable(pluginId) { mutableStateOf(false) }

    LaunchedEffect(plugin?.manifest?.id, plugin?.dir, plugin?.manifest) {
        files = if (plugin != null) onListFiles(plugin.manifest.id) else emptyList()
    }

    // lint 误报：value 已在 producer lambda 内赋值（被 withContext/if-else 包裹时检测器漏判）。
    @Suppress("ProduceStateDoesNotAssignValue")
    val dexSha256 by produceState<String?>(initialValue = null, key1 = plugin?.dir) {
        value = if (plugin != null && plugin.manifest.kind == PLUGIN_DYNAMIC && plugin.dir.isNotBlank()) {
            withContext(Dispatchers.IO) {
                val dex = File(plugin.dir, "classes.dex")
                if (dex.isFile) runCatching { PluginIntegrity.sha256(dex) }.getOrNull() else null
            }
        } else {
            null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = plugin?.manifest?.name ?: stringResource(R.string.ext_plugin_detail_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (plugin == null) {
                Placeholder(stringResource(R.string.ext_plugins_empty))
                return@ResponsiveContentFrame
            }

            val manifest = plugin.manifest
            val isCode = manifest.kind != PLUGIN_DECLARATIVE
            val isCurrentProvider = activeProviderId == pluginProviderId(manifest.id)
            val isPreferredWeb = preferredReadUrlAdapter == "plugin:${manifest.id}"

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.page, vertical = Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                message?.let { msg ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onDismissMessage) {
                            Text(stringResource(R.string.common_close))
                        }
                    }
                }

                // 1. 概览与状态
                V2Group(title = stringResource(R.string.ext_plugin_detail_overview)) {
                    Column(
                        modifier = Modifier.padding(Spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${manifest.name} v${manifest.version}",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = stringResource(R.string.ext_label_value, stringResource(R.string.ext_plugin_detail_id), manifest.id),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = plugin.enabled,
                                onCheckedChange = { on ->
                                    if (on && isCode && !plugin.trusted) showTrustDialog = true
                                    else onSetEnabled(plugin, on)
                                }
                            )
                        }
                        if (manifest.description.isNotBlank()) {
                            Text(
                                text = manifest.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            StatusBadge(text = pluginKindText(manifest.kind))
                            if (isCode) {
                                StatusBadge(
                                    text = if (plugin.trusted) {
                                        stringResource(R.string.ext_plugin_detail_trusted)
                                    } else {
                                        stringResource(R.string.ext_plugin_detail_untrusted)
                                    },
                                    accent = !plugin.trusted
                                )
                            }
                        }
                        Text(
                            text = stringResource(
                                R.string.ext_plugin_source,
                                plugin.sourceUrl.ifBlank { stringResource(R.string.ext_plugin_bundled_source) }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val sha = dexSha256
                        if (sha != null) {
                            Text(
                                text = "classes.dex SHA-256: ${sha.take(16)}…",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (isCode) {
                            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                                if (!plugin.trusted) {
                                    FilledTonalButton(onClick = { showTrustDialog = true }) {
                                        Text(stringResource(R.string.ext_confirm_trust))
                                    }
                                } else {
                                    OutlinedButton(onClick = { showRevokeDialog = true }) {
                                        Text(stringResource(R.string.ext_plugin_revoke_trust))
                                    }
                                }
                            }
                        }
                    }
                }

                // 2. 能力与工具
                V2Group(title = stringResource(R.string.ext_plugin_detail_capabilities)) {
                    Column(
                        modifier = Modifier.padding(Spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        manifest.provider?.let { prov ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.ext_plugin_cap_provider),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    Text(
                                        text = prov.displayName.ifBlank { manifest.name },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = { onOpenProviderDetail(pluginProviderId(manifest.id)) }) {
                                    Text(stringResource(R.string.ext_plugin_cap_provider_open))
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        }

                        manifest.web?.takeIf { it.available }?.let { web ->
                            Text(
                                text = stringResource(R.string.ext_label_value, stringResource(R.string.ext_plugin_cap_web), "search=${web.supportsSearch} · readUrl=${web.supportsReadUrl}"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (web.readUrlHosts.isNotEmpty()) {
                                Text(
                                    text = "Hosts: ${web.readUrlHosts.joinToString(", ")}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        }

                        if (manifest.tools.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.ext_plugin_cap_tools, manifest.tools.size),
                                style = MaterialTheme.typography.titleSmall
                            )
                            manifest.tools.forEach { spec ->
                                val hostTool = pluginToolName(manifest.id, spec.name, manifest.toolPrefix)
                                Column(modifier = Modifier.padding(vertical = 2.dp)) {
                                    Text(
                                        text = hostTool,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    Text(
                                        text = "${spec.method} ${spec.url.ifBlank { stringResource(R.string.ext_plugin_tool_no_url) }}" +
                                            spec.description.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = stringResource(R.string.ext_plugin_cap_none),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (manifest.prompt.isNotBlank()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            Text(
                                text = stringResource(R.string.ext_plugin_cap_prompt),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = manifest.prompt.trim(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // 3. 包内文件与只读源码
                V2Group(title = stringResource(R.string.ext_plugin_detail_files)) {
                    if (files.isEmpty()) {
                        Text(
                            text = stringResource(R.string.ext_plugin_files_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(Spacing.lg)
                        )
                    } else {
                        files.forEachIndexed { idx, entry ->
                            if (idx > 0) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = entry.readable) {
                                        val targetPluginId = manifest.id
                                        val targetPath = entry.path
                                        previewTitle = targetPath
                                        previewBody = null
                                        scope.launch {
                                            val loaded = onReadFile(targetPluginId, targetPath).fold(
                                                onSuccess = { it },
                                                onFailure = { it.message ?: it::class.simpleName.orEmpty() }
                                            )
                                            if (latestPluginId == targetPluginId && previewTitle == targetPath) {
                                                previewBody = loaded
                                            }
                                        }
                                    }
                                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entry.path,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = when {
                                            entry.readable -> "${entry.sizeBytes} B"
                                            entry.sensitive -> "${entry.sizeBytes} B · ${stringResource(R.string.ext_plugin_file_sensitive)}"
                                            else -> "${entry.sizeBytes} B · ${stringResource(R.string.ext_plugin_file_too_large)}"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (entry.readable) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.outline
                                    )
                                }
                            }
                        }
                    }
                }

                // 4. 操作区
                V2Group(title = stringResource(R.string.ext_plugin_detail_actions)) {
                    Column(
                        modifier = Modifier.padding(Spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        if (manifest.kind == PLUGIN_DECLARATIVE) {
                            FilledTonalButton(
                                onClick = { editingDeclarative = true },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.ext_plugin_edit_declarative))
                            }
                        } else if (manifest.kind == PLUGIN_JS) {
                            FilledTonalButton(
                                onClick = { onOpenPluginUi(manifest.id) },
                                enabled = plugin.trusted,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.ext_open_ui))
                            }
                        }
                        OutlinedButton(
                            onClick = { showUninstallDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.ext_plugin_uninstall),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            if (showTrustDialog) {
                AppAlertDialog(
                    onDismissRequest = { showTrustDialog = false },
                    title = { Text(stringResource(R.string.ext_trust_dialog_title)) },
                    text = { Text(stringResource(R.string.ext_trust_dialog_message, manifest.name)) },
                    confirmButton = {
                        AppDialogConfirmButton(onClick = { onTrust(plugin); showTrustDialog = false }) {
                            Text(stringResource(R.string.ext_trust_and_enable))
                        }
                    },
                    dismissButton = {
                        AppDialogDismissButton(onClick = { showTrustDialog = false }) {
                            Text(stringResource(R.string.common_cancel))
                        }
                    }
                )
            }

            if (showRevokeDialog) {
                AppAlertDialog(
                    onDismissRequest = { showRevokeDialog = false },
                    title = { Text(stringResource(R.string.ext_plugin_revoke_trust_title, manifest.name)) },
                    text = { Text(stringResource(R.string.ext_plugin_revoke_trust_message)) },
                    confirmButton = {
                        AppDialogConfirmButton(onClick = { onRevokeTrust(plugin); showRevokeDialog = false }, danger = true) {
                            Text(
                                text = stringResource(R.string.ext_plugin_revoke_trust)
                            )
                        }
                    },
                    dismissButton = {
                        AppDialogDismissButton(onClick = { showRevokeDialog = false }) {
                            Text(stringResource(R.string.common_cancel))
                        }
                    }
                )
            }

            if (showUninstallDialog) {
                val msg = buildString {
                    append(stringResource(R.string.ext_plugin_delete_message))
                    if (isCurrentProvider) append("\n\n").append(stringResource(R.string.ext_plugin_delete_impact_provider))
                    if (isPreferredWeb) append("\n\n").append(stringResource(R.string.ext_plugin_delete_impact_web))
                }
                AppAlertDialog(
                    onDismissRequest = { showUninstallDialog = false },
                    title = { Text(stringResource(R.string.ext_plugin_delete_title, manifest.name)) },
                    text = { Text(msg) },
                    confirmButton = {
                        AppDialogConfirmButton(
                            onClick = {
                                showUninstallDialog = false
                                onDelete(manifest.id)
                            }, danger = true) {
                            Text(
                                text = stringResource(R.string.ext_plugin_uninstall)
                            )
                        }
                    },
                    dismissButton = {
                        AppDialogDismissButton(onClick = { showUninstallDialog = false }) {
                            Text(stringResource(R.string.common_cancel))
                        }
                    }
                )
            }

            if (editingDeclarative) {
                DeclarativePluginEditor(
                    manifest = manifest,
                    onSave = { updated ->
                        onUpdateDeclarative(manifest.id, updated)
                        editingDeclarative = false
                    },
                    onCancel = { editingDeclarative = false }
                )
            }

            val activePreviewTitle = previewTitle
            val activePreviewBody = previewBody
            if (activePreviewTitle != null && activePreviewBody != null) {
                AppAlertDialog(
                    onDismissRequest = { previewTitle = null; previewBody = null },
                    title = {
                        Text(
                            text = activePreviewTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontFamily = FontFamily.Monospace
                        )
                    },
                    text = {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 440.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                text = activePreviewBody,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    },
                    confirmButton = {
                        AppDialogConfirmButton(onClick = { previewTitle = null; previewBody = null }) {
                            Text(stringResource(R.string.common_close))
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun pluginKindText(kind: String): String = when (kind) {
    PLUGIN_JS -> stringResource(R.string.ext_kind_js)
    PLUGIN_DYNAMIC -> stringResource(R.string.ext_kind_dynamic)
    else -> stringResource(R.string.ext_kind_declarative)
}
