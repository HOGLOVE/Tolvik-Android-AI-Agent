package com.mobileagent.ui.settings.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.ModelOption
import com.mobileagent.model.SttEngine
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.panels.ModelPickerSheet
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Entry
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.V2OptionCard
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun VoiceScreen(
    engine: SttEngine,
    sttModel: String,
    modelOptions: List<ModelOption>,
    currentProviderId: String,
    onSetEngine: (SttEngine) -> Unit,
    onSetModel: (String) -> Unit,
    onOpenProviderConfig: () -> Unit,
    onBack: () -> Unit
) {
    var pickingModel by remember { mutableStateOf(false) }
    val isModelMode = engine == SttEngine.MODEL
    val missingModel = isModelMode && sttModel.isBlank()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_voice_title)) },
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
                Surface(
                    shape = RoundedCornerShape(Radius.md),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.page, vertical = Spacing.sm)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Icon(
                            imageVector = Icons.Default.GraphicEq,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        FlowRow(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.voice_summary_engine,
                                    stringResource(engine.labelRes)
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (isModelMode) {
                                if (sttModel.isNotBlank()) {
                                    Text(
                                        text = stringResource(R.string.voice_summary_model, sttModel),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                } else {
                                    StatusBadge(
                                        text = stringResource(R.string.voice_summary_model_missing),
                                        accent = false
                                    )
                                }
                            }
                        }
                    }
                }

                if (missingModel) {
                    Surface(
                        shape = RoundedCornerShape(Radius.md),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page, vertical = Spacing.xs)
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
                                    text = stringResource(R.string.voice_missing_model_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = stringResource(R.string.voice_missing_model_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                                )
                            }
                            FilledTonalButton(onClick = { pickingModel = true }) {
                                Text(stringResource(R.string.voice_missing_model_action))
                            }
                        }
                    }
                }

                V2Group(title = stringResource(R.string.voice_group_stt)) {
                    // 引擎二选一：带描述的选项卡片，选中态与 onSetEngine 回调保持原样
                    Column(
                        modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SttEngine.entries.forEach { option ->
                            V2OptionCard(
                                title = stringResource(option.labelRes),
                                description = stringResource(option.descriptionRes),
                                selected = engine == option,
                                onClick = { onSetEngine(option) }
                            )
                        }
                    }
                }

                V2Group(title = stringResource(R.string.voice_group_model)) {
                    if (!isModelMode) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg)
                                .padding(top = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StatusBadge(
                                text = stringResource(R.string.voice_model_only_in_model_mode),
                                accent = false
                            )
                        }
                    }
                    Column(modifier = Modifier.alpha(if (isModelMode) 1f else 0.72f)) {
                        V2Entry(
                            icon = Icons.Default.Memory,
                            title = stringResource(R.string.voice_stt_model),
                            subtitle = sttModel.ifBlank { stringResource(R.string.voice_stt_model_unset) },
                            onClick = { pickingModel = true }
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.voice_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp)
                )
            }
        }
    }

    if (pickingModel) {
        ModelPickerSheet(
            currentModel = sttModel,
            options = modelOptions,
            title = stringResource(R.string.voice_group_model),
            allowDefault = false,
            currentProviderId = currentProviderId,
            onSelect = { option ->
                onSetModel(option.model)
                pickingModel = false
            },
            onManage = {
                pickingModel = false
                onOpenProviderConfig()
            },
            onDismiss = { pickingModel = false }
        )
    }
}
