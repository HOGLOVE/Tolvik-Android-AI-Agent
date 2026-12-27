package com.mobileagent.ui.settings.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.data.linux.LinuxShim
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.V2SwitchRow
import com.mobileagent.ui.settings.components.CollapsibleSection
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.ui.common.ResponsiveContentFrame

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
                            style = MaterialTheme.typography.bodyLarge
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
                        accent = !ready
                    )
                }
                if (!storageGranted) {
                    TextButton(
                        onClick = {
                            storageLauncher.launch(
                                arrayOf(
                                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                                )
                            )
                        },
                        modifier = Modifier.padding(horizontal = Spacing.md)
                    ) {
                        Text(stringResource(R.string.linux_grant_storage))
                    }
                }
                Row(
                    modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    if (!ready) {
                        TextButton(onClick = onInitialize, enabled = !busy) {
                            Text(stringResource(if (busy) R.string.linux_initializing else R.string.linux_init))
                        }
                    } else {
                        TextButton(onClick = onOpenTerminal, enabled = !busy) {
                            Text(stringResource(R.string.linux_open_terminal))
                        }
                        TextButton(onClick = onSelfCheck, enabled = !busy) {
                            Text(stringResource(R.string.linux_self_check))
                        }
                        TextButton(onClick = onInitialize, enabled = !busy) {
                            Text(stringResource(R.string.linux_rebuild))
                        }
                        TextButton(onClick = onReset, enabled = !busy) {
                            Text(stringResource(R.string.linux_clean))
                        }
                    }
                }
            }

            message?.let {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onDismissMessage) { Text(stringResource(R.string.common_close)) }
                }
            }

            if (ready) {
                V2Group(title = stringResource(R.string.linux_group_presets)) {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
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
        }
            }
    }
}

private fun formatMb(bytes: Long): String = "%.1f MB".format(bytes / 1024.0 / 1024.0)
