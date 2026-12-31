package com.mobileagent.ui.settings.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.data.linux.LinuxShim
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.V2SwitchRow
import com.mobileagent.ui.settings.components.CollapsibleSection
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LinuxScreen(
    ready: Boolean,
    busy: Boolean,
    progress: String?,
    sizeBytes: Long,
    storageGranted: Boolean,
    message: String?,
    compatMode: Boolean,
    shimReady: Boolean,
    onCompatModeChange: (Boolean) -> Unit,
    onInitialize: () -> Unit,
    onReset: () -> Unit,
    onOpenTerminal: () -> Unit,
    onSelfCheck: () -> Unit,
    onInstall: (String) -> Unit,
    onDismissMessage: () -> Unit,
    onStorageChanged: () -> Unit,
    onBack: () -> Unit
) {
    val storageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { onStorageChanged() }

    var confirmRebuild by remember { mutableStateOf(false) }
    var confirmClean by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_linux_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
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
                V2Group(title = stringResource(R.string.linux_group_status)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    busy -> progress ?: stringResource(R.string.linux_initializing)
                                    ready -> stringResource(R.string.linux_ready)
                                    else -> stringResource(R.string.linux_not_initialized)
                                },
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            if (sizeBytes > 0) {
                                Text(
                                    text = stringResource(R.string.linux_size, formatMb(sizeBytes)),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = stringResource(
                                    if (storageGranted) R.string.linux_storage_granted else R.string.linux_storage_denied
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        StatusBadge(
                            text = stringResource(if (ready) R.string.linux_ready else R.string.linux_not_initialized),
                            accent = ready
                        )
                    }

                    if (busy) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg)
                                .padding(bottom = Spacing.md)
                        )
                    }

                    if (!storageGranted) {
                        Surface(
                            shape = RoundedCornerShape(Radius.md),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg)
                                .padding(bottom = Spacing.md)
                        ) {
                            Row(
                                modifier = Modifier.padding(Spacing.md),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.WarningAmber,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.linux_storage_banner_title),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = stringResource(R.string.linux_storage_banner_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                                    )
                                }
                                FilledTonalButton(
                                    onClick = {
                                        storageLauncher.launch(
                                            arrayOf(
                                                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                                            )
                                        )
                                    }
                                ) {
                                    Text(stringResource(R.string.linux_storage_grant_action))
                                }
                            }
                        }
                    }

                    if (!ready) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg)
                                .padding(bottom = Spacing.md)
                        ) {
                            Button(
                                onClick = onInitialize,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(if (busy) R.string.linux_initializing else R.string.linux_init))
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg)
                                .padding(bottom = Spacing.md),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            Button(
                                onClick = onOpenTerminal,
                                enabled = !busy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Terminal,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.linux_open_terminal))
                            }
                            OutlinedButton(
                                onClick = onSelfCheck,
                                enabled = !busy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.HealthAndSafety,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.linux_self_check))
                            }
                        }

                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            modifier = Modifier.padding(horizontal = Spacing.lg)
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            Text(
                                text = stringResource(R.string.linux_danger_section_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                            ) {
                                OutlinedButton(
                                    onClick = { confirmRebuild = true },
                                    enabled = !busy,
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    ),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.RestartAlt,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.linux_rebuild))
                                }
                                OutlinedButton(
                                    onClick = { confirmClean = true },
                                    enabled = !busy,
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    ),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.DeleteOutline,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.linux_clean))
                                }
                            }
                        }
                    }
                }

                message?.let { msg ->
                    val isError = isErrorMessage(msg)
                    val container = if (isError) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.tertiaryContainer
                    }
                    val contentColor = if (isError) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    }
                    Surface(
                        shape = RoundedCornerShape(Radius.md),
                        color = container,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page, vertical = Spacing.sm)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = Spacing.md, top = Spacing.sm, bottom = Spacing.sm, end = Spacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            Icon(
                                imageVector = if (isError) Icons.Default.ErrorOutline else Icons.Default.CheckCircleOutline,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = contentColor,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = onDismissMessage, modifier = Modifier.size(32.dp)) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.common_close),
                                    tint = contentColor,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }

                if (ready) {
                    V2Group(title = stringResource(R.string.linux_group_presets)) {
                        FlowRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            val chipColors = MaterialTheme.colorScheme.surfaceVariant
                            val chipTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                            val chipShape = RoundedCornerShape(Radius.lg)
                            val chipPadding = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)

                            Surface(shape = chipShape, color = chipColors, modifier = Modifier.clickable(enabled = !busy) { onInstall("python") }) {
                                Text("Python 3", style = MaterialTheme.typography.labelLarge, color = chipTextColor, modifier = chipPadding)
                            }
                            Surface(shape = chipShape, color = chipColors, modifier = Modifier.clickable(enabled = !busy) { onInstall("node") }) {
                                Text("Node.js", style = MaterialTheme.typography.labelLarge, color = chipTextColor, modifier = chipPadding)
                            }
                            Surface(shape = chipShape, color = chipColors, modifier = Modifier.clickable(enabled = !busy) { onInstall("git") }) {
                                Text("Git", style = MaterialTheme.typography.labelLarge, color = chipTextColor, modifier = chipPadding)
                            }
                            Surface(shape = chipShape, color = chipColors, modifier = Modifier.clickable(enabled = !busy) { onInstall("all") }) {
                                Text(stringResource(R.string.linux_preset_common), style = MaterialTheme.typography.labelLarge, color = chipTextColor, modifier = chipPadding)
                            }
                        }
                    }
                }

                // 首屏保留状态卡、操作按钮与预设 chips；兼容模式等高级项折叠收纳，入口不删。
                CollapsibleSection(
                    title = stringResource(R.string.linux_group_advanced),
                    expandDescription = stringResource(R.string.linux_advanced_expand),
                    collapseDescription = stringResource(R.string.linux_advanced_collapse)
                ) {
                    V2Group(title = stringResource(R.string.linux_compat_group)) {
                        V2SwitchRow(
                            title = stringResource(R.string.linux_compat_title),
                            subtitle = stringResource(R.string.linux_compat_subtitle),
                            checked = compatMode,
                            onCheckedChange = onCompatModeChange
                        )
                        Text(
                            text = stringResource(
                                if (shimReady) R.string.linux_compat_shim_ready else R.string.linux_compat_shim_missing,
                                LinuxShim.CONTAINER_PATH
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(
                                start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md
                            )
                        )
                    }
                    Column(
                        modifier = Modifier.padding(Spacing.xl),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Text(
                            text = stringResource(R.string.linux_about),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.linux_about_workspace),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.linux_about_targetsdk),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(Spacing.xl))
            }
        }
    }

    if (confirmRebuild) {
        AppAlertDialog(
            onDismissRequest = { confirmRebuild = false },
            icon = { Icon(Icons.Default.RestartAlt, contentDescription = null) },
            title = { Text(stringResource(R.string.linux_rebuild_confirm_title)) },
            text = { Text(stringResource(R.string.linux_rebuild_confirm_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRebuild = false
                        onInitialize()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.linux_rebuild_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRebuild = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (confirmClean) {
        AppAlertDialog(
            onDismissRequest = { confirmClean = false },
            icon = { Icon(Icons.Default.DeleteOutline, contentDescription = null) },
            title = { Text(stringResource(R.string.linux_clean_confirm_title)) },
            text = { Text(stringResource(R.string.linux_clean_confirm_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClean = false
                        onReset()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.linux_clean_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClean = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

private fun isErrorMessage(text: String): Boolean {
    val lower = text.lowercase()
    return lower.contains("失败") ||
        lower.contains("错误") ||
        lower.contains("异常") ||
        lower.contains("存疑") ||
        lower.contains("failed") ||
        lower.contains("error") ||
        lower.contains("doubt")
}

private fun formatMb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
