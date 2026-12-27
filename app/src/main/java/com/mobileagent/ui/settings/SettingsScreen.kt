package com.mobileagent.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NightlightRound
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.BuildConfig
import com.mobileagent.R
import com.mobileagent.agent.TokenBudget
import com.mobileagent.agent.tools.SettingsKeys
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ThemeMode
import com.mobileagent.model.ThemePalette
import com.mobileagent.model.ThemeSettings
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.Verbosity
import com.mobileagent.model.providerDisplayName
import com.mobileagent.net.maxOutputOverrideOf
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.common.ResponsiveLayout
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material3.HorizontalDivider
import java.text.NumberFormat
import androidx.compose.foundation.lazy.LazyColumn

/**
 * 设置主页的所有动作回调收拢到单一不可变对象，避免 50+ 参数在各级 Composable 间透传，
 * 同时配合 Compose `@Immutable` 保证跨重组稳定。
 */
@Immutable
data class SettingsActions(
    // 导航
    val onOpenGitHub: () -> Unit,
    val onOpenModelConfig: () -> Unit,
    val onOpenDefaultModel: () -> Unit,
    val onOpenAppearance: () -> Unit,
    val onOpenAiAssistant: () -> Unit,
    val onOpenExtensions: () -> Unit,
    val onOpenMemory: () -> Unit,
    val onOpenScheduledTasks: () -> Unit,
    val onOpenParamPresets: () -> Unit = {},
    val onOpenLinux: () -> Unit,
    val onOpenDeviceAutomation: () -> Unit,
    val onOpenVoice: () -> Unit,
    val onOpenBackup: () -> Unit,
    val onOpenToolCallRecords: () -> Unit,
    val onOpenBudget: () -> Unit = {},
    val onOpenSubAgent: () -> Unit,
    val onOpenSnapshotHistory: () -> Unit = {},
    val onOpenWorkspace: () -> Unit,
    val onOpenTools: () -> Unit,
    val onOpenQuickPrompts: () -> Unit = {},
    val onOpenBrowserSites: () -> Unit = {},
    val onOpenAbout: () -> Unit,
    // 配置变更
    val onThemeModeChange: (ThemeMode) -> Unit,
    val onThemePaletteChange: (ThemePalette) -> Unit = {},
    val onVerbosityChange: (Verbosity) -> Unit = {},
    val onAutoCompressChange: (Boolean) -> Unit,
    val onContextWindowChange: (Int) -> Unit = {},
    /** 当前模型的最大输出 tokens；null = 清除覆盖、跟随模型默认。 */
    val onMaxOutputChange: (Int?) -> Unit = {},
    val onToolPermissionChange: (ToolPermission) -> Unit = {},
    val onBrowserEvalChange: (Boolean) -> Unit = {},
    // 清理维护
    val onClearCache: () -> Unit,
    val onReclaimAttachments: () -> Unit = {},
    /** 清空全部子代理会话；返回 (会话数, 消息数)。 */
    val onClearSubAgentSessions: (suspend () -> Pair<Int, Int>?)? = null
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: AppSettings,
    theme: ThemeSettings,
    aiAssistantName: String,
    githubLogin: String,
    cacheSize: Long,
    attachBytes: Long = 0L,
    subAgentSessions: Int = 0,
    actions: SettingsActions,
    onBack: () -> Unit
) {
    var showClearCacheDialog by rememberSaveable { mutableStateOf(false) }
    var showReclaimAttachDialog by rememberSaveable { mutableStateOf(false) }
    var showClearSubAgentDialog by rememberSaveable { mutableStateOf(false) }
    // 清理子代理会话是 suspend（要开事务），Compose 回调里用 scope 起协程。
    val scope = rememberCoroutineScope()
    var showContextWindowDialog by rememberSaveable { mutableStateOf(false) }
    var contextWindowInput by rememberSaveable { mutableStateOf("") }
    var showMaxOutputDialog by rememberSaveable { mutableStateOf(false) }
    var maxOutputInput by rememberSaveable { mutableStateOf("") }
    // 在 Composable 作用域算好当前模型的最大输出覆盖，供点击回调（非 Composable）预填。
    val currentMaxOutput = rememberMaxOutput(state)
    var searchQuery by rememberSaveable { mutableStateOf("") }
    // 搜索默认收起：设置页首屏要留给卡片本身，一个大号搜索框长期占位反而碍眼。
    var searchMode by rememberSaveable { mutableStateOf(false) }
    // v2 首页四 Tab：用 rememberSaveable 而不是 remember——remember 的初值在
    // 子页出栈 / 进程重建时都会被重置回 0，表现为「从任何子页返回都跳回『通用』」。
    // 现在只有首次进入默认「通用」，之后保留用户上次选中的 Tab。
    var selectedTab by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    val searchFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // hostsFlow 是 StateFlow，停收期间不会有值丢失；回前台重新收集即拿到当前列表。
    val allowedSites by com.mobileagent.browser.BrowserSiteAllowlist.hostsFlow.collectAsStateWithLifecycle()
    fun exitSearch() {
        searchMode = false
        searchQuery = ""
        keyboard?.hide()
    }
    BackHandler(enabled = searchMode) { exitSearch() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (searchMode) {
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.titleMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(searchFocus)
                                .padding(vertical = 8.dp),
                            decorationBox = { inner ->
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.settings_search_hint),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                inner()
                            }
                        )
                        LaunchedEffect(Unit) {
                            searchFocus.requestFocus()
                            keyboard?.show()
                        }
                    } else {
                        Text(stringResource(R.string.settings_title))
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (searchMode) {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = stringResource(R.string.settings_search_clear)
                                )
                            }
                        }
                        IconButton(onClick = { exitSearch() }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.settings_search_close)
                            )
                        }
                    } else {
                        IconButton(onClick = { searchMode = true }) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = stringResource(R.string.settings_search_open)
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(
            modifier = Modifier.fillMaxSize().padding(padding),
            maxWidth = ResponsiveLayout.SETTINGS_CONTENT_MAX_WIDTH_DP.dp
        ) {
            Column(
                modifier = Modifier.fillMaxSize()
            ) {
                if (searchMode && searchQuery.isBlank()) {
                    Text(
                        text = stringResource(R.string.settings_search_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Spacing.page, vertical = 16.dp)
                    )
                }

                if (searchQuery.isNotBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(start = Spacing.page, end = Spacing.page, top = Spacing.sm, bottom = Spacing.xxl)
                    ) {
                    SettingsSearchResults(
                        query = searchQuery,
                        actions = actions,
                        onClearSearch = { searchQuery = "" }
                    )
                    }
                } else {
                    SettingsHome(
                        state = state,
                        theme = theme,
                        selectedTab = selectedTab,
                        onTabChange = { selectedTab = it },
                        cacheSize = cacheSize,
                        attachBytes = attachBytes,
                        githubLogin = githubLogin,
                        aiAssistantName = aiAssistantName,
                        allowedSiteCount = allowedSites.size,
                        subAgentSessions = subAgentSessions,
                        actions = actions,
                        onRequestClearCache = { showClearCacheDialog = true },
                        onRequestReclaimAttachments = { showReclaimAttachDialog = true },
                        onRequestClearSubAgent = { showClearSubAgentDialog = true },
                        onRequestContextWindow = {
                            contextWindowInput =
                                if (state.contextWindowTokens > 0) state.contextWindowTokens.toString() else ""
                            showContextWindowDialog = true
                        },
                        onRequestMaxOutput = {
                            maxOutputInput = currentMaxOutput?.toString() ?: ""
                            showMaxOutputDialog = true
                        }
                    )
                }
            }
        }
    }

    if (showClearCacheDialog) {
        AlertDialog(
            onDismissRequest = { showClearCacheDialog = false },
            title = { Text(stringResource(R.string.settings_cache_title)) },
            text = {
                Text(
                    if (cacheSize > 0) {
                        stringResource(R.string.settings_cache_dialog_desc, formatSize(cacheSize))
                    } else {
                        stringResource(R.string.settings_cache_dialog_none)
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearCacheDialog = false
                        actions.onClearCache()
                    },
                    enabled = cacheSize > 0
                ) { Text(stringResource(R.string.settings_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { showClearCacheDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    if (showReclaimAttachDialog) {
        AlertDialog(
            onDismissRequest = { showReclaimAttachDialog = false },
            title = { Text(stringResource(R.string.settings_attach_title)) },
            text = {
                Text(
                    if (attachBytes > 0) {
                        stringResource(R.string.settings_attach_dialog_desc, formatSize(attachBytes))
                    } else {
                        stringResource(R.string.settings_attach_dialog_none)
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showReclaimAttachDialog = false
                        actions.onReclaimAttachments()
                    },
                    enabled = attachBytes > 0
                ) { Text(stringResource(R.string.settings_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { showReclaimAttachDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    // 1.23.108（批次 B-4）：清空子代理会话的确认框。
    // 不可撤销，所以必须走确认；文案要写清「用户自己的对话不受影响」——
    // 否则用户看到「清理会话」会以为自己的聊天记录也一起没了。
    if (showClearSubAgentDialog) {
        AlertDialog(
            onDismissRequest = { showClearSubAgentDialog = false },
            title = { Text(stringResource(R.string.settings_subagent_sessions_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.settings_subagent_sessions_dialog_desc,
                        subAgentSessions
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearSubAgentDialog = false
                        actions.onClearSubAgentSessions?.let { clear -> scope.launch { clear() } }
                    },
                    enabled = subAgentSessions > 0
                ) { Text(stringResource(R.string.settings_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { showClearSubAgentDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showContextWindowDialog) {
        val parsed = TokenBudget.parseWindowTokensInput(contextWindowInput)
        AlertDialog(
            onDismissRequest = { showContextWindowDialog = false },
            title = { Text(stringResource(R.string.settings_context_window_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.settings_context_window_desc))
                    OutlinedTextField(
                        value = contextWindowInput,
                        onValueChange = { contextWindowInput = it },
                        singleLine = true,
                        isError = parsed == null,
                        placeholder = { Text("128000") },
                        label = { Text(stringResource(R.string.settings_context_window_hint)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    if (parsed == null) {
                        Text(
                            text = stringResource(R.string.settings_context_window_invalid),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = parsed != null,
                    onClick = {
                        parsed?.let {
                            showContextWindowDialog = false
                            actions.onContextWindowChange(it)
                        }
                    }
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showContextWindowDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showMaxOutputDialog) {
        val parsed = maxOutputInput.trim().toIntOrNull()
        val valid = maxOutputInput.isBlank() ||
            (parsed != null && parsed in TokenBudget.MIN_OUTPUT_TOKENS..TokenBudget.MAX_OUTPUT_TOKENS)
        AlertDialog(
            onDismissRequest = { showMaxOutputDialog = false },
            title = { Text(stringResource(R.string.settings_max_output_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.settings_max_output_desc))
                    OutlinedTextField(
                        value = maxOutputInput,
                        onValueChange = { maxOutputInput = it },
                        singleLine = true,
                        isError = !valid,
                        placeholder = { Text("8192") },
                        label = { Text(stringResource(R.string.settings_max_output_hint)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    if (!valid) {
                        Text(
                            text = stringResource(R.string.settings_max_output_invalid),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = valid,
                    onClick = {
                        showMaxOutputDialog = false
                        actions.onMaxOutputChange(if (maxOutputInput.isBlank()) null else parsed)
                    }
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showMaxOutputDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

/** 在 Composable 内读取当前模型最大输出覆盖，供对话框预填。 */
@Composable
private fun rememberMaxOutput(state: AppSettings): Int? = remember(state.modelCapabilityOverrides, state.model) {
    maxOutputOverrideOf(state.modelCapabilityOverrides, state.model)
}

/**
 * v2 主页：账户卡 + 当前模型卡 + 主题快捷行 + 四 Tab + 高级折叠 + 关于置底。
 * 纯 UI 编排：所有条目点击都外抛回调，配置读写仍在各目标页 / ViewModel。
 */
@Composable
private fun SettingsHome(
    state: AppSettings,
    theme: ThemeSettings,
    selectedTab: Int,
    onTabChange: (Int) -> Unit,
    cacheSize: Long,
    attachBytes: Long,
    githubLogin: String,
    aiAssistantName: String,
    allowedSiteCount: Int,
    subAgentSessions: Int,
    actions: SettingsActions,
    onRequestClearCache: () -> Unit,
    onRequestReclaimAttachments: () -> Unit,
    /** 由 [SettingsScreen] 持有的弹窗开关：DataTab 只负责请求，确认框渲染在持有层。 */
    onRequestClearSubAgent: () -> Unit = {},
    onRequestContextWindow: () -> Unit,
    onRequestMaxOutput: () -> Unit
) {
    val tabTitles = listOf(
        stringResource(R.string.settings_v2_tab_general),
        stringResource(R.string.settings_v2_tab_agent),
        stringResource(R.string.settings_v2_tab_security),
        stringResource(R.string.settings_v2_tab_data)
    )
    val listState = rememberLazyListState()
    LaunchedEffect(selectedTab) {
        listState.scrollToItem(0)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 顶栏四 Tab 固定在 TopAppBar 下方，避免 stickyHeader 滚动吸顶时露出一截被截断的卡片边。
        TabRow(
            selectedTabIndex = selectedTab,
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.primary,
            indicator = { tabPositions ->
                if (selectedTab in tabPositions.indices) {
                    Box(
                        modifier = Modifier
                            .tabIndicatorOffset(tabPositions[selectedTab])
                            .padding(horizontal = 20.dp)
                            .height(3.dp)
                            .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            },
            divider = {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                )
            }
        ) {
            tabTitles.forEachIndexed { index, title ->
                val selected = selectedTab == index
                Tab(
                    selected = selected,
                    onClick = { onTabChange(index) },
                    selectedContentColor = MaterialTheme.colorScheme.primary,
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    text = {
                        Text(
                            text = title,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                )
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(
                start = Spacing.page,
                end = Spacing.page,
                top = Spacing.sm,
                bottom = Spacing.xxl
            )
        ) {
            item {
                when (selectedTab) {
                    0 -> GeneralTab(
                        state = state,
                        theme = theme,
                        githubLogin = githubLogin,
                        actions = actions,
                        onContextWindow = onRequestContextWindow,
                        onMaxOutput = onRequestMaxOutput
                    )
                    1 -> AgentTab(state = state, aiAssistantName = aiAssistantName, actions = actions)
                    2 -> SecurityTab(state = state, allowedSiteCount = allowedSiteCount, actions = actions)
                    3 -> DataTab(
                        state = state,
                        cacheSize = cacheSize,
                        attachBytes = attachBytes,
                        subAgentSessions = subAgentSessions,
                        actions = actions,
                        onRequestClearCache = onRequestClearCache,
                        onRequestReclaimAttachments = onRequestReclaimAttachments,
                        onRequestClearSubAgent = onRequestClearSubAgent
                    )
                }
            }
        }
    }
}

@Composable
private fun GeneralTab(
    state: AppSettings,
    theme: ThemeSettings,
    githubLogin: String,
    actions: SettingsActions,
    onContextWindow: () -> Unit,
    onMaxOutput: () -> Unit
) {
    // ---- 账户卡（原型 .account-card）----
    V2Card(modifier = Modifier.padding(top = Spacing.xs)) {
        V2Entry(
            icon = Icons.Default.AccountCircle,
            title = if (githubLogin.isNotBlank()) "@$githubLogin" else stringResource(R.string.gh_title),
            subtitle = stringResource(R.string.gh_title),
            badge = if (githubLogin.isNotBlank()) stringResource(R.string.settings_v2_connected) else null,
            onClick = actions.onOpenGitHub
        )
    }

    // ---- 状态区：当前模型卡 + 主题快捷行 ----
    V2Card(modifier = Modifier.padding(top = Spacing.md)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(Spacing.lg)) {
            Surface(shape = RoundedCornerShape(Radius.md), color = MaterialTheme.colorScheme.secondaryContainer) {
                Icon(
                    Icons.Default.Memory,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(10.dp)
                )
            }
            Column(modifier = Modifier.weight(1f).padding(start = Spacing.md)) {
                Text(
                    stringResource(R.string.settings_v2_current_model),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    remember(state) {
                        buildString {
                            append(providerDisplayName(state))
                            if (state.model.isNotBlank()) append(" · ").append(state.model)
                        }
                    },
                    style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(onClick = actions.onOpenModelConfig) { Text(stringResource(R.string.settings_v2_switch)) }
        }
        HorizontalDivider(
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.38f)
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = actions.onOpenAppearance) {
                Icon(Icons.Default.Palette, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(stringResource(R.string.settings_v2_theme), modifier = Modifier.padding(start = 4.dp))
            }
            val darkSelected = !theme.dynamicColor && theme.mode == ThemeMode.DARK
            val paperSelected = !theme.dynamicColor && theme.mode == ThemeMode.LIGHT &&
                theme.palette == ThemePalette.PAPER
            androidx.compose.material3.FilterChip(
                selected = darkSelected,
                onClick = { actions.onThemeModeChange(ThemeMode.DARK) },
                label = { Text(stringResource(R.string.appearance_theme_dark)) },
                modifier = Modifier.padding(start = 4.dp)
            )
            androidx.compose.material3.FilterChip(
                selected = paperSelected,
                onClick = {
                    actions.onThemePaletteChange(ThemePalette.PAPER)
                    actions.onThemeModeChange(ThemeMode.LIGHT)
                },
                label = { Text(stringResource(R.string.appearance_palette_paper)) },
                modifier = Modifier.padding(start = 8.dp)
            )
            IconButton(onClick = actions.onOpenAppearance) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
            }
        }
    }

    V2Group(title = stringResource(R.string.settings_v2_group_reply)) {
        V2ClickableRow(
            title = stringResource(R.string.settings_reply_style_title),
            subtitle = stringResource(R.string.settings_v2_reply_desc),
            showChevron = false,
            onClick = {}
        )
        V2Segmented(
            options = listOf(
                stringResource(R.string.verbosity_concise),
                stringResource(R.string.verbosity_normal),
                stringResource(R.string.verbosity_detailed)
            ),
            selectedIndex = Verbosity.entries.indexOf(state.verbosity).coerceAtLeast(0),
            onSelect = { actions.onVerbosityChange(Verbosity.entries[it]) }
        )
        HorizontalDivider(
            thickness = 0.5.dp,
            modifier = Modifier.padding(top = Spacing.sm),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.38f)
        )
        V2Entry(Icons.Default.Mic, stringResource(R.string.settings_group_voice),
            stringResource(R.string.settings_v2_voice_desc), onClick = actions.onOpenVoice)
        V2InsetDivider()
        V2Entry(Icons.Default.Lightbulb, stringResource(R.string.settings_quick_prompts_title),
            stringResource(R.string.settings_v2_quick_desc), onClick = actions.onOpenQuickPrompts)
    }
    V2Group(title = stringResource(R.string.settings_v2_group_model)) {
        V2Entry(Icons.Default.SwapHoriz, stringResource(R.string.settings_v2_default_model_role),
            stringResource(R.string.settings_v2_role_desc), onClick = actions.onOpenDefaultModel)
        V2InsetDivider(startIndent = Spacing.lg)
        V2ClickableRow(
            title = stringResource(R.string.settings_context_window_title),
            value = if (state.contextWindowTokens > 0)
                stringResource(
                    R.string.settings_context_window_value,
                    NumberFormat.getIntegerInstance().format(state.contextWindowTokens)
                )
            else stringResource(R.string.settings_context_window_auto),
            onClick = onContextWindow
        )
        V2InsetDivider(startIndent = Spacing.lg)
        val maxOut = rememberMaxOutput(state)
        V2ClickableRow(
            title = stringResource(R.string.settings_max_output_title),
            value = maxOut?.let {
                stringResource(
                    R.string.settings_max_output_value,
                    NumberFormat.getIntegerInstance().format(it)
                )
            } ?: stringResource(R.string.settings_max_output_auto),
            onClick = onMaxOutput
        )
        V2InsetDivider(startIndent = Spacing.lg)
        V2SwitchRow(
            title = stringResource(R.string.settings_auto_compress_title),
            subtitle = stringResource(R.string.settings_auto_compress_desc),
            checked = state.autoCompress,
            onCheckedChange = actions.onAutoCompressChange
        )
    }
    V2Group(title = stringResource(R.string.settings_v2_group_usage)) {
        V2Entry(Icons.Default.Savings, stringResource(R.string.budget_title),
            stringResource(R.string.budget_entry_subtitle), onClick = actions.onOpenBudget)
    }
}

@Composable
private fun AgentTab(
    state: AppSettings,
    aiAssistantName: String,
    actions: SettingsActions
) {
    V2Group(title = stringResource(R.string.settings_v2_group_assistant_memory)) {
        V2Entry(Icons.Default.Psychology, stringResource(R.string.settings_group_assistant),
            aiAssistantName, onClick = actions.onOpenAiAssistant)
        V2InsetDivider()
        V2Entry(Icons.Default.Memory, stringResource(R.string.settings_memory_title),
            stringResource(R.string.settings_memory_subtitle), onClick = actions.onOpenMemory)
    }
    V2Group(title = stringResource(R.string.settings_v2_group_automation)) {
        val subAgentOn = "spawn_agent" in state.enabledTools
        V2Entry(Icons.Default.AccountTree, stringResource(R.string.settings_subagent_title),
            stringResource(if (subAgentOn) R.string.settings_subagent_on else R.string.settings_subagent_off),
            onClick = actions.onOpenSubAgent)
        V2InsetDivider()
        V2Entry(Icons.Default.Schedule, stringResource(R.string.settings_scheduled_title),
            stringResource(R.string.settings_scheduled_subtitle), onClick = actions.onOpenScheduledTasks)
        V2InsetDivider()
        V2Entry(Icons.Default.TouchApp, stringResource(R.string.settings_device_title),
            stringResource(R.string.settings_device_subtitle), onClick = actions.onOpenDeviceAutomation)
    }
    V2Group(title = stringResource(R.string.settings_v2_group_extensions)) {
        V2Entry(Icons.Default.Extension, stringResource(R.string.settings_extensions_title),
            stringResource(R.string.settings_extensions_subtitle), onClick = actions.onOpenExtensions)
    }
}

@Composable
private fun SecurityTab(
    state: AppSettings,
    allowedSiteCount: Int,
    actions: SettingsActions
) {
    V2Group(title = stringResource(R.string.settings_v2_group_tool_perm)) {
        V2ClickableRow(
            title = stringResource(R.string.settings_v2_tool_perm),
            subtitle = stringResource(R.string.settings_v2_tool_perm_desc),
            showChevron = false,
            onClick = {}
        )
        V2Segmented(
            options = ToolPermission.entries.map { stringResource(it.labelRes) },
            selectedIndex = ToolPermission.entries.indexOf(state.toolPermission),
            onSelect = { actions.onToolPermissionChange(ToolPermission.entries[it]) }
        )
        HorizontalDivider(
            thickness = 0.5.dp,
            modifier = Modifier.padding(top = Spacing.sm),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.38f)
        )
        V2Entry(Icons.Default.Build, stringResource(R.string.settings_v2_more_tools),
            stringResource(R.string.settings_v2_more_tools_desc), onClick = actions.onOpenTools)
        V2InsetDivider()
        V2Entry(Icons.Default.History, stringResource(R.string.records_title),
            stringResource(R.string.records_subtitle), onClick = actions.onOpenToolCallRecords)
    }
    V2Group(title = stringResource(R.string.settings_v2_group_web_script)) {
        V2SwitchRow(
            title = stringResource(R.string.settings_browser_eval_title),
            subtitle = stringResource(R.string.settings_browser_eval_desc),
            checked = state.browserEvalEnabled,
            onCheckedChange = actions.onBrowserEvalChange
        )
        if (state.browserEvalEnabled) {
            V2InsetDivider(startIndent = Spacing.lg)
            V2ClickableRow(
                title = stringResource(R.string.settings_browser_allow_title),
                subtitle = if (allowedSiteCount == 0) stringResource(R.string.settings_browser_allow_empty)
                else stringResource(R.string.settings_browser_allow_count, allowedSiteCount),
                indent = true,
                onClick = actions.onOpenBrowserSites
            )
        }
    }
}

@Composable
private fun DataTab(
    state: AppSettings,
    cacheSize: Long,
    attachBytes: Long,
    subAgentSessions: Int,
    actions: SettingsActions,
    onRequestClearCache: () -> Unit,
    onRequestReclaimAttachments: () -> Unit,
    /** 由 [SettingsScreen] 持有的弹窗开关：确认框本身也渲染在那一层。 */
    onRequestClearSubAgent: () -> Unit = {}
) {
    V2Group(title = stringResource(R.string.settings_v2_group_env)) {
        V2Entry(Icons.Default.Folder, stringResource(R.string.settings_workspace_title),
            if (state.activeWorkspaceUri.isNotBlank()) {
                state.workspaces.firstOrNull { it.uri == state.activeWorkspaceUri }?.name
                    ?: stringResource(R.string.settings_workspace_external)
            } else {
                state.localWorkspaces.firstOrNull { it.id == state.activeLocalWorkspaceId }?.name
                    ?: stringResource(R.string.workspace_picker_internal)
            }, onClick = actions.onOpenWorkspace)
        V2InsetDivider()
        V2Entry(Icons.Default.Computer, stringResource(R.string.settings_linux_title),
            stringResource(R.string.settings_linux_subtitle), onClick = actions.onOpenLinux)
    }
    V2Group(title = stringResource(R.string.settings_v2_group_backup)) {
        V2Entry(Icons.Default.History, stringResource(R.string.snapui_title),
            stringResource(R.string.snapui_settings_subtitle), onClick = actions.onOpenSnapshotHistory)
        V2InsetDivider()
        V2Entry(Icons.Default.Backup, stringResource(R.string.settings_backup_title),
            stringResource(R.string.settings_backup_subtitle), onClick = actions.onOpenBackup)
    }
    // 存储占用合并卡（原型 .storage-card）：总览 + 图例 + 占比条 + 统一带图标分项清理。
    V2Group(title = stringResource(R.string.settings_v2_group_storage)) {
        val total = cacheSize + attachBytes
        val cs = MaterialTheme.colorScheme
        val idleValueColor = cs.onSurfaceVariant.copy(alpha = 0.7f)
        Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.settings_v2_storage_total, formatSize(total)),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StorageLegendItem(
                        color = cs.primary,
                        label = stringResource(R.string.settings_v2_storage_attach_legend)
                    )
                    StorageLegendItem(
                        color = cs.tertiary,
                        label = stringResource(R.string.settings_v2_storage_cache_legend)
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            V2StorageBar(
                segments = listOf(
                    attachBytes to cs.primary,
                    cacheSize to cs.tertiary
                ),
                total = total
            )
            if (total == 0L) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.settings_v2_storage_clean_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant.copy(alpha = 0.72f)
                )
            }
        }
        HorizontalDivider(
            thickness = 0.5.dp,
            color = cs.outlineVariant.copy(alpha = 0.38f)
        )
        V2Entry(
            icon = Icons.Default.AttachFile,
            title = stringResource(R.string.settings_attach_title),
            value = stringResource(R.string.settings_v2_reclaimable, formatSize(attachBytes)),
            valueColor = if (attachBytes > 0L) cs.primary else idleValueColor,
            onClick = onRequestReclaimAttachments
        )
        V2InsetDivider()
        V2Entry(
            icon = Icons.Default.DeleteOutline,
            title = stringResource(R.string.settings_cache_title),
            value = formatSize(cacheSize),
            valueColor = if (cacheSize > 0L) cs.primary else idleValueColor,
            onClick = onRequestClearCache
        )
        // 1.23.108（批次 B-4）：子代理会话手动清理入口。
        // 只在这一类会话真的存在时才显示——没有的话这一行对用户毫无意义，
        // 反而让人误以为有东西没清干净。
        if (subAgentSessions > 0) {
            V2InsetDivider()
            V2Entry(
                icon = Icons.Default.AccountTree,
                title = stringResource(R.string.settings_subagent_sessions_title),
                value = stringResource(R.string.settings_subagent_sessions_count, subAgentSessions),
                valueColor = cs.primary,
                onClick = onRequestClearSubAgent
            )
        }
    }
    // 关于置底：收入分组卡片，与上方卡片语言统一，并由外层 LazyColumn 底部留白兜住安全区。
    V2Group(title = stringResource(R.string.settings_group_about)) {
        V2Entry(
            icon = Icons.Default.Info,
            title = "Tolvik",
            subtitle = stringResource(R.string.settings_version_subtitle, BuildConfig.VERSION_NAME),
            onClick = actions.onOpenAbout
        )
    }
}

@Composable
private fun StorageLegendItem(color: androidx.compose.ui.graphics.Color, label: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 通用小徽标（ProviderSettingsScreen 等复用；v2 重写时保留，避免破坏调用点）。 */
@Composable
internal fun Pill(text: String, container: androidx.compose.ui.graphics.Color, content: androidx.compose.ui.graphics.Color) {
    Surface(shape = RoundedCornerShape(Radius.sm), color = container) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

internal fun providerIcon(id: String): ImageVector = when (id) {
    "openai" -> Icons.Default.Bolt
    "deepseek" -> Icons.Default.Explore
    "kimi" -> Icons.Default.NightlightRound
    "qwen" -> Icons.Default.Cloud
    "zhipu" -> Icons.Default.Lightbulb
    "siliconflow" -> Icons.Default.Waves
    else -> Icons.Default.Tune
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

/**
 * 设置搜索的一个「功能入口」。
 */
private data class SettingsSearchModule(
    val title: String,
    val subtitle: String,
    val keywords: String,
    val open: () -> Unit
)

@Composable
private fun levelLabel(level: SettingsKeys.Level): String = stringResource(
    when (level) {
        SettingsKeys.Level.AUTO -> R.string.settings_level_auto
        SettingsKeys.Level.CONFIRM -> R.string.settings_level_confirm
        SettingsKeys.Level.PROPOSE -> R.string.settings_level_propose
    }
)

/**
 * 设置搜索结果（1.23.42）：两级结果。注册表机制不动。
 */
@Composable
private fun SettingsSearchResults(
    query: String,
    actions: SettingsActions,
    onClearSearch: () -> Unit
) {
    val q = query.trim()
    fun hit(vararg fields: String): Boolean = fields.any { it.contains(q, ignoreCase = true) }

    val allModules = listOf(
        SettingsSearchModule(
            stringResource(R.string.appearance_title),
            stringResource(R.string.settings_group_appearance),
            "外观 主题 颜色 深色 浅色 动态取色 长文本 文档 附件 theme appearance color palette dark light long text document",
            actions.onOpenAppearance
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_group_assistant),
            stringResource(R.string.settings_search_sub_assistant),
            "助手 人设 提示词 角色 persona assistant prompt",
            actions.onOpenAiAssistant
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_group_voice),
            stringResource(R.string.settings_search_sub_voice),
            "语音 朗读 识别 tts stt voice speech",
            actions.onOpenVoice
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_extensions_title),
            stringResource(R.string.settings_extensions_subtitle),
            "扩展 mcp 插件 技能 extension plugin skill",
            actions.onOpenExtensions
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_providers_title),
            stringResource(R.string.settings_group_model),
            "供应商 接口 地址 模型 密钥 provider api base url key",
            actions.onOpenModelConfig
        ),
        SettingsSearchModule(
            stringResource(R.string.param_preset_title),
            stringResource(R.string.param_preset_subtitle),
            "参数 预设 温度 思考 篇幅 节奏 preset temperature thinking verbosity",
            actions.onOpenParamPresets
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_default_model_title),
            stringResource(R.string.settings_search_sub_model),
            "默认模型 model context 上下文 温度 temperature",
            actions.onOpenDefaultModel
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_workspace_title),
            stringResource(R.string.settings_group_workspace),
            "工作区 文件夹 目录 workspace folder saf",
            actions.onOpenWorkspace
        ),
        SettingsSearchModule(
            stringResource(R.string.snapui_title),
            stringResource(R.string.snapui_settings_subtitle),
            "快照 历史 回滚 snapshot history",
            actions.onOpenSnapshotHistory
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_linux_title),
            stringResource(R.string.settings_linux_subtitle),
            "linux 终端 容器 命令行 terminal shell",
            actions.onOpenLinux
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_memory_title),
            stringResource(R.string.settings_memory_subtitle),
            "记忆 memory 整理 召回",
            actions.onOpenMemory
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_scheduled_title),
            stringResource(R.string.settings_scheduled_subtitle),
            "定时 计划 任务 schedule cron task",
            actions.onOpenScheduledTasks
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_subagent_title),
            stringResource(R.string.settings_search_sub_subagent),
            "子代理 分工 团队 subagent team 预算",
            actions.onOpenSubAgent
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_tools_title),
            stringResource(R.string.settings_group_permissions),
            "工具 权限 白名单 tool permission allowlist",
            actions.onOpenTools
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_device_title),
            stringResource(R.string.settings_device_subtitle),
            "设备 自动化 无障碍 截屏 shizuku root device automation",
            actions.onOpenDeviceAutomation
        ),
        SettingsSearchModule(
            stringResource(R.string.settings_backup_title),
            stringResource(R.string.settings_backup_subtitle),
            "备份 恢复 导入 导出 backup restore",
            actions.onOpenBackup
        ),
        SettingsSearchModule(
            stringResource(R.string.budget_title),
            stringResource(R.string.budget_entry_subtitle),
            "预算 token 统计 限额 budget usage",
            actions.onOpenBudget
        )
    )
    val modules = remember(q, allModules) {
        allModules.filter { hit(it.title, it.subtitle, it.keywords) }
    }

    val keys = remember(q) {
        SettingsKeys.all.filter {
            it.key.contains(q, ignoreCase = true) ||
                it.description.contains(q, ignoreCase = true) ||
                it.group.contains(q, ignoreCase = true)
        }.sortedBy { spec ->
            when {
                spec.key.equals(q, ignoreCase = true) -> 0
                spec.key.startsWith(q, ignoreCase = true) -> 1
                spec.key.contains(q, ignoreCase = true) -> 2
                else -> 3
            }
        }
    }

    val openGroup: (String) -> Unit = { group ->
        when {
            group.contains("外观") -> actions.onOpenAppearance()
            group.contains("供应商") -> actions.onOpenModelConfig()
            group.contains("模型与生成") -> actions.onOpenDefaultModel()
            group.contains("分工模型") || group.contains("子代理") -> actions.onOpenSubAgent()
            group.contains("安全") || group.contains("性能") -> actions.onOpenTools()
            group.contains("预算") -> actions.onOpenBudget()
            group.contains("记忆") -> actions.onOpenMemory()
            group.contains("工作区") -> actions.onOpenWorkspace()
            group.contains("对话") -> actions.onOpenAiAssistant()
            else -> actions.onOpenTools()
        }
        onClearSearch()
    }

    if (modules.isEmpty() && keys.isEmpty()) {
        Text(
            text = stringResource(R.string.settings_search_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 24.dp)
        )
        return
    }

    if (modules.isNotEmpty()) {
        V2Group(title = stringResource(R.string.settings_search_modules)) {
            modules.forEach { module ->
                V2Entry(Icons.Default.Tune, module.title, module.subtitle, onClick = {
                    module.open()
                    onClearSearch()
                })
            }
        }
    }

    if (keys.isNotEmpty()) {
        V2Group(title = stringResource(R.string.settings_search_keys, keys.size)) {
            keys.forEach { spec ->
                V2Entry(Icons.Default.Search, spec.description,
                    stringResource(R.string.settings_search_key_meta,
                        spec.key, "${levelLabel(spec.level)} · ${spec.group}"),
                    onClick = { openGroup(spec.group) })
            }
        }
    }
}
