package com.mobileagent.ui.update

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.BuildConfig
import com.mobileagent.R
import com.mobileagent.data.update.UpdateInstaller
import com.mobileagent.data.update.UpdateManager
import com.mobileagent.data.update.UpdateUiState
import com.mobileagent.ui.panels.AppConfirmDialog
import com.mobileagent.ui.panels.AppDialogGhostButton
import com.mobileagent.ui.panels.AppDialogHeader
import com.mobileagent.ui.panels.AppDialogPrimaryButton
import com.mobileagent.ui.panels.AppDialogSecondaryButton
import com.mobileagent.ui.panels.AppDialogSurface
import com.mobileagent.ui.panels.AppDialogTone
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import java.io.File
import java.util.Locale

/**
 * 全局更新弹窗宿主（Studio 风格）：挂在 AppRoot 顶层，统一承接启动静默检查与「关于」页手动检查的状态弹窗。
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
            val meta = buildString {
                append("v${BuildConfig.VERSION_NAME} → v${manifest.versionName}")
                if (sizeText.isNotEmpty()) append(" · $sizeText")
            }
            AppDialogSurface(
                onDismissRequest = { if (!manifest.forceUpdate) updateManager.dismiss() },
                properties = DialogProperties(
                    dismissOnBackPress = !manifest.forceUpdate,
                    dismissOnClickOutside = !manifest.forceUpdate
                )
            ) {
                AppDialogHeader(
                    title = stringResource(R.string.update_available_title, manifest.versionName),
                    icon = Icons.Filled.SystemUpdateAlt,
                    tone = AppDialogTone.ACCENT
                )
                Surface(
                    shape = RoundedCornerShape(99.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .clip(RoundedCornerShape(Radius.md))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                            RoundedCornerShape(Radius.md)
                        )
                        .verticalScroll(rememberScrollState())
                        .padding(Spacing.md)
                ) {
                    Text(
                        text = manifest.releaseNotes.ifBlank {
                            stringResource(R.string.update_no_notes)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (!manifest.forceUpdate) {
                            AppDialogSecondaryButton(
                                text = stringResource(R.string.update_action_later),
                                onClick = { updateManager.dismiss() },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        AppDialogPrimaryButton(
                            text = stringResource(R.string.update_action_download),
                            onClick = { updateManager.startDownload(manifest) },
                            tone = AppDialogTone.ACCENT,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (!manifest.forceUpdate) {
                        AppDialogGhostButton(
                            text = stringResource(R.string.update_action_ignore),
                            onClick = { updateManager.ignoreVersion(manifest) }
                        )
                    }
                }
            }
        }

        is UpdateUiState.Downloading -> {
            val progress = if (s.totalBytes > 0L) {
                (s.downloadedBytes.toFloat() / s.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
            AppDialogSurface(
                onDismissRequest = {},
                properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
            ) {
                AppDialogHeader(
                    title = stringResource(R.string.update_downloading_title, s.manifest.versionName),
                    icon = Icons.Filled.Download,
                    tone = AppDialogTone.ACCENT
                )
                Surface(
                    shape = RoundedCornerShape(Radius.md),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Spacing.md),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(99.dp))
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${formatBytes(s.downloadedBytes)} / ${formatBytes(s.totalBytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "${(progress * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(99.dp))
                            )
                            Text(
                                text = formatBytes(s.downloadedBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                AppDialogSecondaryButton(
                    text = stringResource(R.string.update_action_cancel),
                    onClick = { updateManager.cancelDownload() },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        is UpdateUiState.Verifying -> {
            AppDialogSurface(
                onDismissRequest = {},
                properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
            ) {
                AppDialogHeader(
                    title = stringResource(R.string.update_verifying_title),
                    icon = Icons.Filled.VerifiedUser,
                    tone = AppDialogTone.ACCENT
                )
                Column(modifier = Modifier.fillMaxWidth()) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(99.dp))
                    )
                    Spacer(modifier = Modifier.height(Spacing.sm))
                    Text(
                        text = stringResource(R.string.update_verifying_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        is UpdateUiState.ReadyToInstall -> {
            AppConfirmDialog(
                title = stringResource(R.string.update_ready_title, s.manifest.versionName),
                message = stringResource(R.string.update_ready_desc),
                confirmText = stringResource(R.string.update_action_install),
                dismissText = if (!s.manifest.forceUpdate) stringResource(R.string.update_action_later) else null,
                onConfirm = { triggerInstall(s.manifest, s.apkFile) },
                onDismiss = { if (!s.manifest.forceUpdate) updateManager.dismiss() },
                icon = Icons.Filled.SystemUpdateAlt,
                tone = AppDialogTone.ACCENT,
                properties = DialogProperties(
                    dismissOnBackPress = !s.manifest.forceUpdate,
                    dismissOnClickOutside = !s.manifest.forceUpdate
                )
            )
        }

        is UpdateUiState.SignatureMismatch -> {
            AppConfirmDialog(
                title = stringResource(R.string.update_sig_mismatch_title),
                message = s.reason,
                confirmText = stringResource(R.string.update_action_ok),
                onConfirm = { updateManager.dismiss() },
                onDismiss = { updateManager.dismiss() },
                icon = Icons.Filled.Warning,
                tone = AppDialogTone.DANGER
            )
        }

        is UpdateUiState.UpToDate -> {
            if (s.manual) {
                AppConfirmDialog(
                    title = stringResource(R.string.update_up_to_date_title),
                    message = stringResource(R.string.update_up_to_date_desc, s.currentVersion),
                    confirmText = stringResource(R.string.update_action_ok),
                    onConfirm = { updateManager.dismiss() },
                    onDismiss = { updateManager.dismiss() },
                    icon = Icons.Filled.CheckCircle,
                    tone = AppDialogTone.ACCENT
                )
            }
        }

        is UpdateUiState.Error -> {
            if (s.manual) {
                AppConfirmDialog(
                    title = stringResource(R.string.update_error_title),
                    message = s.message,
                    confirmText = stringResource(R.string.update_action_ok),
                    onConfirm = { updateManager.dismiss() },
                    onDismiss = { updateManager.dismiss() },
                    icon = Icons.Filled.ErrorOutline,
                    tone = AppDialogTone.DANGER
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
