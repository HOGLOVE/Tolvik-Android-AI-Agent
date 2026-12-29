package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import com.mobileagent.ui.settings.V2Card

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.AppSettings
import com.mobileagent.model.pluginIdFromProviderId
import com.mobileagent.model.providerDisplayName
import com.mobileagent.model.resolveProviderSlot
import com.mobileagent.ui.settings.ModelTestResult
import com.mobileagent.ui.common.ResponsiveContentFrame

/**
 * 插件供应商详情页：与 HTTP 供应商详情分开。
 *
 * 这里不出现 apiKey / baseUrl——那些是插件自己的事。
 * 宿主提供打开插件配置（账号管理）、启停，以及与普通供应商共用的模型管理和测试。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginProviderDetailScreen(
    state: AppSettings,
    /** 这一页展示的供应商 id；与全局当前供应商解耦，进入页面不再改变当前模型。 */
    providerId: String,
    fetchingModels: Boolean,
    fetchedModels: List<String>,
    fetchError: String?,
    testState: ModelTestResult?,
    onOpenPluginUi: (String) -> Unit,
    onFetchModels: () -> Unit,
    onSaveModels: (List<String>) -> Unit,
    onAddModel: (String) -> Unit,
    onRemoveModel: (String) -> Unit,
    onSelectModel: (String) -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onTestConnection: () -> Unit,
    /** 显式把这一页的供应商设为当前（唯一会改写全局槽位的入口）。 */
    onSetCurrent: () -> Unit,
    /** 插件已卸载/不可用时允许删除该残留插件供应商。 */
    onDeleteProvider: (() -> Unit)? = null,
    onBack: () -> Unit
) {
    val pluginId = pluginIdFromProviderId(providerId)
    val config = state.providerConfigs.firstOrNull { it.providerId == providerId }
    val enabled = config?.enabled ?: true
    val pluginAvailable = config?.pluginAvailable == true
    val canUseProvider = enabled && pluginAvailable
    // 当前供应商取全局槽位（生效值）；其它供应商取它条目里的模型，不能拿 state.model 顶替。
    val currentModel = if (providerId == state.providerId) {
        state.model
    } else {
        resolveProviderSlot(state.providerConfigs, providerId).model
    }
    val inUse = providerId == state.providerId
    var selected by remember(providerId, config?.models) { mutableStateOf(config?.models.orEmpty().toSet()) }
    var showAdd by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }


    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(providerDisplayName(state, providerId), maxLines = 1)
                        Text(
                            text = when {
                                !pluginAvailable -> stringResource(R.string.plugin_provider_unavailable)
                                !enabled -> stringResource(R.string.provider_disabled)
                                inUse -> stringResource(R.string.provider_in_use)
                                else -> stringResource(R.string.prov_not_in_use)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    // 只有插件可用且显式点这里才会把本供应商设为当前；进入详情页本身不再改当前模型。
                    if (!inUse && pluginAvailable) {
                        TextButton(onClick = onSetCurrent) {
                            Text(stringResource(R.string.prov_set_current))
                        }
                    }
                },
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            V2Card {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.plugin_provider_desc_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = stringResource(R.string.plugin_provider_desc_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!pluginAvailable) {
                        Text(
                            text = stringResource(R.string.plugin_provider_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.provider_enabled))
                        Switch(checked = enabled, onCheckedChange = onEnabledChange, enabled = pluginAvailable)
                    }
                    OutlinedButton(
                        onClick = { pluginId?.let(onOpenPluginUi) },
                        enabled = pluginAvailable,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.plugin_provider_open_config))
                    }
                    if (!pluginAvailable && onDeleteProvider != null) {
                        OutlinedButton(
                            onClick = { showDeleteConfirm = true },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.provider_delete))
                        }
                    }
                }
            }

            V2Card {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.plugin_provider_models_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    ProviderModelsTab(
                        currentModel = currentModel,
                        savedModels = config?.models.orEmpty(),
                        fetchedModels = fetchedModels,
                        fetchingModels = fetchingModels,
                        fetchError = fetchError,
                        testState = testState,
                        selected = selected,
                        onToggleSelected = { name ->
                            selected = if (name in selected) selected - name else selected + name
                        },
                        onFetchModels = onFetchModels,
                        onTestConnection = onTestConnection,
                        onSaveModels = { onSaveModels(selected.toList()) },
                        onAddModel = onAddModel,
                        onRemoveModel = onRemoveModel,
                        onSelectModel = onSelectModel,
                        onShowAdd = { showAdd = true },
                        canFetchModels = canUseProvider,
                        canTestConnection = canUseProvider && currentModel.isNotBlank()
                    )
                }
            }
        }
            }
    }

    if (showAdd) {
        AddModelDialog(
            onConfirm = { name ->
                onAddModel(name)
                showAdd = false
            },
            onDismiss = { showAdd = false }
        )
    }
    if (showDeleteConfirm && onDeleteProvider != null) {
        AppAlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.provider_delete)) },
            text = {
                Text(
                    stringResource(
                        R.string.provider_delete_confirm,
                        providerDisplayName(state, providerId)
                    )
                )
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteProvider()
                    }, danger = true) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}
