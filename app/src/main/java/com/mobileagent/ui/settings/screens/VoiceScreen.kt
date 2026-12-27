package com.mobileagent.ui.settings.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.ModelOption
import com.mobileagent.model.SttEngine
import com.mobileagent.ui.panels.ModelPickerSheet
import com.mobileagent.ui.settings.V2Entry
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.V2OptionCard
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.ui.common.ResponsiveContentFrame

@OptIn(ExperimentalMaterial3Api::class)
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
                V2Entry(
                    icon = Icons.Default.Memory,
                    title = stringResource(R.string.voice_stt_model),
                    subtitle = sttModel.ifBlank { stringResource(R.string.voice_stt_model_unset) },
                    onClick = { pickingModel = true }
                )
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
