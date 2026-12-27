package com.mobileagent.ui.update

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.BuildConfig
import com.mobileagent.R
import com.mobileagent.data.update.UpdateInstaller
import com.mobileagent.data.update.UpdateManager
import com.mobileagent.data.update.UpdateUiState
import java.io.File
import java.util.Locale

/**
 * 全局更新弹窗宿主：挂在 AppRoot 顶层，统一承接启动静默检查与「关于」页手动检查的状态弹窗。
 */
@Composable
fun UpdateDialogHost(updateManager: UpdateManager) {
    val state by updateManager.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var pendingInstallFile by remember { mutableStateOf<File?>(null) }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        val file = pendingInstallFile
        pendingInstallFile = null
        if (file != null && UpdateInstaller.canRequestPackageInstalls(context)) {
            updateManager.clearPendingInstall()
            launchInstallerSafely(context, file)
        } else if (file != null) {
            updateManager.clearPendingInstall()
            Toast.makeText(
                context,
                context.getString(R.string.update_permission_denied),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun triggerInstall(manifest: com.mobileagent.data.update.UpdateManifest, apkFile: File) {
        if (UpdateInstaller.canRequestPackageInstalls(context)) {
            updateManager.clearPendingInstall()
            launchInstallerSafely(context, apkFile)
        } else {
            pendingInstallFile = apkFile
            updateManager.markPendingInstall(manifest, apkFile)
            runCatching {
                unknownSourcesLauncher.launch(UpdateInstaller.unknownSourcesSettingsIntent(context))
            }.onFailure {
                pendingInstallFile = null
                updateManager.clearPendingInstall()
                Toast.makeText(
                    context,
                    context.getString(R.string.update_permission_denied),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    when (val s = state) {
        is UpdateUiState.Available -> {
            val manifest = s.manifest
            val sizeText = if (manifest.apkSize > 0L) formatBytes(manifest.apkSize) else ""
            AlertDialog(
                onDismissRequest = { if (!manifest.forceUpdate) updateManager.dismiss() },
                title = {
                    Text(stringResource(R.string.update_available_title, manifest.versionName))
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 280.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val meta = buildString {
                            append("v${BuildConfig.VERSION_NAME} → v${manifest.versionName}")
                            if (sizeText.isNotEmpty()) append(" · $sizeText")
                        }
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = manifest.releaseNotes.ifBlank {
                                stringResource(R.string.update_no_notes)
                            },
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { updateManager.startDownload(manifest) }) {
                        Text(stringResource(R.string.update_action_download))
                    }
                },
                dismissButton = {
                    if (!manifest.forceUpdate) {
                        Row {
                            TextButton(onClick = { updateManager.ignoreVersion(manifest) }) {
                                Text(stringResource(R.string.update_action_ignore))
                            }
                            TextButton(onClick = { updateManager.dismiss() }) {
                                Text(stringResource(R.string.update_action_later))
                            }
                        }
                    }
                }
            )
        }

        is UpdateUiState.Downloading -> {
            val progress = if (s.totalBytes > 0L) {
                (s.downloadedBytes.toFloat() / s.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.update_downloading_title, s.manifest.versionName)) },
                text = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "${(progress * 100).toInt()}% · ${formatBytes(s.downloadedBytes)} / ${formatBytes(s.totalBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = formatBytes(s.downloadedBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { updateManager.cancelDownload() }) {
                        Text(stringResource(R.string.update_action_cancel))
                    }
                }
            )
        }

        is UpdateUiState.Verifying -> {
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.update_verifying_title)) },
                text = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.update_verifying_desc),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                },
                confirmButton = {}
            )
        }

        is UpdateUiState.ReadyToInstall -> {
            AlertDialog(
                onDismissRequest = { if (!s.manifest.forceUpdate) updateManager.dismiss() },
                title = { Text(stringResource(R.string.update_ready_title, s.manifest.versionName)) },
                text = {
                    Text(
                        text = stringResource(R.string.update_ready_desc),
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                confirmButton = {
                    TextButton(onClick = { triggerInstall(s.manifest, s.apkFile) }) {
                        Text(stringResource(R.string.update_action_install))
                    }
                },
                dismissButton = {
                    if (!s.manifest.forceUpdate) {
                        TextButton(onClick = { updateManager.dismiss() }) {
                            Text(stringResource(R.string.update_action_later))
                        }
                    }
                }
            )
        }

        is UpdateUiState.SignatureMismatch -> {
            AlertDialog(
                onDismissRequest = { updateManager.dismiss() },
                title = { Text(stringResource(R.string.update_sig_mismatch_title)) },
                text = { Text(text = s.reason, style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    TextButton(onClick = { updateManager.dismiss() }) {
                        Text(stringResource(R.string.update_action_ok))
                    }
                }
            )
        }

        is UpdateUiState.UpToDate -> {
            if (s.manual) {
                AlertDialog(
                    onDismissRequest = { updateManager.dismiss() },
                    title = { Text(stringResource(R.string.update_up_to_date_title)) },
                    text = {
                        Text(
                            text = stringResource(R.string.update_up_to_date_desc, s.currentVersion),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { updateManager.dismiss() }) {
                            Text(stringResource(R.string.update_action_ok))
                        }
                    }
                )
            }
        }

        is UpdateUiState.Error -> {
            if (s.manual) {
                AlertDialog(
                    onDismissRequest = { updateManager.dismiss() },
                    title = { Text(stringResource(R.string.update_error_title)) },
                    text = { Text(text = s.message, style = MaterialTheme.typography.bodyMedium) },
                    confirmButton = {
                        TextButton(onClick = { updateManager.dismiss() }) {
                            Text(stringResource(R.string.update_action_ok))
                        }
                    }
                )
            }
        }

        UpdateUiState.Idle,
        is UpdateUiState.Checking -> Unit
    }
}

private fun launchInstallerSafely(context: Context, apkFile: File) {
    runCatching {
        context.startActivity(UpdateInstaller.installApkIntent(context, apkFile))
    }.onFailure { e ->
        Toast.makeText(
            context,
            context.getString(R.string.update_install_launch_failed, e.message ?: ""),
            Toast.LENGTH_LONG
        ).show()
    }
}

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}
