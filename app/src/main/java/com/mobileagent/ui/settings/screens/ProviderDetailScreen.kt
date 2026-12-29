package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ProviderDraft
import com.mobileagent.model.ProviderDraftSnapshot
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.providerDisplayName
import com.mobileagent.model.initialProviderDraft
import com.mobileagent.model.hasInvalidApiKeyChars
import com.mobileagent.model.resolveProviderSlot
import com.mobileagent.ui.settings.CleartextHostsCard
import com.mobileagent.ui.settings.ModelTestResult
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.stripLineBreaks
import com.mobileagent.ui.settings.V2SwitchRow
import com.mobileagent.ui.theme.Spacing
import kotlinx.coroutines.launch
import androidx.compose.ui.text.style.TextOverflow
import com.mobileagent.ui.common.ResponsiveContentFrame
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderDetailScreen(
    state: AppSettings,
    /** 这一页展示的供应商 id；与全局当前供应商解耦，进入页面不再改变当前模型。 */
    providerId: String,
    preset: ProviderPreset,
    fetchedModels: List<String>,
    fetchingModels: Boolean,
    fetchError: String?,
    testState: ModelTestResult?,
    keyPool: ProviderKeyPool,
    onSaveKeyPool: (ProviderKeyPool, (Result<Unit>) -> Unit) -> Unit,
    onResetKeyHealth: (String) -> Unit,
    onTestApiKey: (String) -> Unit,
    apiKeyTestResults: Map<String, String>,
    /** 提交整份草稿到它所属的供应商（带冻结 ownerId），避免离页时按当前供应商定位写串。 */
    onCommitDraft: (String, ProviderDraft) -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onReplayReasoningChange: (Boolean) -> Unit,
    onFetchModels: () -> Unit,
    onTestConnection: (apiKey: String, baseUrl: String, apiPath: String, model: String) -> Unit,
    onSaveModels: (List<String>) -> Unit,
    onAddModel: (String) -> Unit,
    onRemoveModel: (String) -> Unit,
    onSelectModel: (String) -> Unit,
    onSave: () -> Unit,
    /** 显式把这一页的供应商设为当前（唯一会改写全局槽位的入口）。 */
    onSetCurrent: () -> Unit,
    onBack: () -> Unit
) {
    val config = state.providerConfigs.firstOrNull { it.providerId == providerId }
    // 这一页展示的模型：当前供应商取全局槽位（生效值）；其它供应商取它条目里的模型
    // （即真正切过去时会生效的那一个），不能拿全局槽位的 state.model 顶替。
    val currentModel = if (providerId == state.providerId) {
        state.model
    } else {
        resolveProviderSlot(state.providerConfigs, providerId).model
    }
    var tab by rememberSaveable(providerId) { mutableIntStateOf(0) }
    // 本地草稿：文本框不再逐键写 DataStore（写入回灌会打断输入法），改为保存/离开时提交。
    // 初值取该供应商自己的条目（缺失时才用全局槽位），避免切供应商瞬间读到上一个供应商的值。
    val initialDraft = remember(providerId, config) { initialProviderDraft(config, state, providerId) }
    var apiKeyDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.apiKey) }
    var baseUrlDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.baseUrl) }
    var displayNameDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.displayName) }
    var apiPathDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.apiPath) }
    var extraHeadersDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.extraHeaders) }
    var imageBaseUrlDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.imageBaseUrl) }
    var imageApiPathDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.imageApiPath) }
    var videoBaseUrlDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.videoBaseUrl) }
    var videoApiPathDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.videoApiPath) }
    var videoResultPathDraft by remember(providerId, config != null) { mutableStateOf(initialDraft.videoResultPath) }

    fun currentDraft() = ProviderDraft(
        apiKey = apiKeyDraft,
        baseUrl = baseUrlDraft,
        displayName = displayNameDraft,
        apiPath = apiPathDraft,
        extraHeaders = extraHeadersDraft,
        imageBaseUrl = imageBaseUrlDraft,
        imageApiPath = imageApiPathDraft,
        videoBaseUrl = videoBaseUrlDraft,
        videoApiPath = videoApiPathDraft,
        videoResultPath = videoResultPathDraft
    )

    // 提交目标始终是草稿所属的这一页供应商，与提交时刻的全局当前供应商无关。
    // 离页 onDispose 时用户可能已切到别家，按当前 providerId 定位会把本页草稿写串过去。
    fun commitDrafts() {
        onCommitDraft(providerId, currentDraft())
    }

    // 离页提交的草稿快照必须与 ownerId 同属一份对象：remember(providerId) 让快照随
    // providerId 重建，旧 DisposableEffect 闭包持有旧快照，不会再读到新供应商的草稿。
    // 用非 Compose 状态持有离页提交标记，避免在 DisposableEffect.onDispose 中修改 Compose State。
    val draftCommittedOnExit = remember(providerId) { BooleanArray(1) }
    val ownerSnapshot = remember(providerId) {
        ProviderDraftSnapshot(providerId, currentDraft())
    }
    ownerSnapshot.draft = currentDraft()
    DisposableEffect(providerId) {
        val snapshot = ownerSnapshot
        val committed = draftCommittedOnExit
        onDispose {
            if (!committed[0]) {
                committed[0] = true
                onCommitDraft(snapshot.providerId, snapshot.draft)
            }
        }
    }
    var showApiKey by remember { mutableStateOf(false) }
    var selected by remember(providerId) { mutableStateOf((config?.models ?: emptyList()).toSet()) }
    var showAdd by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val savedText = stringResource(R.string.provider_saved)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(providerDisplayName(state, providerId), maxLines = 1)
                        Text(
                            text = if (providerId == state.providerId) stringResource(R.string.provider_in_use) else stringResource(R.string.prov_not_in_use),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    // 只有显式点这里才会把本供应商设为当前；进入详情页本身不再改当前模型。
                    if (providerId != state.providerId) {
                        TextButton(onClick = onSetCurrent) {
                            Text(stringResource(R.string.prov_set_current))
                        }
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            draftCommittedOnExit[0] = true
                            commitDrafts()
                            onBack()
                        }
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
        Column(modifier = Modifier.fillMaxSize()) {
            val savedModelCount = config?.models?.size ?: 0
            val keyPoolCount = keyPool.entries.size
            val modelsTabLabel = stringResource(R.string.model_picker_title).let {
                if (savedModelCount > 0) "$it ($savedModelCount)" else it
            }
            val keyPoolTabLabel = stringResource(R.string.key_pool_tab).let {
                if (keyPoolCount > 0) "$it ($keyPoolCount)" else it
            }
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text(stringResource(R.string.prov_tab_config), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text(modelsTabLabel, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) })
                Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text(stringResource(R.string.prov_tab_advanced), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) })
                Tab(selected = tab == 3, onClick = { tab = 3 }, text = { Text(keyPoolTabLabel, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) })
            }

            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                when (tab) {
                    0 -> ConfigTab(
                        apiKey = apiKeyDraft,
                        baseUrl = baseUrlDraft,
                        displayName = displayNameDraft,
                        showApiKey = showApiKey,
                        onToggleApiKey = { showApiKey = !showApiKey },
                        onApiKeyChange = { apiKeyDraft = it },
                        onBaseUrlChange = { baseUrlDraft = it },
                        onDisplayNameChange = { displayNameDraft = it },
                        presetConsoleUrl = preset.consoleUrl
                    )
                    1 -> {
                        if (preset.id == "deepseek" && currentModel.equals("deepseek-chat", ignoreCase = true)) {
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        stringResource(R.string.deepseek_retired_model_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Text(
                                        stringResource(R.string.deepseek_retired_model_message),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Button(onClick = { onSelectModel("deepseek-flash") }) {
                                        Text(stringResource(R.string.deepseek_migrate_model))
                                    }
                                }
                            }
                        }
                        ProviderModelsTab(
                            currentModel = currentModel,
                            savedModels = config?.models ?: emptyList(),
                            fetchedModels = fetchedModels,
                            fetchingModels = fetchingModels,
                            fetchError = fetchError,
                            testState = testState,
                            selected = selected,
                            onToggleSelected = { name ->
                                selected = if (name in selected) selected - name else selected + name
                            },
                            onFetchModels = onFetchModels,
                            onTestConnection = {
                                // 测草稿值：用户刚填还没保存的内容才是要验证的对象
                                onTestConnection(apiKeyDraft, baseUrlDraft, apiPathDraft, currentModel)
                            },
                            onSaveModels = { onSaveModels(selected.toList()) },
                            onAddModel = onAddModel,
                            onRemoveModel = onRemoveModel,
                            onSelectModel = onSelectModel,
                            onShowAdd = { showAdd = true }
                        )
                    }
                    2 -> AdvancedTab(
                        enabled = config?.enabled ?: true,
                        replayReasoning = config?.replayReasoning ?: false,
                        apiPath = apiPathDraft,
                        extraHeaders = extraHeadersDraft,
                        providerId = providerId,
                        providerName = config?.displayName?.takeIf { it.isNotBlank() }
                            ?: preset.displayName,
                        onEnabledChange = onEnabledChange,
                        onReplayReasoningChange = onReplayReasoningChange,
                        imageBaseUrl = imageBaseUrlDraft,
                        imageApiPath = imageApiPathDraft,
                        videoBaseUrl = videoBaseUrlDraft,
                        videoApiPath = videoApiPathDraft,
                        videoResultPath = videoResultPathDraft,
                        onApiPathChange = { apiPathDraft = it },
                        onExtraHeadersChange = { extraHeadersDraft = it },
                        onImageBaseUrlChange = { imageBaseUrlDraft = it },
                        onImageApiPathChange = { imageApiPathDraft = it },
                        onVideoBaseUrlChange = { videoBaseUrlDraft = it },
                        onVideoApiPathChange = { videoApiPathDraft = it },
                        onVideoResultPathChange = { videoResultPathDraft = it }
                    )
                    3 -> ApiKeyPoolTab(
                        pool = keyPool,
                        onSave = onSaveKeyPool,
                        onResetHealth = onResetKeyHealth,
                        onTestKey = onTestApiKey,
                        testResults = apiKeyTestResults
                    )
                }

                if (tab == 0) {
                    Button(
                        onClick = {
                            // 只提交当前草稿即可完成 provider_configs + 全局槽位 + 运行时池同步；
                            // 不再紧接着调 onSave()（旧快照二次写回会与 commitDrafts 竞态并把刚填的 Key 抹空）。
                            commitDrafts()
                            scope.launch { snackbarHostState.showSnackbar(savedText) }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.provider_save))
                    }
                }
            }
        }
        }
    }

    if (showAdd) {
        AddModelDialog(
            onConfirm = { name -> onAddModel(name); showAdd = false },
            onDismiss = { showAdd = false }
        )
    }
}

/**
 * 配置 Tab：三项各占一张独立卡片，复用与高级设置页一致的 SettingsCard 外壳，
 * 让表单更舒展，同时保持草稿状态与保存逻辑完全不变（这里只改视觉布局）。
 */
@Composable
private fun ConfigTab(
    apiKey: String,
    baseUrl: String,
    displayName: String,
    showApiKey: Boolean,
    onToggleApiKey: () -> Unit,
    onApiKeyChange: (String) -> Unit,
    onBaseUrlChange: (String) -> Unit,
    onDisplayNameChange: (String) -> Unit,
    presetConsoleUrl: String
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        V2Group(title = "API Key") {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { onApiKeyChange(stripLineBreaks(it)) },
                    label = { Text("API Key") },
                    singleLine = true,
                    visualTransformation = if (showApiKey) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                    supportingText = if (hasInvalidApiKeyChars(apiKey)) {
                        {
                            Text(
                                "API Key 包含非 ASCII 字符（如中文或全角标点），请检查是否多复制了说明文字",
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    } else null,
                    trailingIcon = {
                        IconButton(onClick = onToggleApiKey) {
                            Icon(
                                imageVector = if (showApiKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = stringResource(R.string.prov_show_hide)
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)
                )
                if (presetConsoleUrl.isNotBlank()) {
                    // 「说明」入口保持为可点击 Text（沿用现有文案与样式），仅移入卡片归属更清晰。
                    Text(
                        text = stringResource(R.string.prov_key_apply, presetConsoleUrl),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        V2Group(title = "Base URL") {
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { onBaseUrlChange(stripLineBreaks(it)) },
                label = { Text("Base URL") },
                placeholder = { Text("https://api.openai.com/v1") },
                singleLine = false,
                minLines = 1,
                maxLines = 3,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next
                ),
                supportingText = if (needsUrlSchemeHint(baseUrl)) {
                    { Text(stringResource(R.string.prov_url_scheme_hint)) }
                } else null,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md).heightIn(min = 72.dp)
            )
        }
        V2Group(title = stringResource(R.string.prov_display_name)) {
            OutlinedTextField(
                value = displayName,
                onValueChange = onDisplayNameChange,
                label = { Text(stringResource(R.string.prov_display_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md).heightIn(min = 72.dp)
            )
        }
    }
}

@Composable
internal fun ProviderModelsTab(
    currentModel: String,
    savedModels: List<String>,
    fetchedModels: List<String>,
    fetchingModels: Boolean,
    fetchError: String?,
    testState: ModelTestResult?,
    selected: Set<String>,
    onToggleSelected: (String) -> Unit,
    onFetchModels: () -> Unit,
    onTestConnection: () -> Unit,
    onSaveModels: () -> Unit,
    onAddModel: (String) -> Unit,
    onRemoveModel: (String) -> Unit,
    onSelectModel: (String) -> Unit,
    onShowAdd: () -> Unit,
    canFetchModels: Boolean = true,
    canTestConnection: Boolean = true
) {
    V2Group(title = stringResource(R.string.prov_saved_models)) {
        if (savedModels.isEmpty()) {
            Text(
                text = stringResource(R.string.prov_no_models),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)
            )
        } else {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm)) {
                savedModels.forEach { name ->
                    val current = name == currentModel
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onSelectModel(name) },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        if (current) {
                            Text(stringResource(R.string.workspace_picker_current), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        IconButton(onClick = { onRemoveModel(name) }) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.prov_remove), tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }

    // 三按钮等宽铺满可用宽度：Row 撑满 + 每个按钮 weight(1f)，按钮间保留 8.dp，
    // 视觉上从左边缘对齐到右边缘，避免按内容宽度挤在中间导致重心不稳。
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilledTonalButton(
            onClick = onFetchModels,
            enabled = !fetchingModels && canFetchModels,
            modifier = Modifier.weight(1f)
        ) {
            Text(if (fetchingModels) stringResource(R.string.prov_fetching) else stringResource(R.string.prov_fetch_models))
        }
        // 连通性测试走真实 chat 请求（max_tokens=1）：比拉取模型多验 apiPath 与模型名
        FilledTonalButton(
            onClick = onTestConnection,
            enabled = canTestConnection && testState !is ModelTestResult.Testing,
            modifier = Modifier.weight(1f)
        ) {
            Text(if (testState is ModelTestResult.Testing) stringResource(R.string.prov_testing) else stringResource(R.string.prov_test_connection))
        }
        FilledTonalButton(onClick = onShowAdd, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.prov_manual_add)) }
    }
    fetchError?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    when (val t = testState) {
        is ModelTestResult.Ok -> Text(
            text = stringResource(R.string.prov_test_ok, t.latencyMs),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary
        )
        is ModelTestResult.Failed -> Text(
            text = t.message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        else -> {}
    }

    if (fetchedModels.isNotEmpty()) {
        V2Group(title = stringResource(R.string.prov_fetched_count, fetchedModels.size, selected.size)) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm)) {
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
                    items(items = fetchedModels, key = { it }) { name ->
                        val checked = name in selected
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { onToggleSelected(name) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = checked, onCheckedChange = { onToggleSelected(name) })
                            Text(name, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
                FilledTonalButton(
                    onClick = onSaveModels,
                    modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm)
                ) {
                    Text(stringResource(R.string.prov_save_selected, selected.size))
                }
            }
        }
    }
}

/**
 * 高级设置页：把「API 路径 / 自定义请求头 / 允许明文 HTTP 的主机」拆成各自独立的卡片。
 * 每张卡片 = 标题 + 说明 + 表单项，卡片之间留 Spacing.md；卡片本身用统一的
 * surfaceContainerLow 配色与 Spacing.lg 内边距，比原先挤在一起的裸文本框更舒展。
 */
@Composable
private fun AdvancedTab(
    enabled: Boolean,
    replayReasoning: Boolean,
    apiPath: String,
    extraHeaders: String,
    providerId: String,
    providerName: String,
    imageBaseUrl: String,
    imageApiPath: String,
    videoBaseUrl: String,
    videoApiPath: String,
    videoResultPath: String,
    onEnabledChange: (Boolean) -> Unit,
    onReplayReasoningChange: (Boolean) -> Unit,
    onApiPathChange: (String) -> Unit,
    onExtraHeadersChange: (String) -> Unit,
    onImageBaseUrlChange: (String) -> Unit,
    onImageApiPathChange: (String) -> Unit,
    onVideoBaseUrlChange: (String) -> Unit,
    onVideoApiPathChange: (String) -> Unit,
    onVideoResultPathChange: (String) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        // 开关类条目收在同一张分组卡片里，下面表单项各占一张带标题/说明的卡片。
        V2Group(title = stringResource(R.string.prov_tab_advanced)) {
            V2SwitchRow(
                title = stringResource(R.string.prov_enabled),
                subtitle = stringResource(R.string.prov_disabled_hint),
                checked = enabled,
                onCheckedChange = onEnabledChange
            )
            // 思考过程回传：条目级开关，点了立即落盘（不进草稿提交，避免离开页面才生效）。
            V2SwitchRow(
                title = stringResource(R.string.prov_replay_reasoning),
                subtitle = stringResource(R.string.prov_replay_reasoning_hint),
                checked = replayReasoning,
                onCheckedChange = onReplayReasoningChange
            )
        }

        // 表单卡片：标题已表达字段含义，输入框用 placeholder 提示格式，不再重复 label。
        V2Group(
            title = stringResource(R.string.provider_add_api_path),
            note = stringResource(R.string.prov_api_path_hint)
        ) {
            OutlinedTextField(
                value = apiPath,
                onValueChange = onApiPathChange,
                placeholder = { Text("/chat/completions") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md).heightIn(min = 64.dp)
            )
        }

        V2Group(
            title = stringResource(R.string.prov_visual_endpoints),
            note = stringResource(R.string.prov_visual_endpoints_hint)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                OutlinedTextField(
                    value = imageBaseUrl,
                    onValueChange = { onImageBaseUrlChange(stripLineBreaks(it)) },
                    label = { Text(stringResource(R.string.prov_image_base_url)) },
                    placeholder = { Text(stringResource(R.string.prov_reuse_main_base_url)) },
                    singleLine = false,
                    minLines = 1,
                    maxLines = 3,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    supportingText = if (needsUrlSchemeHint(imageBaseUrl)) {
                        { Text(stringResource(R.string.prov_url_scheme_hint)) }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = imageApiPath,
                    onValueChange = { onImageApiPathChange(stripLineBreaks(it)) },
                    label = { Text(stringResource(R.string.prov_image_api_path)) },
                    placeholder = { Text("/images/generations") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = videoBaseUrl,
                    onValueChange = { onVideoBaseUrlChange(stripLineBreaks(it)) },
                    label = { Text(stringResource(R.string.prov_video_base_url)) },
                    placeholder = { Text(stringResource(R.string.prov_reuse_main_base_url)) },
                    singleLine = false,
                    minLines = 1,
                    maxLines = 3,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    supportingText = if (needsUrlSchemeHint(videoBaseUrl)) {
                        { Text(stringResource(R.string.prov_url_scheme_hint)) }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = videoApiPath,
                    onValueChange = { onVideoApiPathChange(stripLineBreaks(it)) },
                    label = { Text(stringResource(R.string.prov_video_api_path)) },
                    placeholder = { Text("/videos/generations") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = videoResultPath,
                    onValueChange = { onVideoResultPathChange(stripLineBreaks(it)) },
                    label = { Text(stringResource(R.string.prov_video_result_path)) },
                    placeholder = { Text("/async-result/{id}") },
                    supportingText = { Text(stringResource(R.string.prov_video_result_path_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        V2Group(
            title = stringResource(R.string.prov_custom_headers),
            note = stringResource(R.string.prov_custom_headers_hint)
        ) {
            OutlinedTextField(
                value = extraHeaders,
                onValueChange = onExtraHeadersChange,
                placeholder = { Text("Key: Value") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md).heightIn(min = 120.dp),
                minLines = 4,
                maxLines = 10
            )
        }

        // 允许明文 HTTP 的主机：白名单卡保留原卡片与读写逻辑，这里只负责摆放。
        SettingsCard(title = null) {
            CleartextHostsCard(
                providerId = providerId,
                providerName = providerName,
                embedded = true
            )
        }
    }
}

@Composable
internal fun AddModelDialog(onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.prov_add_model)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.prov_model_name)) },
                singleLine = true
            )
        },
        confirmButton = {
            AppDialogConfirmButton(onClick = { onConfirm(name.trim()) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.provider_add_confirm)) }
        },
        dismissButton = { AppDialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

private fun needsUrlSchemeHint(raw: String): Boolean {
    val trimmed = raw.trim()
    return trimmed.isNotEmpty() &&
        !trimmed.startsWith("http://", ignoreCase = true) &&
        !trimmed.startsWith("https://", ignoreCase = true)
}
