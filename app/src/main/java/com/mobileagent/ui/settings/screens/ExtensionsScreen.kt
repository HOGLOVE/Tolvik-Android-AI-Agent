package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.DistributedRoles
import com.mobileagent.model.BUNDLED_PLUGINS
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.McpServerConfig
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PLUGIN_JS
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillOrigin
import com.mobileagent.model.SkillSortOrder
import com.mobileagent.model.TRANSPORT_HTTP
import com.mobileagent.model.pluginProviderId
import com.mobileagent.model.querySkills
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Card
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExtensionsScreen(
    mcpServers: List<McpServerConfig>,
    skills: List<SkillConfig>,
    plugins: List<InstalledPlugin>,
    busy: Boolean,
    message: String?,
    scheduledTaskSkillCounts: Map<String, Int> = emptyMap(),
    activeProviderId: String = "",
    preferredReadUrlAdapter: String = "",
    onSaveServer: (McpServerConfig) -> Unit,
    onDeleteServer: (String) -> Unit,
    onSetServerEnabled: (McpServerConfig, Boolean) -> Unit,
    onRefreshServer: (String) -> Unit,
    onImportSkill: (Uri) -> Unit,
    onSaveSkill: (SkillConfig) -> Unit,
    onSetSkillEnabled: (SkillConfig, Boolean) -> Unit,
    onDuplicateSkill: (String) -> Unit = {},
    onDeleteSkill: (String) -> Unit,
    onInstallPlugin: (Uri) -> Unit,
    onInstallBundledPlugin: (String) -> Unit,
    onSetPluginEnabled: (InstalledPlugin, Boolean) -> Unit,
    onTrustPlugin: (InstalledPlugin) -> Unit,
    onDeletePlugin: (String) -> Unit,
    onOpenPluginDetail: (String) -> Unit = {},
    onOpenPluginUi: (String) -> Unit,
    onNotifyNoPluginUi: () -> Unit = {},
    onImportExternalPackage: (Uri) -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var editingServer by remember { mutableStateOf<McpServerConfig?>(null) }
    var editingSkill by remember { mutableStateOf<SkillConfig?>(null) }
    var editingSkillIsNew by remember { mutableStateOf(false) }
    var inspectingSkillId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteSkill by remember { mutableStateOf<SkillConfig?>(null) }
    var skillAddMenuExpanded by remember { mutableStateOf(false) }

    val enabledTotal = remember(mcpServers, skills, plugins) {
        mcpServers.count { it.enabled && it.tools.isNotEmpty() } +
            skills.count { it.enabled } +
            plugins.count { it.enabled }
    }
    val tabTitles = listOf(
        "${stringResource(R.string.ext_tab_enabled)} ($enabledTotal)",
        "MCP (${mcpServers.size})",
        "Skill (${skills.size})",
        "${stringResource(R.string.ext_tab_plugins)} (${plugins.size})"
    )

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(onImportSkill) }
    val pluginLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(onInstallPlugin) }
    val externalLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(onImportExternalPackage) }

    val startCreateSkill = {
        editingSkill = newSkill()
        editingSkillIsNew = true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_extensions_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    when (tab) {
                        1 -> IconButton(onClick = { editingServer = newServer() }) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.ext_add_mcp))
                        }

                        2 -> Box {
                            IconButton(onClick = { skillAddMenuExpanded = true }) {
                                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.ext_skill_new))
                            }
                            DropdownMenu(
                                expanded = skillAddMenuExpanded,
                                onDismissRequest = { skillAddMenuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.ext_skill_new)) },
                                    onClick = {
                                        skillAddMenuExpanded = false
                                        startCreateSkill()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.ext_import_skill_md)) },
                                    onClick = {
                                        skillAddMenuExpanded = false
                                        importLauncher.launch(arrayOf("*/*"))
                                    }
                                )
                            }
                        }

                        3 -> IconButton(onClick = { pluginLauncher.launch(arrayOf("*/*")) }) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.ext_install_plugin))
                        }
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
                TabRow(selectedTabIndex = tab) {
                    tabTitles.forEachIndexed { index, title ->
                        Tab(
                            selected = tab == index,
                            onClick = { tab = index },
                            text = { Text(title, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                }

                Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    message?.let { msg ->
                        val isErrorMsg = msg.contains("失败") ||
                            msg.contains("错误") ||
                            msg.contains("fail", ignoreCase = true) ||
                            msg.contains("error", ignoreCase = true)
                        Surface(
                            shape = RoundedCornerShape(Radius.md),
                            color = if (isErrorMsg) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
                            } else {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            },
                            border = BorderStroke(
                                1.dp,
                                if (isErrorMsg) {
                                    MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
                                } else {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.page, vertical = Spacing.sm)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = Spacing.md, end = Spacing.xs, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isErrorMsg) {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    } else {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = onDismissMessage) {
                                    Text(stringResource(R.string.common_close))
                                }
                            }
                        }
                    }

                    when (tab) {
                        0 -> EnabledTab(mcpServers, skills, plugins, onJumpToTab = { tab = it })
                        1 -> McpTab(
                            servers = mcpServers,
                            busy = busy,
                            onSetEnabled = onSetServerEnabled,
                            onRefresh = onRefreshServer,
                            onDelete = onDeleteServer,
                            onEdit = { editingServer = it }
                        )

                        2 -> SkillTab(
                            skills = skills,
                            onCreateNew = startCreateSkill,
                            onImport = { importLauncher.launch(arrayOf("*/*")) },
                            onInspect = { inspectingSkillId = it.id },
                            onSetEnabled = onSetSkillEnabled,
                            onEdit = {
                                editingSkill = it
                                editingSkillIsNew = false
                            },
                            onDuplicate = onDuplicateSkill,
                            onRequestDelete = { pendingDeleteSkill = it }
                        )

                        else -> PluginTab(
                            plugins = plugins,
                            activeProviderId = activeProviderId,
                            preferredReadUrlAdapter = preferredReadUrlAdapter,
                            onInstall = { pluginLauncher.launch(arrayOf("*/*")) },
                            onImportExternal = { externalLauncher.launch(arrayOf("*/*")) },
                            onInstallBundled = onInstallBundledPlugin,
                            onSetEnabled = onSetPluginEnabled,
                            onTrust = onTrustPlugin,
                            onDelete = onDeletePlugin,
                            onOpenDetail = onOpenPluginDetail,
                            onOpenUi = onOpenPluginUi,
                            onNotifyNoPluginUi = onNotifyNoPluginUi
                        )
                    }
                }
            }
        }
    }

    editingServer?.let { server ->
        McpServerEditor(
            server = server,
            onSave = { onSaveServer(it); editingServer = null },
            onCancel = { editingServer = null }
        )
    }

    editingSkill?.let { skill ->
        val existingNames = remember(skills, skill.id) {
            skills.filter { it.id != skill.id }.map { it.name.trim() }.toSet()
        }
        SkillEditor(
            skill = skill,
            isNew = editingSkillIsNew,
            existingNames = existingNames,
            onSave = {
                onSaveSkill(it)
                editingSkill = null
                editingSkillIsNew = false
            },
            onCancel = {
                editingSkill = null
                editingSkillIsNew = false
            }
        )
    }

    val inspectingSkill = inspectingSkillId?.let { id -> skills.firstOrNull { it.id == id } }
    inspectingSkill?.let { skill ->
        SkillDetailSheet(
            skill = skill,
            onSetEnabled = { enabled -> onSetSkillEnabled(skill, enabled) },
            onEdit = {
                inspectingSkillId = null
                editingSkill = skill
                editingSkillIsNew = false
            },
            onDuplicateLocal = {
                inspectingSkillId = null
                onDuplicateSkill(skill.id)
            },
            onDelete = {
                inspectingSkillId = null
                pendingDeleteSkill = skill
            },
            onDismiss = { inspectingSkillId = null }
        )
    }

    pendingDeleteSkill?.let { skill ->
        val taskCount = scheduledTaskSkillCounts[skill.id] ?: 0
        val roleCount = remember(skill) { DistributedRoles.collect(listOf(skill)).size }
        val resCount = skill.resources.size
        AppAlertDialog(
            onDismissRequest = { pendingDeleteSkill = null },
            title = { Text(stringResource(R.string.ext_skill_delete_title, skill.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(stringResource(R.string.ext_skill_delete_message))
                    if (taskCount > 0) {
                        Text(
                            text = stringResource(R.string.ext_skill_delete_impact_tasks, taskCount),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (roleCount > 0) {
                        Text(
                            text = stringResource(R.string.ext_skill_delete_impact_roles, roleCount),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (resCount > 0) {
                        Text(
                            text = stringResource(R.string.ext_skill_delete_impact_resources, resCount),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        onDeleteSkill(skill.id)
                        pendingDeleteSkill = null
                    }, danger = true) {
                    Text(stringResource(R.string.common_delete))
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingDeleteSkill = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun EnabledTab(
    servers: List<McpServerConfig>,
    skills: List<SkillConfig>,
    plugins: List<InstalledPlugin>,
    onJumpToTab: (Int) -> Unit
) {
    val enabledServers = remember(servers) { servers.filter { it.enabled && it.tools.isNotEmpty() } }
    val enabledSkills = remember(skills) { skills.filter { it.enabled } }
    val enabledPlugins = remember(plugins) { plugins.filter { it.enabled } }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.page, vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            ExtensionSummaryTile(
                label = stringResource(R.string.ext_summary_mcp),
                enabledCount = enabledServers.size,
                totalCount = servers.size,
                onClick = { onJumpToTab(1) },
                modifier = Modifier.weight(1f)
            )
            ExtensionSummaryTile(
                label = stringResource(R.string.ext_summary_skill),
                enabledCount = enabledSkills.size,
                totalCount = skills.size,
                onClick = { onJumpToTab(2) },
                modifier = Modifier.weight(1f)
            )
            ExtensionSummaryTile(
                label = stringResource(R.string.ext_summary_plugin),
                enabledCount = enabledPlugins.size,
                totalCount = plugins.size,
                onClick = { onJumpToTab(3) },
                modifier = Modifier.weight(1f)
            )
        }
        if (enabledServers.isEmpty() && enabledSkills.isEmpty() && enabledPlugins.isEmpty()) {
            Placeholder(stringResource(R.string.ext_enabled_empty))
            return
        }
        if (enabledServers.isNotEmpty()) {
            V2Group(title = "${stringResource(R.string.ext_enabled_mcp_heading)} · ${enabledServers.size}") {
                enabledServers.forEachIndexed { idx, server ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    }
                    EnabledOverviewRow(
                        title = server.name,
                        subtitle = stringResource(
                            R.string.ext_tools_count,
                            server.tools.size,
                            server.tools.joinToString { it.name }
                        ).take(120),
                        onClick = { onJumpToTab(1) }
                    )
                }
            }
        }
        if (enabledSkills.isNotEmpty()) {
            V2Group(title = "${stringResource(R.string.ext_skill_heading)} · ${enabledSkills.size}") {
                enabledSkills.forEachIndexed { idx, skill ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    }
                    EnabledOverviewRow(
                        title = skill.name,
                        subtitle = null,
                        onClick = { onJumpToTab(2) }
                    )
                }
            }
        }
        if (enabledPlugins.isNotEmpty()) {
            V2Group(title = "${stringResource(R.string.ext_enabled_plugins_heading)} · ${enabledPlugins.size}") {
                enabledPlugins.forEachIndexed { idx, plugin ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    }
                    EnabledOverviewRow(
                        title = plugin.manifest.name.ifBlank { plugin.manifest.id },
                        subtitle = null,
                        onClick = { onJumpToTab(3) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ExtensionSummaryTile(
    label: String,
    enabledCount: Int,
    totalCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "$enabledCount / $totalCount",
                style = MaterialTheme.typography.titleMedium,
                color = if (enabledCount > 0) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
        }
    }
}

@Composable
private fun EnabledOverviewRow(
    title: String,
    subtitle: String?,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun McpTab(
    servers: List<McpServerConfig>,
    busy: Boolean,
    onSetEnabled: (McpServerConfig, Boolean) -> Unit,
    onRefresh: (String) -> Unit,
    onDelete: (String) -> Unit,
    onEdit: (McpServerConfig) -> Unit
) {
    if (servers.isEmpty()) {
        Placeholder(stringResource(R.string.ext_mcp_empty))
        return
    }
    servers.forEach { server ->
        androidx.compose.runtime.key(server.id) {
        V2Card(
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 6.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = server.name, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = "${server.transport} · ${server.url.ifBlank { server.command }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                        Text(
                            text = stringResource(R.string.ext_tools_discovered, server.tools.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = server.enabled, onCheckedChange = { onSetEnabled(server, it) })
                }
                var menuExpanded by remember(server.id) { mutableStateOf(false) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { onRefresh(server.id) }, enabled = !busy) {
                        Text(if (busy) stringResource(R.string.ext_refreshing) else stringResource(R.string.ext_refresh_tools))
                    }
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = stringResource(R.string.chat_cd_more)
                            )
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ext_edit)) },
                                onClick = {
                                    menuExpanded = false
                                    onEdit(server)
                                }
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(R.string.common_delete),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                },
                                onClick = {
                                    menuExpanded = false
                                    onDelete(server.id)
                                }
                            )
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun SkillTab(
    skills: List<SkillConfig>,
    onCreateNew: () -> Unit,
    onImport: () -> Unit,
    onInspect: (SkillConfig) -> Unit,
    onSetEnabled: (SkillConfig, Boolean) -> Unit,
    onEdit: (SkillConfig) -> Unit,
    onDuplicate: (String) -> Unit,
    onRequestDelete: (SkillConfig) -> Unit
) {
    // 搜索词与排序方式只活在这个标签页里，切走再回来重置——技能列表通常很短，不值得持久化。
    var query by rememberSaveable { mutableStateOf("") }
    var sortOrder by rememberSaveable { mutableStateOf(SkillSortOrder.IMPORTED) }
    val visible = remember(skills, query, sortOrder) { querySkills(skills, query, sortOrder) }

    Text(
        text = stringResource(R.string.ext_skills_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.sm)
    )
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        TextButton(onClick = onCreateNew, modifier = Modifier.padding(start = Spacing.sm)) {
            Text(stringResource(R.string.ext_skill_new))
        }
        TextButton(onClick = onImport) {
            Text(stringResource(R.string.ext_import_skill_md))
        }
    }

    if (skills.isEmpty()) {
        Placeholder(stringResource(R.string.ext_skills_empty))
        return
    }

    // 技能多于 1 个才显示搜索/排序：只有一个技能时这行纯属噪音。
    if (skills.size > 1) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(R.string.ext_skill_search_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.xs)
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            modifier = Modifier.padding(horizontal = Spacing.md)
        ) {
            Text(
                text = stringResource(R.string.ext_skill_sort_label),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(onClick = { sortOrder = SkillSortOrder.IMPORTED }) {
                Text(
                    text = stringResource(R.string.ext_skill_sort_imported),
                    color = if (sortOrder == SkillSortOrder.IMPORTED) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            TextButton(onClick = { sortOrder = SkillSortOrder.NAME }) {
                Text(
                    text = stringResource(R.string.ext_skill_sort_name),
                    color = if (sortOrder == SkillSortOrder.NAME) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }

    if (visible.isEmpty()) {
        Placeholder(stringResource(R.string.ext_skill_search_empty))
        return
    }

    visible.forEach { skill ->
        androidx.compose.runtime.key(skill.id) {
        val roleCount = remember(skill) { DistributedRoles.collect(listOf(skill)).size }
        val metaParts = buildList {
            if (skill.resources.isNotEmpty()) add(stringResource(R.string.ext_skill_resources, skill.resources.size))
            if (skill.paths.isNotEmpty()) add(stringResource(R.string.ext_skill_paths_count, skill.paths.size))
            if (roleCount > 0) add(stringResource(R.string.ext_skill_roles_count, roleCount))
        }
        V2Card(
            modifier = Modifier
                .padding(horizontal = Spacing.page, vertical = 6.dp)
                .clickable { onInspect(skill) }
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            Text(
                                text = skill.name,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            StatusBadge(text = skillOriginLabel(skill.origin))
                        }
                        Text(
                            text = skill.description.ifBlank { stringResource(R.string.ext_no_description) },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(checked = skill.enabled, onCheckedChange = { onSetEnabled(skill, it) })
                }
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                var menuExpanded by remember(skill.id) { mutableStateOf(false) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (skill.isReadOnlyOrigin) {
                        TextButton(onClick = { onDuplicate(skill.id) }) {
                            Text(stringResource(R.string.ext_skill_duplicate_local))
                        }
                    } else {
                        TextButton(onClick = { onEdit(skill) }) {
                            Text(stringResource(R.string.ext_edit))
                        }
                        Box {
                            IconButton(onClick = { menuExpanded = true }) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = stringResource(R.string.chat_cd_more)
                                )
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.ext_skill_duplicate_local)) },
                                    onClick = {
                                        menuExpanded = false
                                        onDuplicate(skill.id)
                                    }
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = stringResource(R.string.common_delete),
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onRequestDelete(skill)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun PluginTab(
    plugins: List<InstalledPlugin>,
    activeProviderId: String,
    preferredReadUrlAdapter: String,
    onInstall: () -> Unit,
    onImportExternal: () -> Unit,
    onInstallBundled: (String) -> Unit,
    onSetEnabled: (InstalledPlugin, Boolean) -> Unit,
    onTrust: (InstalledPlugin) -> Unit,
    onDelete: (String) -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenUi: (String) -> Unit,
    onNotifyNoPluginUi: () -> Unit
) {
    var trusting by remember { mutableStateOf<InstalledPlugin?>(null) }
    var pendingDelete by remember { mutableStateOf<InstalledPlugin?>(null) }

    Text(
        text = stringResource(R.string.ext_plugins_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.sm)
    )
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        TextButton(onClick = onInstall, modifier = Modifier.padding(start = Spacing.sm)) {
            Text(stringResource(R.string.ext_install_zip))
        }
        TextButton(onClick = onImportExternal) {
            Text(stringResource(R.string.ext_import_external))
        }
    }

    Text(
        text = stringResource(R.string.ext_bundled_examples),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(start = Spacing.lg, top = Spacing.md)
    )
    BUNDLED_PLUGINS.forEach { example ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "${example.title} · ${example.description}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(start = Spacing.lg)
            )
            TextButton(onClick = { onInstallBundled(example.assetId) }) { Text(stringResource(R.string.ext_install)) }
        }
    }

    if (plugins.isEmpty()) {
        Placeholder(stringResource(R.string.ext_plugins_empty))
        return
    }

    plugins.forEach { plugin ->
        androidx.compose.runtime.key(plugin.manifest.id) {
        val isCode = plugin.manifest.kind != PLUGIN_DECLARATIVE
        val hasCustomUi = plugin.manifest.kind == PLUGIN_JS
        V2Card(
            modifier = Modifier
                .padding(horizontal = Spacing.page, vertical = 6.dp)
                .clickable { onOpenDetail(plugin.manifest.id) }
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${plugin.manifest.name} v${plugin.manifest.version}",
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = kindLabel(plugin.manifest.kind) +
                                plugin.manifest.description.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(
                        checked = plugin.enabled,
                        onCheckedChange = { on ->
                            if (on && isCode && !plugin.trusted) trusting = plugin
                            else onSetEnabled(plugin, on)
                        }
                    )
                }
                if (isCode && !plugin.trusted) {
                    Text(
                        text = stringResource(R.string.ext_plugin_trust_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    TextButton(onClick = { trusting = plugin }) { Text(stringResource(R.string.ext_confirm_trust)) }
                }
                if (plugin.sourceUrl.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.ext_plugin_source, plugin.sourceUrl),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    TextButton(onClick = { onOpenDetail(plugin.manifest.id) }) {
                        Text(stringResource(R.string.ext_plugin_detail_title))
                    }
                    if (hasCustomUi) {
                        TextButton(
                            onClick = {
                                if (!isCode || plugin.trusted) onOpenUi(plugin.manifest.id)
                                else onNotifyNoPluginUi()
                            },
                            enabled = !isCode || plugin.trusted
                        ) { Text(stringResource(R.string.ext_open_ui)) }
                    }
                    TextButton(onClick = { pendingDelete = plugin }) {
                        Text(
                            text = stringResource(R.string.ext_plugin_uninstall),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
        }
    }

    trusting?.let { plugin ->
        AppAlertDialog(
            onDismissRequest = { trusting = null },
            title = { Text(stringResource(R.string.ext_trust_dialog_title)) },
            text = { Text(stringResource(R.string.ext_trust_dialog_message, plugin.manifest.name)) },
            confirmButton = {
                AppDialogConfirmButton(onClick = { onTrust(plugin); trusting = null }) { Text(stringResource(R.string.ext_trust_and_enable)) }
            },
            dismissButton = { AppDialogDismissButton(onClick = { trusting = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    pendingDelete?.let { plugin ->
        val isActiveProvider = activeProviderId == pluginProviderId(plugin.manifest.id)
        val isPreferredWeb = preferredReadUrlAdapter == "plugin:${plugin.manifest.id}"
        AppAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.ext_plugin_delete_title, plugin.manifest.name.ifBlank { plugin.manifest.id })) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(stringResource(R.string.ext_plugin_delete_message))
                    if (isActiveProvider) {
                        Text(
                            text = stringResource(R.string.ext_plugin_delete_impact_provider),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (isPreferredWeb) {
                        Text(
                            text = stringResource(R.string.ext_plugin_delete_impact_web),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        onDelete(plugin.manifest.id)
                        pendingDelete = null
                    }, danger = true) {
                    Text(stringResource(R.string.ext_plugin_uninstall))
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

@Composable
private fun kindLabel(kind: String): String = when (kind) {
    PLUGIN_JS -> stringResource(R.string.ext_kind_js)
    com.mobileagent.model.PLUGIN_DYNAMIC -> stringResource(R.string.ext_kind_dynamic)
    else -> stringResource(R.string.ext_kind_declarative)
}

private fun newServer(): McpServerConfig = McpServerConfig(
    id = UUID.randomUUID().toString(),
    name = "",
    transport = TRANSPORT_HTTP
)

private fun newSkill(): SkillConfig = SkillConfig(
    id = UUID.randomUUID().toString(),
    name = "",
    description = "",
    content = "",
    enabled = true,
    origin = SkillOrigin.LOCAL
)
