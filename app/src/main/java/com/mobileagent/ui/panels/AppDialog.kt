package com.mobileagent.ui.panels

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mobileagent.ui.theme.LocalSemanticColors
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/** Studio 弹窗语义色调：控制图标徽章与主操作按钮的视觉强调级别。 */
enum class AppDialogTone {
    NEUTRAL,
    ACCENT,
    DANGER
}

private val DialogCornerShape = RoundedCornerShape(24.dp)
private val DialogButtonShape = RoundedCornerShape(Radius.md)
private val DialogInputShape = RoundedCornerShape(Radius.md)
private val DialogBadgeShape = RoundedCornerShape(Radius.md)

@Composable
fun AppDialogSurface(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(usePlatformDefaultWidth = false),
    content: @Composable ColumnScope.() -> Unit
) {
    val effectiveProperties = DialogProperties(
        dismissOnBackPress = properties.dismissOnBackPress,
        dismissOnClickOutside = properties.dismissOnClickOutside,
        securePolicy = properties.securePolicy,
        usePlatformDefaultWidth = false,
        decorFitsSystemWindows = properties.decorFitsSystemWindows
    )
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = effectiveProperties
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 400.dp),
            shape = DialogCornerShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 0.dp,
            shadowElevation = 12.dp,
            border = BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.52f)
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                content = content
            )
        }
    }
}

@Composable
fun AppDialogHeader(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    tone: AppDialogTone = AppDialogTone.NEUTRAL
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        verticalAlignment = Alignment.Top
    ) {
        if (icon != null) {
            AppDialogIconBadge(icon = icon, tone = tone)
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
fun AppDialogIconBadge(
    icon: ImageVector,
    tone: AppDialogTone = AppDialogTone.NEUTRAL,
    modifier: Modifier = Modifier
) {
    val bgColor = when (tone) {
        AppDialogTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.13f)
        AppDialogTone.ACCENT -> MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
        AppDialogTone.DANGER -> MaterialTheme.colorScheme.error.copy(alpha = 0.15f)
    }
    val tintColor = when (tone) {
        AppDialogTone.NEUTRAL -> MaterialTheme.colorScheme.onSurface
        AppDialogTone.ACCENT -> MaterialTheme.colorScheme.primary
        AppDialogTone.DANGER -> MaterialTheme.colorScheme.error
    }
    Box(
        modifier = modifier
            .size(38.dp)
            .clip(DialogBadgeShape)
            .background(bgColor),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tintColor,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
fun AppDialogPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: AppDialogTone = AppDialogTone.ACCENT
) {
    val containerColor = when (tone) {
        AppDialogTone.DANGER -> MaterialTheme.colorScheme.error
        AppDialogTone.ACCENT, AppDialogTone.NEUTRAL -> MaterialTheme.colorScheme.primary
    }
    val contentColor = when (tone) {
        AppDialogTone.DANGER -> MaterialTheme.colorScheme.onError
        AppDialogTone.ACCENT, AppDialogTone.NEUTRAL -> MaterialTheme.colorScheme.onPrimary
    }
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(42.dp),
        shape = DialogButtonShape,
        contentPadding = PaddingValues(horizontal = Spacing.md, vertical = 0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = containerColor.copy(alpha = 0.38f),
            disabledContentColor = contentColor.copy(alpha = 0.6f)
        )
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun AppDialogSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    dangerTinted: Boolean = false
) {
    val bgColor = if (dangerTinted) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val textColor = if (dangerTinted) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val borderColor = if (dangerTinted) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.28f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    }
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(42.dp),
        shape = DialogButtonShape,
        border = BorderStroke(1.dp, borderColor),
        contentPadding = PaddingValues(horizontal = Spacing.md, vertical = 0.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = bgColor,
            contentColor = textColor
        )
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun AppDialogGhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .height(38.dp),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        contentPadding = PaddingValues(horizontal = Spacing.md, vertical = 0.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.primary
        )
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** 统一 Studio 确认弹窗：内置语义徽章、清晰正文层次与等宽主次按钮。 */
@Composable
fun AppConfirmDialog(
    title: String,
    message: String? = null,
    confirmText: String,
    dismissText: String? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    icon: ImageVector? = null,
    tone: AppDialogTone = AppDialogTone.ACCENT,
    confirmEnabled: Boolean = true,
    properties: DialogProperties = DialogProperties(),
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    AppDialogSurface(onDismissRequest = onDismiss, properties = properties) {
        AppDialogHeader(title = title, subtitle = subtitle, icon = icon, tone = tone)
        if (!message.isNullOrBlank()) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (content != null) {
            content()
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!dismissText.isNullOrBlank()) {
                AppDialogSecondaryButton(
                    text = dismissText,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f)
                )
            }
            AppDialogPrimaryButton(
                text = confirmText,
                onClick = onConfirm,
                enabled = confirmEnabled,
                tone = tone,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

/** 统一 Studio 输入弹窗：12dp 圆角输入框、聚焦主色描边与等宽主次按钮。 */
@Composable
fun AppInputDialog(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    confirmText: String,
    dismissText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    label: String? = null,
    placeholder: String? = null,
    supportingText: String? = null,
    isError: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 6,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    icon: ImageVector? = null,
    tone: AppDialogTone = AppDialogTone.NEUTRAL,
    confirmEnabled: Boolean = value.isNotBlank() && !isError,
    properties: DialogProperties = DialogProperties(),
    extraContent: (@Composable ColumnScope.() -> Unit)? = null
) {
    AppDialogSurface(onDismissRequest = onDismiss, properties = properties) {
        AppDialogHeader(title = title, subtitle = subtitle, icon = icon, tone = tone)
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = label?.let { { Text(it) } },
            placeholder = placeholder?.let { { Text(it) } },
            supportingText = supportingText?.let { { Text(it) } },
            isError = isError,
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            shape = DialogInputShape,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
            ),
            modifier = Modifier.fillMaxWidth()
        )
        if (extraContent != null) {
            extraContent()
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AppDialogSecondaryButton(
                text = dismissText,
                onClick = onDismiss,
                modifier = Modifier.weight(1f)
            )
            AppDialogPrimaryButton(
                text = confirmText,
                onClick = onConfirm,
                enabled = confirmEnabled,
                tone = if (tone == AppDialogTone.DANGER) AppDialogTone.DANGER else AppDialogTone.ACCENT,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

/** 统一 Studio 自定义内容弹窗：适用于列表、进度、配置面板等复合场景。 */
@Composable
fun AppCustomDialog(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    icon: ImageVector? = null,
    tone: AppDialogTone = AppDialogTone.NEUTRAL,
    properties: DialogProperties = DialogProperties(),
    body: @Composable ColumnScope.() -> Unit,
    actions: @Composable RowScope.() -> Unit
) {
    AppDialogSurface(onDismissRequest = onDismiss, properties = properties) {
        AppDialogHeader(title = title, subtitle = subtitle, icon = icon, tone = tone)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            content = body
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
            content = actions
        )
    }
}

/**
 * 专用工具权限确认弹窗（用于 ChatScreen 的 pendingConfirmation）：
 * 安全徽章 + 等宽工具标签 + 12dp 圆角红绿高亮 Diff/JSON 预览卡 + 两层防误触按钮区。
 */
@Composable
fun AppPermissionDialog(
    title: String,
    subtitle: String,
    toolName: String,
    previewHeader: String,
    previewContent: String,
    isDiffPreview: Boolean,
    rememberHint: String,
    denyText: String,
    allowOnceText: String,
    allowAlwaysText: String?,
    allowSiteText: String? = null,
    onDeny: () -> Unit,
    onAllowOnce: () -> Unit,
    onAllowAlways: (() -> Unit)? = null,
    onAllowSite: (() -> Unit)? = null
) {
    val semantic = LocalSemanticColors.current
    val codeBg = MaterialTheme.colorScheme.surface
    val codeBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)

    AppDialogSurface(onDismissRequest = onDeny) {
        AppDialogHeader(
            title = title,
            subtitle = subtitle,
            icon = Icons.Filled.Security,
            tone = AppDialogTone.DANGER
        )

        // 工具名风险胶囊
        Surface(
            shape = RoundedCornerShape(Radius.sm),
            color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.28f))
        ) {
            Text(
                text = toolName,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                ),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }

        // 12dp 圆角代码 / Diff 预览卡
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.md))
                .background(codeBg)
                .border(1.dp, codeBorder, RoundedCornerShape(Radius.md))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = previewHeader,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (isDiffPreview) {
                    previewContent.lineSequence().forEach { line ->
                        val isAdd = line.startsWith("+") && !line.startsWith("+++")
                        val isDel = line.startsWith("-") && !line.startsWith("---")
                        val lineBg = when {
                            isAdd -> semantic.success.copy(alpha = 0.14f)
                            isDel -> MaterialTheme.colorScheme.error.copy(alpha = 0.15f)
                            else -> Color.Transparent
                        }
                        val lineColor = when {
                            isAdd -> semantic.success
                            isDel -> MaterialTheme.colorScheme.error
                            line.startsWith("@@") -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = lineColor,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(4.dp))
                                .background(lineBg)
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                } else {
                    Text(
                        text = previewContent,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        Text(
            text = rememberHint,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // 两层防误触按钮区
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AppDialogSecondaryButton(
                    text = denyText,
                    onClick = onDeny,
                    dangerTinted = true,
                    modifier = Modifier.weight(1f)
                )
                AppDialogPrimaryButton(
                    text = allowOnceText,
                    onClick = onAllowOnce,
                    tone = AppDialogTone.ACCENT,
                    modifier = Modifier.weight(1f)
                )
            }
            if (!allowSiteText.isNullOrBlank() && onAllowSite != null) {
                AppDialogGhostButton(
                    text = allowSiteText,
                    onClick = onAllowSite
                )
            }
            if (!allowAlwaysText.isNullOrBlank() && onAllowAlways != null) {
                AppDialogGhostButton(
                    text = allowAlwaysText,
                    onClick = onAllowAlways
                )
            }
        }
    }
}

/**
 * Studio 统一风格 AlertDialog 兼容容器：
 * 保留与 Material 3 AlertDialog 一致的槽位签名，自动应用 24dp 圆角、1dp 描边、
 * surfaceContainerHigh 层次与统一的标题/正文排版，便于存量复合弹窗平滑迁移。
 */
@Composable
fun AppAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties()
) {
    AppDialogSurface(onDismissRequest = onDismissRequest, properties = properties) {
        if (icon != null || title != null) {
            Row(
                modifier = modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (icon != null) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(DialogBadgeShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) {
                            icon()
                        }
                    }
                }
                if (title != null) {
                    Box(modifier = Modifier.weight(1f)) {
                        CompositionLocalProvider(
                            LocalContentColor provides MaterialTheme.colorScheme.onSurface,
                            LocalTextStyle provides MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                        ) {
                            title()
                        }
                    }
                }
            }
        }
        if (text != null) {
            CompositionLocalProvider(
                LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
                LocalTextStyle provides MaterialTheme.typography.bodyMedium
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    text()
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (dismissButton != null) {
                dismissButton()
            }
            confirmButton()
        }
    }
}

/** Studio 填充主按钮（槽位版）：供 AppAlertDialog 的 confirmButton 直接替换 TextButton。 */
@Composable
fun AppDialogConfirmButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    content: @Composable RowScope.() -> Unit
) {
    val containerColor = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val contentColor = if (danger) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(40.dp),
        shape = DialogButtonShape,
        contentPadding = PaddingValues(horizontal = Spacing.lg, vertical = 0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = containerColor.copy(alpha = 0.38f),
            disabledContentColor = contentColor.copy(alpha = 0.6f)
        ),
        content = content
    )
}

/** Studio 次级按钮（槽位版）：供 AppAlertDialog 的 dismissButton 直接替换 TextButton。 */
@Composable
fun AppDialogDismissButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(40.dp),
        shape = DialogButtonShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        contentPadding = PaddingValues(horizontal = Spacing.lg, vertical = 0.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface
        ),
        content = content
    )
}
