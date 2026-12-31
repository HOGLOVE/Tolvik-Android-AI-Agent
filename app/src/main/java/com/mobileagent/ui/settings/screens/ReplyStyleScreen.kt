package com.mobileagent.ui.settings.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.Verbosity
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.common.ResponsiveLayout
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.V2OptionCard
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 回复风格页（v2：由 VerbosityPickerSheet 底部弹层平移为独立页）。
 *
 * 三档卡片化，读写仍走 onSelect → ViewModel.setVerbosity → SettingsStore。
 * 提示按助手预设见「模型参数预设」，两者是两层概念。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReplyStyleScreen(
    current: Verbosity,
    onSelect: (Verbosity) -> Unit,
    onBack: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.verbosity_picker_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(
            modifier = Modifier.fillMaxSize().padding(padding),
            maxWidth = ResponsiveLayout.SETTINGS_CONTENT_MAX_WIDTH_DP.dp
        ) {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                V2Group(title = stringResource(R.string.verbosity_picker_title)) {
                    Column(
                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Verbosity.entries.forEach { level ->
                            val label = verbosityLabel(level)
                            val desc = when (level) {
                                Verbosity.CONCISE -> stringResource(R.string.verbosity_concise_desc)
                                Verbosity.NORMAL -> stringResource(R.string.verbosity_normal_desc)
                                Verbosity.DETAILED -> stringResource(R.string.verbosity_detailed_desc)
                            }
                            V2OptionCard(
                                title = label,
                                description = desc,
                                selected = level == current,
                                onClick = { onSelect(level) }
                            )
                        }
                    }
                }

                V2Group(title = stringResource(R.string.reply_style_preview_group)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                        verticalArrangement = Arrangement.spacedBy(Spacing.md)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(Radius.md),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(Spacing.md),
                                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Person,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.reply_style_preview_user_label),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.reply_style_preview_question),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        AnimatedContent(
                            targetState = current,
                            label = "reply_style_live_preview"
                        ) { level ->
                            val levelLabel = verbosityLabel(level)
                            val previewText = when (level) {
                                Verbosity.CONCISE -> stringResource(R.string.reply_style_preview_concise)
                                Verbosity.NORMAL -> stringResource(R.string.reply_style_preview_normal)
                                Verbosity.DETAILED -> stringResource(R.string.reply_style_preview_detailed)
                            }
                            Surface(
                                shape = RoundedCornerShape(Radius.md),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(Spacing.md),
                                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.AutoAwesome,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.reply_style_preview_ai_label, levelLabel),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Text(
                                        text = previewText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.verbosity_picker_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.xl, vertical = Spacing.md)
                )
                Spacer(Modifier.height(Spacing.lg))
            }
        }
    }
}

@Composable
private fun verbosityLabel(level: Verbosity): String = when (level) {
    Verbosity.CONCISE -> stringResource(R.string.verbosity_concise)
    Verbosity.NORMAL -> stringResource(R.string.verbosity_normal)
    Verbosity.DETAILED -> stringResource(R.string.verbosity_detailed)
}
