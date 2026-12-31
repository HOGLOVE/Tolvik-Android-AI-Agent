package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.device.DeviceStepLabels
import com.mobileagent.device.DeviceSteps
import com.mobileagent.device.ShizukuState
import com.mobileagent.model.DeviceScriptEntity
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.IconPalette
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceAutomationScreen(
    connected: Boolean,
    channelLabel: String?,
    capabilities: List<String>,
    shizukuState: ShizukuState,
    deviceToolEnabled: Boolean,
    deviceVision: Boolean,
    rootChannel: Boolean,
    rootDetected: Boolean,
    rootMessage: String?,
    deviceMessage: String?,
    scriptMessage: String?,
    scripts: List<DeviceScriptEntity>,
    recording: Boolean,
    onToggleDeviceTool: (Boolean) -> Unit,
    onStartRecording: () -> Unit,
    onSaveRecording: (String) -> Unit,
    onCancelRecording: () -> Unit,
    onRunScript: (String) -> Unit,
    onRenameScript: (Long, String) -> Unit,
    onDeleteScript: (Long) -> Unit,
    onRequestShizuku: () -> Unit,
    onToggleDeviceVision: (Boolean) -> Unit,
    onToggleRoot: (Boolean) -> Unit,
    onSelfCheckRoot: () -> Unit,
    onSelfCheckDevice: () -> Unit,
    onBack: () -> Unit
) {
    val saveScriptTitle = stringResource(R.string.dev_save_script)
    val renameScriptTitle = stringResource(R.string.dev_rename_script)
    val stepLabels = DeviceStepLabels(
        tap = stringResource(R.string.devlabel_step_tap),
        longPress = stringResource(R.string.devlabel_step_long_press),
        swipe = stringResource(R.string.devlabel_step_swipe),
        inputText = stringResource(R.string.devlabel_step_input_text),
        key = stringResource(R.string.devlabel_step_key),
        launchApp = stringResource(R.string.devlabel_step_launch_app)
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_device_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                },
                actions = {
                    if (recording) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.padding(end = Spacing.md)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.FiberManualRecord,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(10.dp)
                                )
                                Text(
                                    text = stringResource(R.string.dev_recording_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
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
                    .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
            ) {
                DeviceRiskBanner()

                DeviceStatusGroup(
                    connected = connected,
                    channelLabel = channelLabel,
                    capabilities = capabilities,
                    shizukuState = shizukuState,
                    deviceToolEnabled = deviceToolEnabled,
                    deviceMessage = deviceMessage,
                    onToggleDeviceTool = onToggleDeviceTool,
                    onRequestShizuku = onRequestShizuku,
                    onSelfCheckDevice = onSelfCheckDevice
                )

                DeviceOptionsGroup(
                    rootDetected = rootDetected,
                    rootChannel = rootChannel,
                    rootMessage = rootMessage,
                    deviceVision = deviceVision,
                    onToggleRoot = onToggleRoot,
                    onSelfCheckRoot = onSelfCheckRoot,
                    onToggleDeviceVision = onToggleDeviceVision
                )

                DeviceScriptsSection(
                    scripts = scripts,
                    recording = recording,
                    scriptMessage = scriptMessage,
                    stepLabels = stepLabels,
                    saveScriptTitle = saveScriptTitle,
                    renameScriptTitle = renameScriptTitle,
                    onStartRecording = onStartRecording,
                    onSaveRecording = onSaveRecording,
                    onCancelRecording = onCancelRecording,
                    onRunScript = onRunScript,
                    onRenameScript = onRenameScript,
                    onDeleteScript = onDeleteScript
                )

                Spacer(modifier = Modifier.height(Spacing.xl))
            }
        }
    }
}

@Composable
private fun DeviceRiskBanner() {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.28f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Default.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(18.dp)
            )
            Text(
                text = stringResource(R.string.dev_risk),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun DeviceStatusGroup(
    connected: Boolean,
    channelLabel: String?,
    capabilities: List<String>,
    shizukuState: ShizukuState,
    deviceToolEnabled: Boolean,
    deviceMessage: String?,
    onToggleDeviceTool: (Boolean) -> Unit,
    onRequestShizuku: () -> Unit,
    onSelfCheckDevice: () -> Unit
) {
    val context = LocalContext.current
    val channelReady = !channelLabel.isNullOrBlank()
    val fullyReady = channelReady && deviceToolEnabled

    V2Group(title = stringResource(R.string.dev_status_v2)) {
        // 顶部总览：当前通道 + 就绪状态胶囊
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = Spacing.md)) {
                Text(
                    text = stringResource(
                        R.string.dev_current_channel,
                        channelLabel ?: stringResource(R.string.dev_none)
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
                val listSep = stringResource(R.string.msg_list_sep)
                val subText = when {
                    channelReady && !deviceToolEnabled -> stringResource(R.string.dev_status_need_tool)
                    capabilities.isNotEmpty() -> stringResource(R.string.dev_capabilities, capabilities.joinToString(listSep))
                    else -> stringResource(R.string.dev_status_need_channel)
                }
                Text(
                    text = subText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            StatusBadge(
                text = stringResource(
                    if (fullyReady) R.string.dev_badge_ready else R.string.dev_badge_not_ready
                ),
                positive = fullyReady
            )
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(horizontal = Spacing.lg)
        )

        // 内联 device 工具总开关：无需再跳转「工具与权限」查找
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleDeviceTool(!deviceToolEnabled) }
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = Spacing.md)) {
                Text(
                    text = stringResource(R.string.dev_enable_tool),
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = stringResource(R.string.dev_enable_tool_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Switch(checked = deviceToolEnabled, onCheckedChange = onToggleDeviceTool)
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(horizontal = Spacing.lg)
        )

        // 无障碍服务状态行
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = Spacing.sm)) {
                Text(
                    text = stringResource(R.string.dev_a11y_title),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = stringResource(
                        if (connected) R.string.dev_a11y_state_connected else R.string.dev_a11y_state_disconnected
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (connected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            TextButton(
                onClick = { openAccessibilitySettings(context) }
            ) {
                Text(
                    text = stringResource(
                        if (connected) R.string.dev_a11y_settings_action else R.string.dev_open_a11y_action
                    ),
                    color = if (connected) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.primary
                    }
                )
            }
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(horizontal = Spacing.lg)
        )

        // Shizuku 状态行
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = Spacing.sm)) {
                Text(
                    text = stringResource(R.string.dev_shizuku_status, stringResource(shizukuState.labelRes)),
                    style = MaterialTheme.typography.bodyMedium
                )
                if (shizukuState == ShizukuState.NOT_AVAILABLE) {
                    Text(
                        text = stringResource(R.string.dev_shizuku_missing_v2),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
            if (shizukuState == ShizukuState.NOT_GRANTED) {
                TextButton(onClick = onRequestShizuku) {
                    Text(stringResource(R.string.dev_request_shizuku_v2))
                }
            }
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(horizontal = Spacing.lg)
        )

        // 通道自检操作与就地结果
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onSelfCheckDevice) {
                Text(stringResource(R.string.dev_selfcheck_channel))
            }
        }
        deviceMessage?.let { message ->
            InlineMessageBox(
                text = message,
                modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md)
            )
        }
    }
}

@Composable
private fun StatusBadge(text: String, positive: Boolean) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (positive) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        }
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (positive) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)
        )
    }
}

@Composable
private fun InlineMessageBox(text: String, modifier: Modifier = Modifier) {
    val isError = isDeviceErrorMessage(text)
    val container = if (isError) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
    } else {
        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f)
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }
    Surface(
        shape = RoundedCornerShape(Radius.sm),
        color = container,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Icon(
                imageVector = if (isError) Icons.Default.ErrorOutline else Icons.Default.CheckCircleOutline,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

private fun isDeviceErrorMessage(text: String): Boolean {
    val lower = text.lowercase()
    return lower.contains("失败") ||
        lower.contains("错误") ||
        lower.contains("未检测") ||
        lower.contains("未连接") ||
        lower.contains("不可用") ||
        lower.contains("异常") ||
        lower.contains("failed") ||
        lower.contains("error") ||
        lower.contains("not found") ||
        lower.contains("denied")
}

@Composable
private fun DeviceOptionsGroup(
    rootDetected: Boolean,
    rootChannel: Boolean,
    rootMessage: String?,
    deviceVision: Boolean,
    onToggleRoot: (Boolean) -> Unit,
    onSelfCheckRoot: () -> Unit,
    onToggleDeviceVision: (Boolean) -> Unit
) {
    V2Group(title = stringResource(R.string.dev_group_channels)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleRoot(!rootChannel) }
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = Spacing.md)) {
                Text(stringResource(R.string.dev_prefer_root), style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = if (rootDetected) {
                        stringResource(R.string.dev_root_detected)
                    } else {
                        stringResource(R.string.dev_root_not_detected)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Switch(checked = rootChannel, onCheckedChange = onToggleRoot)
        }
        TextButton(
            onClick = onSelfCheckRoot,
            modifier = Modifier.padding(horizontal = Spacing.md)
        ) {
            Text(stringResource(R.string.dev_selfcheck_root))
        }
        rootMessage?.let { message ->
            InlineMessageBox(
                text = message,
                modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md)
            )
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(horizontal = Spacing.lg)
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleDeviceVision(!deviceVision) }
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = Spacing.md)) {
                Text(stringResource(R.string.dev_screenshot_to_model), style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = stringResource(R.string.dev_screenshot_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Switch(checked = deviceVision, onCheckedChange = onToggleDeviceVision)
        }
    }
}

@Composable
private fun DeviceScriptsSection(
    scripts: List<DeviceScriptEntity>,
    recording: Boolean,
    scriptMessage: String?,
    stepLabels: DeviceStepLabels,
    saveScriptTitle: String,
    renameScriptTitle: String,
    onStartRecording: () -> Unit,
    onSaveRecording: (String) -> Unit,
    onCancelRecording: () -> Unit,
    onRunScript: (String) -> Unit,
    onRenameScript: (Long, String) -> Unit,
    onDeleteScript: (Long) -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(recording) }
    var nameDialog by remember { mutableStateOf<NameDialogState?>(null) }
    var pendingDelete by remember { mutableStateOf<DeviceScriptEntity?>(null) }
    var scriptSearch by rememberSaveable { mutableStateOf("") }

    // 开始录制或外部触发录制时自动展开，避免忘记处于录制状态
    LaunchedEffect(recording) {
        if (recording) expanded = true
    }

    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "devScriptsArrow"
    )
    val summary = when {
        recording -> stringResource(R.string.dev_scripts_summary_recording)
        scripts.isNotEmpty() -> stringResource(R.string.dev_scripts_summary_count, scripts.size)
        else -> stringResource(R.string.dev_scripts_summary_empty)
    }

    V2Group(title = stringResource(R.string.dev_scripts_group)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = Spacing.xl, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = IconPalette.container(),
                modifier = Modifier.size(38.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = IconPalette.onContainer(),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = Spacing.md, end = Spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.dev_scripts_group),
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (recording) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = stringResource(
                    if (expanded) R.string.dev_scripts_collapse else R.string.dev_scripts_expand
                ),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.rotate(arrowRotation)
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    modifier = Modifier.padding(horizontal = Spacing.lg)
                )

                Text(
                    text = stringResource(R.string.dev_recording_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(
                        start = Spacing.lg,
                        end = Spacing.lg,
                        top = Spacing.md
                    )
                )

                if (recording) {
                    Surface(
                        shape = RoundedCornerShape(Radius.md),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                    ) {
                        Column(
                            modifier = Modifier.padding(Spacing.md),
                            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.FiberManualRecord,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = stringResource(R.string.dev_recording_banner_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Button(
                                    onClick = { nameDialog = NameDialogState(saveScriptTitle, "", onSaveRecording) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError
                                    )
                                ) {
                                    Text(stringResource(R.string.dev_stop_and_save))
                                }
                                TextButton(onClick = onCancelRecording) {
                                    Text(stringResource(R.string.dev_cancel_recording))
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.md, vertical = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = onStartRecording) {
                            Text(stringResource(R.string.dev_start_recording))
                        }
                    }
                }

                scriptMessage?.let { message ->
                    InlineMessageBox(
                        text = message,
                        modifier = Modifier.padding(
                            start = Spacing.lg,
                            end = Spacing.lg,
                            bottom = Spacing.sm
                        )
                    )
                }

                if (scripts.isEmpty()) {
                    Text(
                        text = stringResource(R.string.dev_no_scripts_v2),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(
                            start = Spacing.lg,
                            end = Spacing.lg,
                            bottom = Spacing.md
                        )
                    )
                } else {
                    if (scripts.size >= 4) {
                        OutlinedTextField(
                            value = scriptSearch,
                            onValueChange = { scriptSearch = it },
                            placeholder = { Text(stringResource(R.string.dev_script_search_hint)) },
                            singleLine = true,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            trailingIcon = if (scriptSearch.isNotEmpty()) {
                                {
                                    IconButton(onClick = { scriptSearch = "" }) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = stringResource(R.string.dev_script_search_clear),
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            } else null,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg, vertical = Spacing.xs)
                        )
                    }
                    val q = scriptSearch.trim().lowercase()
                    val filteredScripts = remember(scripts, q) {
                        if (q.isEmpty()) scripts
                        else scripts.filter { it.name.lowercase().contains(q) }
                    }
                    if (filteredScripts.isEmpty()) {
                        Text(
                            text = stringResource(R.string.dev_script_search_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)
                        )
                    }
                    filteredScripts.forEach { script ->
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                            modifier = Modifier.padding(horizontal = Spacing.lg)
                        )
                        val steps = remember(script.stepsJson) { DeviceSteps.decode(script.stepsJson) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = Spacing.lg,
                                    end = Spacing.sm,
                                    top = Spacing.sm,
                                    bottom = Spacing.sm
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = Spacing.sm)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                                ) {
                                    Text(
                                        text = script.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(Radius.sm),
                                        color = MaterialTheme.colorScheme.secondaryContainer
                                    ) {
                                        Text(
                                            text = stringResource(R.string.dev_step_count_badge, steps.size),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = stringResource(
                                        R.string.dev_steps_summary,
                                        steps.size,
                                        steps.take(3).joinToString(" → ") { DeviceSteps.describe(it, stepLabels) }
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(onClick = { onRunScript(script.name) }) {
                                Text(stringResource(R.string.dev_replay))
                            }
                            IconButton(
                                onClick = {
                                    nameDialog = NameDialogState(renameScriptTitle, script.name) { newName ->
                                        onRenameScript(script.id, newName)
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = stringResource(R.string.dev_rename),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            IconButton(onClick = { pendingDelete = script }) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = stringResource(R.string.common_delete),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    nameDialog?.let { dialog ->
        ScriptNameDialog(
            state = dialog,
            onDismiss = { nameDialog = null }
        )
    }

    pendingDelete?.let { script ->
        AppAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.dev_delete_script_title)) },
            text = { Text(stringResource(R.string.dev_delete_script_confirm, script.name)) },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        onDeleteScript(script.id)
                        pendingDelete = null
                    }, danger = true) {
                    Text(
                        text = stringResource(R.string.common_delete)
                    )
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

/** 脚本命名弹窗的状态（保存录制与重命名共用）。 */
private data class NameDialogState(
    val title: String,
    val initial: String,
    val onConfirm: (String) -> Unit
)

@Composable
private fun ScriptNameDialog(state: NameDialogState, onDismiss: () -> Unit) {
    var name by remember(state) { mutableStateOf(state.initial) }
    val unnamed = stringResource(R.string.dev_unnamed_script)

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(state.title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.dev_script_name)) },
                singleLine = true
            )
        },
        confirmButton = {
            AppDialogConfirmButton(
                onClick = {
                    state.onConfirm(name.trim().ifBlank { state.initial.ifBlank { unnamed } })
                    onDismiss()
                }
            ) { Text(stringResource(R.string.provider_save)) }
        },
        dismissButton = { AppDialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

private fun openAccessibilitySettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
