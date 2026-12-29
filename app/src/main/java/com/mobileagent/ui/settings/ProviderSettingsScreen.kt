package com.mobileagent.ui.settings

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import com.mobileagent.data.prefs.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.isPluginProviderId
import com.mobileagent.model.parseCleartextHosts
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.FilterChip
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation

/** 供应商列表 / 新建供应商 / 供应商行（从 SettingsScreen.kt 拆出） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderListScreen(
    state: AppSettings,
    onSelectProvider: (String) -> Unit,
    onDeleteProvider: (String) -> Unit,
    onCreateProvider: (String, String, String, String, String) -> Unit,
    onBack: () -> Unit
) {
    var showAdd by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ProviderConfig?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.provider_list_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = { showAdd = true }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.provider_add_title))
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
                .padding(horizontal = Spacing.page)
        ) {
            // 按 v2 原型分组；每项一张独立卡片；当前使用中与已配置项优先置顶。
            val pluginConfigs = state.providerConfigs
                .filter { isPluginProviderId(it.providerId) }
                .sortedByDescending { it.providerId == state.providerId }
            val customConfigs = state.providerConfigs
                .filter { ProviderPreset.isCustomConfigId(it.providerId) }
                .sortedByDescending { it.providerId == state.providerId }
            val orderedPresets = ProviderPreset.ALL
                .filterNot { it.templateOnly }
                .sortedBy { preset ->
                    val cfg = state.providerConfigs.firstOrNull { it.providerId == preset.id }
                    when {
                        preset.id == state.providerId -> 0
                        cfg?.apiKey?.isNotBlank() == true || cfg?.models?.isNotEmpty() == true -> 1
                        else -> 2
                    }
                }
            V2SectionTitle(stringResource(R.string.provider_list_title))
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                orderedPresets.forEach { preset ->
                    val config = state.providerConfigs.firstOrNull { it.providerId == preset.id }
                    val isActive = preset.id == state.providerId
                    V2Card {
                        ProviderRow(
                            name = config?.displayName?.takeIf { it.isNotBlank() } ?: preset.displayName,
                            icon = providerIcon(preset.id),
                            active = isActive,
                            enabled = config?.enabled ?: true,
                            modelCount = config?.models?.size ?: 0,
                            hasKey = config?.apiKey?.isNotBlank() == true,
                            activeModel = if (isActive) state.model else "",
                            onClick = { onSelectProvider(preset.id) }
                        )
                    }
                }
            }

            // 插件供应商：插件可用时由扩展页管理；插件已卸载/失效时允许在此直接删除残留条目
            if (pluginConfigs.isNotEmpty()) {
                V2SectionTitle(stringResource(R.string.plugin_provider_section))
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    pluginConfigs.forEach { config ->
                        val isActive = config.providerId == state.providerId
                        V2Card {
                            ProviderRow(
                                name = config.displayName.ifBlank { stringResource(R.string.plugin_provider_unnamed) },
                                icon = providerIcon("custom"),
                                active = isActive,
                                enabled = config.enabled && config.pluginAvailable,
                                modelCount = config.models.size,
                                hasKey = true,
                                activeModel = if (isActive) state.model else "",
                                onClick = { onSelectProvider(config.providerId) },
                                onDelete = if (!config.pluginAvailable) ({ deleting = config }) else null
                            )
                        }
                    }
                }
            }

            if (customConfigs.isNotEmpty()) {
                V2SectionTitle(stringResource(R.string.provider_custom_desc))
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    customConfigs.forEach { config ->
                        val isActive = config.providerId == state.providerId
                        V2Card {
                            ProviderRow(
                                name = config.displayName.ifBlank { stringResource(R.string.provider_unnamed) },
                                icon = providerIcon("custom"),
                                active = isActive,
                                enabled = config.enabled,
                                modelCount = config.models.size,
                                hasKey = config.apiKey.isNotBlank(),
                                activeModel = if (isActive) state.model else "",
                                onClick = { onSelectProvider(config.providerId) },
                                onDelete = { deleting = config }
                            )
                        }
                    }
                }
            }

            Text(
                text = stringResource(R.string.provider_list_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.xs, vertical = Spacing.lg)
            )
            // 明文白名单入口已移到供应商「高级设置」页：与 apiPath / 自定义请求头
            // 一样属于按供应商配置的网络项，集中在一处编辑，避免列表页与详情页两份入口。
        }
        }
    }

    if (showAdd) {
        AddProviderDialog(
            onConfirm = { templateId, name, apiKey, baseUrl, apiPath ->
                onCreateProvider(templateId, name, apiKey, baseUrl, apiPath)
                showAdd = false
            },
            onDismiss = { showAdd = false }
        )
    }

    deleting?.let { config ->
        AppAlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.provider_delete)) },
            text = {
                Text(
                    stringResource(
                        R.string.provider_delete_confirm,
                        config.displayName.ifBlank { stringResource(R.string.provider_unnamed) }
                    )
                )
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        onDeleteProvider(config.providerId)
                        deleting = null
                    }, danger = true) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { deleting = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AddProviderDialog(
    onConfirm: (String, String, String, String, String) -> Unit,
    onDismiss: () -> Unit
) {
    var templateId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(ProviderPreset.TEMPLATES.first().id) }
    var name by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    // apiKey 保持 remember，避免明文密钥进入 SavedState Bundle
    var apiKey by remember { mutableStateOf("") }
    var showApiKey by remember { mutableStateOf(false) }
    var baseUrl by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var apiPath by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.provider_add_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    ProviderPreset.TEMPLATES.forEach { template ->
                        FilterChip(
                            selected = template.id == templateId,
                            onClick = {
                                templateId = template.id
                                name = template.displayName
                                baseUrl = template.baseUrl
                                apiPath = ""
                            },
                            label = {
                                Text(
                                    text = template.templateLabel.ifBlank { template.displayName },
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                    }
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.provider_add_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = stripLineBreaks(it) },
                    label = { Text("API Key") },
                    singleLine = true,
                    visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showApiKey = !showApiKey }) {
                            Icon(
                                imageVector = if (showApiKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = stringResource(R.string.prov_show_hide)
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = stripLineBreaks(it) },
                    label = { Text(stringResource(R.string.provider_add_base_url)) },
                    placeholder = { Text("https://api.openai.com/v1") },
                    singleLine = false,
                    minLines = 1,
                    maxLines = 3,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = apiPath,
                    onValueChange = { apiPath = stripLineBreaks(it) },
                    label = { Text(stringResource(R.string.provider_add_api_path)) },
                    placeholder = { Text("/chat/completions") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            AppDialogConfirmButton(
                onClick = { onConfirm(templateId, name.trim(), apiKey.trim(), baseUrl.trim(), apiPath.trim()) },
                enabled = name.isNotBlank()
            ) { Text(stringResource(R.string.provider_add_confirm)) }
        },
        dismissButton = {
            AppDialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

/** 供应商列表的一行（预设与自建共用）。 */
@Composable
internal fun ProviderRow(
    name: String,
    icon: ImageVector,
    active: Boolean,
    enabled: Boolean,
    modelCount: Int,
    hasKey: Boolean,
    activeModel: String = "",
    onClick: () -> Unit,
    onDelete: (() -> Unit)? = null
) {
    val countText = if (hasKey || modelCount > 0) stringResource(R.string.provider_model_count, modelCount) else null
    val subtitle = when {
        active && activeModel.isNotBlank() && countText != null && modelCount > 0 -> "$activeModel · $countText"
        active && activeModel.isNotBlank() -> activeModel
        else -> countText
    }
    V2Entry(
        icon = icon,
        title = name,
        subtitle = subtitle,
        showChevron = onDelete == null,
        onClick = onClick,
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    !enabled -> StatusBadge(text = stringResource(R.string.provider_disabled), accent = false)
                    active -> StatusBadge(text = stringResource(R.string.provider_in_use), accent = true)
                    hasKey -> StatusBadge(text = stringResource(R.string.provider_enabled), accent = false)
                }
                if (onDelete != null) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = stringResource(R.string.provider_delete),
                            tint = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
        }
    )
}

/**
 * 「允许明文 HTTP 的主机」编辑块（明文收紧的用户入口）。
 *
 * 为什么自带读写而不是走回调：供应商详情表单在 ProviderDetailScreen、写设置的动作在
 * SettingsViewModel，两处都不在本轮可改动的文件里；而这里需要「保存后立刻生效」，
 * 所以直接用 ServiceLocator 提供的那个 SettingsStore（应用内唯一的设置来源）。
 * 保存只改 provider_configs 里这一家的 allowCleartextHosts，
 * SettingsStore 的 settings 流随即刷新进程内快照 → 拦截器下一跳就按新白名单判定。
 */
@Composable
internal fun CleartextHostsCard(
    providerId: String,
    providerName: String,
    /** 嵌入到外层「设置卡片」时为 true：不再自己套一层 Card / 外边距，避免卡片套卡片。 */
    embedded: Boolean = false
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { ServiceLocator.from(context).settingsStore }
    var text by remember(providerId) { mutableStateOf("") }
    var loaded by remember(providerId) { mutableStateOf(false) }
    var saved by remember(providerId) { mutableStateOf(false) }

    // 回显已保存的列表；换供应商时重新加载，避免把上一家的白名单显示在这一家名下。
    LaunchedEffect(providerId) {
        text = com.mobileagent.util.runCatchingCancellable { store.providerCleartextHosts(providerId) }
            .getOrDefault(emptyList())
            .joinToString("\n")
        loaded = true
        saved = false
    }

    val content: @Composable () -> Unit = {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.cleartext_hosts_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.cleartext_hosts_current_provider, providerName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = text,
                onValueChange = {
                    text = it
                    saved = false
                },
                label = { Text(stringResource(R.string.cleartext_hosts_label)) },
                placeholder = { Text(stringResource(R.string.cleartext_hosts_placeholder)) },
                minLines = 3,
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp)
            )
            Text(
                text = stringResource(R.string.cleartext_hosts_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (saved) {
                    Text(
                        text = stringResource(R.string.cleartext_hosts_saved),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(end = Spacing.sm)
                    )
                }
                Button(
                    enabled = loaded,
                    onClick = {
                        scope.launch {
                            // 保存失败（磁盘/DataStore 异常）不静默：仍显示已保存会把用户骗过去，
                            // 所以只有成功才点亮提示。
                            val ok = com.mobileagent.util.runCatchingCancellable {
                                store.setProviderCleartextHosts(providerId, parseCleartextHosts(text))
                            }.isSuccess
                            saved = ok
                            if (ok) {
                                // 回写规范化结果（小写、去重），让界面与实际生效的一致。
                                text = com.mobileagent.util.runCatchingCancellable { store.providerCleartextHosts(providerId) }
                                    .getOrDefault(emptyList())
                                    .joinToString("\n")
                            }
                        }
                    },
                    shape = RoundedCornerShape(Radius.sm),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) { Text(stringResource(R.string.cleartext_hosts_save)) }
            }
        }
    }

    if (embedded) {
        content()
    } else {
        V2Card(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(Spacing.lg)) {
                content()
            }
        }
    }
}

