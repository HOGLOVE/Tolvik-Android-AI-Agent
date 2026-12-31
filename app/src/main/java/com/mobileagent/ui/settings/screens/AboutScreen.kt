package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Feedback
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.BuildConfig
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.browser.BrowserEngine
import com.mobileagent.data.update.UpdateUiState
import com.mobileagent.data.update.UpdateVersionLogic
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.V2SwitchRow
import com.mobileagent.ui.settings.components.SettingsEntry
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

private const val FEEDBACK_GITHUB_URL = "https://github.com/HOGLOVE/tolvik/issues/new/choose"
private const val FEEDBACK_EMAIL = "tolvik.app@outlook.com"

/**
 * 「关于」子页：版本号、自动更新检查、镜像加速、错误日志与意见反馈入口。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    onOpenLogs: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val updateManager = remember(context) { ServiceLocator.from(context).updateManager }
    val updateState by updateManager.state.collectAsStateWithLifecycle()
    val autoCheck by updateManager.autoCheckEnabled.collectAsStateWithLifecycle()
    val mirrorPrefix by updateManager.mirrorPrefix.collectAsStateWithLifecycle()
    var showMirrorDialog by rememberSaveable { mutableStateOf(false) }
    var showFeedbackDialog by rememberSaveable { mutableStateOf(false) }

    val checkSubtitle = when (val s = updateState) {
        is UpdateUiState.Checking -> stringResource(R.string.update_checking_subtitle)
        is UpdateUiState.Available -> stringResource(R.string.update_found_subtitle, s.manifest.versionName)
        is UpdateUiState.Downloading -> stringResource(R.string.update_downloading_title, s.manifest.versionName)
        is UpdateUiState.ReadyToInstall -> stringResource(R.string.update_ready_title, s.manifest.versionName)
        else -> stringResource(R.string.update_check_subtitle, BuildConfig.VERSION_NAME)
    }

    val updateBadge: Pair<String, Boolean>? = when (updateState) {
        is UpdateUiState.Checking -> stringResource(R.string.about_update_badge_checking) to false
        is UpdateUiState.Available -> stringResource(R.string.about_update_badge_available) to true
        is UpdateUiState.Downloading -> stringResource(R.string.about_update_badge_downloading) to true
        is UpdateUiState.Verifying -> stringResource(R.string.about_update_badge_verifying) to false
        is UpdateUiState.ReadyToInstall -> stringResource(R.string.about_update_badge_ready) to true
        is UpdateUiState.UpToDate -> stringResource(R.string.about_update_badge_latest) to false
        else -> null
    }

    val isUpdateBusy = updateState is UpdateUiState.Checking ||
        updateState is UpdateUiState.Downloading ||
        updateState is UpdateUiState.Verifying

    val appName = stringResource(R.string.app_name)
    val copyEnvLabel = stringResource(R.string.about_copy_env_info)
    val copiedEnvMsg = stringResource(R.string.about_copied_env_info)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_group_about)) },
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
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.xl)
            ) {
                Surface(
                    shape = RoundedCornerShape(Radius.md),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = Spacing.lg)
                ) {
                    Column(
                        modifier = Modifier.padding(Spacing.xl),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(64.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(36.dp)
                                )
                            }
                        }
                        Text(
                            text = appName,
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.padding(top = Spacing.md)
                        )
                        Box(modifier = Modifier.padding(top = Spacing.xs)) {
                            StatusBadge(
                                text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                                accent = false
                            )
                        }
                        Row(
                            modifier = Modifier.padding(top = Spacing.md),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val envText = buildString {
                                        append(appName).append(" v").append(BuildConfig.VERSION_NAME)
                                        append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
                                        append("Android ").append(Build.VERSION.RELEASE)
                                        append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
                                        append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                                    }
                                    copyFeedbackToClipboard(context, copyEnvLabel, envText, copiedEnvMsg)
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(copyEnvLabel)
                            }
                            FilledTonalButton(
                                enabled = !isUpdateBusy,
                                onClick = { updateManager.checkForUpdate(manual = true) }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.SystemUpdate,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.about_check_update_action))
                            }
                        }
                    }
                }

                V2Group(title = stringResource(R.string.update_group_title)) {
                    SettingsEntry(
                        icon = Icons.Default.SystemUpdate,
                        title = stringResource(R.string.update_check_title),
                        subtitle = checkSubtitle,
                        trailing = updateBadge?.let { (label, accent) ->
                            { StatusBadge(text = label, accent = accent) }
                        },
                        onClick = { updateManager.checkForUpdate(manual = true) }
                    )
                    V2SwitchRow(
                        title = stringResource(R.string.update_auto_check_title),
                        subtitle = stringResource(R.string.update_auto_check_subtitle),
                        checked = autoCheck,
                        onCheckedChange = { updateManager.setAutoCheckEnabled(it) }
                    )
                    SettingsEntry(
                        icon = Icons.Default.Public,
                        title = stringResource(R.string.update_mirror_title),
                        subtitle = mirrorPrefix.ifBlank { stringResource(R.string.update_mirror_default) },
                        onClick = { showMirrorDialog = true }
                    )
                }

                V2Group(title = stringResource(R.string.settings_group_about)) {
                    SettingsEntry(
                        icon = Icons.Default.Info,
                        title = appName,
                        subtitle = stringResource(R.string.settings_version_subtitle, BuildConfig.VERSION_NAME),
                        onClick = {},
                        onLongClick = { BrowserEngine.debugReveal() }
                    )
                    SettingsEntry(
                        icon = Icons.Default.BugReport,
                        title = stringResource(R.string.settings_logs_title),
                        subtitle = stringResource(R.string.settings_logs_subtitle),
                        onClick = onOpenLogs
                    )
                    SettingsEntry(
                        icon = Icons.Default.Feedback,
                        title = stringResource(R.string.feedback_entry_title),
                        subtitle = stringResource(R.string.feedback_entry_subtitle),
                        onClick = { showFeedbackDialog = true }
                    )
                }
            }
        }
    }

    if (showMirrorDialog) {
        var draft by rememberSaveable(mirrorPrefix) { mutableStateOf(mirrorPrefix) }
        val isInvalidMirror = draft.isNotBlank() && UpdateVersionLogic.normalizeMirrorPrefix(draft).isEmpty()
        AppAlertDialog(
            onDismissRequest = { showMirrorDialog = false },
            title = { Text(stringResource(R.string.update_mirror_title)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.update_mirror_dialog_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = Spacing.sm)
                    )
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = true,
                        isError = isInvalidMirror,
                        supportingText = if (isInvalidMirror) {
                            { Text(stringResource(R.string.update_mirror_invalid_hint)) }
                        } else {
                            null
                        },
                        placeholder = { Text("https://gh-proxy.com/") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                AppDialogConfirmButton(
                    enabled = !isInvalidMirror,
                    onClick = {
                        updateManager.setMirrorPrefix(draft)
                        showMirrorDialog = false
                    }
                ) {
                    Text(stringResource(R.string.common_save))
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { showMirrorDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showFeedbackDialog) {
        val githubTitle = stringResource(R.string.feedback_copy_github_title)
        val emailTitle = stringResource(R.string.feedback_copy_email_title)
        val copiedGithubMsg = stringResource(R.string.feedback_copied_github)
        val copiedEmailMsg = stringResource(R.string.feedback_copied_email)
        AppAlertDialog(
            onDismissRequest = { showFeedbackDialog = false },
            title = { Text(stringResource(R.string.feedback_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(
                        text = stringResource(R.string.feedback_dialog_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FeedbackCopyOption(
                        icon = Icons.Default.Public,
                        title = githubTitle,
                        value = FEEDBACK_GITHUB_URL,
                        onClick = {
                            copyFeedbackToClipboard(context, githubTitle, FEEDBACK_GITHUB_URL, copiedGithubMsg)
                            showFeedbackDialog = false
                        }
                    )
                    FeedbackCopyOption(
                        icon = Icons.Default.Email,
                        title = emailTitle,
                        value = FEEDBACK_EMAIL,
                        onClick = {
                            copyFeedbackToClipboard(context, emailTitle, FEEDBACK_EMAIL, copiedEmailMsg)
                            showFeedbackDialog = false
                        }
                    )
                }
            },
            confirmButton = {
                AppDialogConfirmButton(onClick = { showFeedbackDialog = false }) {
                    Text(stringResource(R.string.feedback_dialog_close))
                }
            }
        )
    }
}

@Composable
private fun FeedbackCopyOption(
    icon: ImageVector,
    title: String,
    value: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(Radius.sm),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

private fun copyFeedbackToClipboard(
    context: Context,
    label: String,
    text: String,
    toastMessage: String
) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val copied = runCatching {
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }.isSuccess
    if (copied) {
        Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
    }
}
