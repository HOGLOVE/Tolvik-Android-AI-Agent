package com.mobileagent.ui.settings

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Compress
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Title
import androidx.compose.material.icons.filled.Translate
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.mobileagent.model.ProviderPreset
import com.mobileagent.ui.theme.Radius
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.agent.sidecar.SidecarKind
import com.mobileagent.agent.sidecar.SidecarPrompts
import com.mobileagent.data.prefs.setSidecarEnabled
import com.mobileagent.data.prefs.setSidecarPrompt
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ModelOption
import com.mobileagent.model.ModelTask
import com.mobileagent.model.formatModelRef
import com.mobileagent.model.knownProviderIds
import com.mobileagent.model.parseModelRef
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.panels.ModelPickerSheet
import com.mobileagent.ui.theme.Spacing
import kotlinx.coroutines.launch

/** 一个模型角色：key 用于读写设置，icon/title/subtitle 用于展示。 */
private data class RoleModelRow(
    val key: String,
    val icon: ImageVector,
    val titleRes: Int,
    val descRes: Int
)

/**
 * 一个任务级模型覆盖行。
 *
 * [task] 既是 [ModelTask] 里的常量，也是 AppSettings.taskModelOverrides 的键，改它等于改存盘格式。
 * [inheritsQuick] 只用于展示「继承（…）」的来源（true=快速模型，false=压缩模型），
 * 必须与 AppSettings.roleModelFor 的分派规则一致，否则界面说的和实际用的不是一个模型。
 */
private data class TaskModelRow(
    val task: String,
    val icon: ImageVector,
    val titleRes: Int,
    val inheritsQuick: Boolean
)

/**
 * 平铺列表里的一行：角色槽位与任务级覆盖混排，渲染口径由类型决定。
 *
 * 本页不再分「角色模型 / 任务级模型」两段——用户反馈分组让人误以为两套并列的配置，
 * 现在排成一条平铺列表。快速模型与其服务的两项任务相邻（快速模型 → 标题生成 / 记忆抽取）；
 * 压缩模型按用户要求下移到任务规划之后（上下文摘要 → 任务规划 → 压缩模型），
 * 所以压缩组的「继承（压缩模型）」引用指向上方隔了几行的槽位，靠文案里的槽位名辨认。
 */
private sealed class ModelRow {
    data class Role(val row: RoleModelRow) : ModelRow()
    data class Task(val row: TaskModelRow) : ModelRow()
}

private enum class DefaultModelFilter { ALL, CORE_AND_SIDECARS, SPECIALIZED }

/** 默认模型页（从 SettingsScreen.kt 拆出） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DefaultModelScreen(
    state: AppSettings,
    options: List<ModelOption>,
    onSetRoleModel: (String, String) -> Unit,
    onOpenProviderConfig: () -> Unit,
    onBack: () -> Unit
) {
    var pickingRole by remember { mutableStateOf<Pair<String, String>?>(null) }
    val chatRow = RoleModelRow("chat", Icons.AutoMirrored.Filled.Chat, R.string.role_chat, R.string.role_chat_desc)
    val quickRow = RoleModelRow("quick", Icons.Default.FlashOn, R.string.role_quick, R.string.role_quick_desc)
    val compressRow = RoleModelRow("compress", Icons.Default.Compress, R.string.role_compress, R.string.role_compress_desc)
    val current = mapOf(
        "chat" to state.model,
        "quick" to state.quickModel,
        "translate" to state.translateModel,
        "ocr" to state.ocrModel,
        "compress" to state.compressModel,
        "fallback" to state.fallbackModel,
        "image" to state.imageModel,
        "video" to state.videoModel
    )
    val providerIds = knownProviderIds(state)

    var pickingTask by remember { mutableStateOf<String?>(null) }
    // 任务级覆盖需要一个窄写入入口，但本页由三个导航图各自拼装，调用方只回传了
    // onSetRoleModel 这类单值回调，没有把 ViewModel 递进来。这里就地取 SettingsViewModel：
    // NavHost 目标里的 LocalViewModelStoreOwner 就是当前 NavBackStackEntry，
    // 拿到的与调用方 viewModel() 是同一个实例，所以既不用改三处调用方签名，
    // 也不会出现「状态来自 A 实例、写盘走 B 实例」的错位。
    val settingsVm: SettingsViewModel = viewModel()

    // 旁路能力的开关与提示词覆盖直接走 SettingsStore（与预算页同一做法）：这两张表只在
    // Agent 侧被读，不必进 SettingsViewModel 的 state 转发。传给 scope 的调用都包在
    // launch 里，写盘失败由 DataStore 自己处理，不会在组合期阻塞主线程。
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { ServiceLocator.from(context).settingsStore }
    // 正在编辑提示词的那一项；null = 没开弹层。
    var editingPrompt by remember { mutableStateOf<SidecarKind?>(null) }

    // 平铺顺序＝展示顺序。快速模型与其服务的两项任务仍连在一起；压缩模型按用户要求
    // 挪到任务规划之后（继承行在下方，行的「继承（压缩模型）」文案不变，语义仍是继承它）。
    // 新增任务角色时，这里与 AppSettings.roleModelFor 的分派要一起加。
    val rows: List<ModelRow> = listOf(
        ModelRow.Role(chatRow),
        ModelRow.Role(quickRow),
        ModelRow.Task(TaskModelRow(ModelTask.TITLE, Icons.Default.Title, R.string.task_model_title, inheritsQuick = true)),
        ModelRow.Task(TaskModelRow(ModelTask.MEMORY, Icons.Default.Memory, R.string.task_model_memory, inheritsQuick = true)),
        ModelRow.Task(TaskModelRow(ModelTask.SUMMARY, Icons.Default.Compress, R.string.task_model_summary, inheritsQuick = false)),
        ModelRow.Task(TaskModelRow(ModelTask.PLAN, Icons.Default.Checklist, R.string.task_model_plan, inheritsQuick = false)),
        ModelRow.Role(compressRow),
        ModelRow.Role(RoleModelRow("translate", Icons.Default.Translate, R.string.role_translate, R.string.role_translate_desc)),
        ModelRow.Role(RoleModelRow("ocr", Icons.Default.TextFields, R.string.role_ocr, R.string.role_ocr_desc)),
        ModelRow.Role(RoleModelRow("image", Icons.Default.Image, R.string.role_image, R.string.role_image_desc)),
        ModelRow.Role(RoleModelRow("video", Icons.Default.PlayArrow, R.string.role_video, R.string.role_video_desc)),
        ModelRow.Role(RoleModelRow("fallback", Icons.Default.SwapHoriz, R.string.role_fallback, R.string.role_fallback_desc))
    )
    val taskRows = rows.mapNotNull { (it as? ModelRow.Task)?.row }
    var filter by rememberSaveable { mutableStateOf(DefaultModelFilter.ALL) }
    val specializedKeys = remember { setOf("translate", "ocr", "image", "video", "fallback") }
    val providerNameById = remember(state.providerConfigs) {
        buildMap {
            ProviderPreset.ALL.forEach { put(it.id, it.displayName) }
            state.providerConfigs.forEach { cfg ->
                if (cfg.displayName.isNotBlank()) put(cfg.providerId, cfg.displayName)
            }
        }
    }
    fun providerNameForRef(raw: String): String? {
        if (raw.isBlank()) return null
        val pid = parseModelRef(raw, providerIds)?.providerId ?: return null
        return providerNameById[pid] ?: pid
    }
    val visibleRows = when (filter) {
        DefaultModelFilter.ALL -> rows
        DefaultModelFilter.CORE_AND_SIDECARS -> rows.filter {
            it is ModelRow.Task || (it is ModelRow.Role && it.row.key !in specializedKeys)
        }
        DefaultModelFilter.SPECIALIZED -> rows.filter {
            it is ModelRow.Role && it.row.key in specializedKeys
        }
    }
    val assignedRolesCount = current.entries.count { (k, v) -> k != "chat" && v.isNotBlank() }
    val enabledSidecarsCount = taskRows.count { tr ->
        if (tr.task == ModelTask.MEMORY) state.autoMemory else (state.sidecarEnabled[tr.task] ?: true)
    }
    val chatDisplayModel = state.model.ifBlank { stringResource(R.string.default_model_unset_role) }
    val chatProviderLabel = providerNameById[state.providerId] ?: state.providerId

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.default_model_screen_title)) },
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
                V2Card(
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.sm)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.default_model_overview_chat),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = chatDisplayModel,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (chatProviderLabel.isNotBlank()) {
                                    Text(
                                        text = stringResource(R.string.default_model_provider_tag, chatProviderLabel),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            TextButton(onClick = onOpenProviderConfig) {
                                Text(stringResource(R.string.default_model_manage_providers))
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(Radius.sm),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.weight(1f)
                            ) {
                                Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)) {
                                    Text(
                                        text = "$assignedRolesCount / 7",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    Text(
                                        text = stringResource(R.string.default_model_overview_roles),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(Radius.sm),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.weight(1f)
                            ) {
                                Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)) {
                                    Text(
                                        text = "$enabledSidecarsCount / ${taskRows.size}",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    Text(
                                        text = stringResource(R.string.default_model_overview_sidecars),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.page, vertical = Spacing.xs),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    FilterChip(
                        selected = filter == DefaultModelFilter.ALL,
                        onClick = { filter = DefaultModelFilter.ALL },
                        label = { Text(stringResource(R.string.default_model_filter_all)) }
                    )
                    FilterChip(
                        selected = filter == DefaultModelFilter.CORE_AND_SIDECARS,
                        onClick = { filter = DefaultModelFilter.CORE_AND_SIDECARS },
                        label = { Text(stringResource(R.string.default_model_filter_core)) }
                    )
                    FilterChip(
                        selected = filter == DefaultModelFilter.SPECIALIZED,
                        onClick = { filter = DefaultModelFilter.SPECIALIZED },
                        label = { Text(stringResource(R.string.default_model_filter_specialized)) }
                    )
                }

                V2Card {
                    visibleRows.forEachIndexed { index, item ->
                        if (index > 0) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = Spacing.lg + 38.dp + Spacing.md),
                                color = MaterialTheme.colorScheme.outlineVariant
                            )
                        }
                        when (item) {
                            is ModelRow.Role -> {
                                val role = item.row
                                val roleTitle = stringResource(role.titleRes)
                                val rawVal = current[role.key].orEmpty()
                                val boundProvider = providerNameForRef(rawVal)
                                val baseDesc = stringResource(role.descRes)
                                val effectiveSubtitle = if (boundProvider != null) {
                                    "$baseDesc · ${stringResource(R.string.default_model_provider_tag, boundProvider)}"
                                } else {
                                    baseDesc
                                }
                                V2Entry(
                                    icon = role.icon,
                                    title = roleTitle,
                                    subtitle = effectiveSubtitle,
                                    value = current[role.key].orEmpty().let { raw ->
                                        when {
                                            raw.isNotBlank() -> parseModelRef(raw, providerIds)?.model ?: raw
                                            role.key == "fallback" -> stringResource(R.string.default_model_no_fallback)
                                            role.key == "image" -> stringResource(R.string.default_model_no_image)
                                            role.key == "video" -> stringResource(R.string.default_model_no_video)
                                            else -> stringResource(R.string.default_model_unset_role)
                                        }
                                    },
                                    onClick = { pickingRole = role.key to roleTitle }
                                )
                            }

                            is ModelRow.Task -> {
                                val row = item.row
                                // 未覆盖时显示继承来源（组默认槽位名，而不是它最终回退到的对话模型）；
                                // 组默认槽位本身那两行已经把「未设置（用对话模型）」写清楚了，
                                // 任务行再说一遍对话模型只会让人以为快速/压缩槽位没有参与。
                                val inheritSource = stringResource(
                                    if (row.inheritsQuick) R.string.role_quick else R.string.role_compress
                                )
                                val override = state.taskModelOverrides[row.task].orEmpty().trim()
                                // 这一行任务对应的旁路能力项（title/memory/summary/plan），
                                // 角色行没有对应项，开关只在任务行出现。
                                val sidecarKind = SidecarKind.values().firstOrNull { it.key == row.task }
                                // 记忆抽取的开关就是既有的 AppSettings.autoMemory；其余三项读
                                // sidecarEnabled，缺键视为启用（见 AppSettings.sidecarEnabled）。
                                val sidecarOn = if (row.task == ModelTask.MEMORY) {
                                    state.autoMemory
                                } else {
                                    state.sidecarEnabled[row.task] ?: true
                                }
                                // 关闭态整行降到 55% 透明度，让「已停用」在扫视时可辨。
                                // 用 Column 同时容纳模型行与下方控件条：两者一起变暗，
                                // 修掉此前「上面一行灰、下面提示词按钮与开关仍全亮」的割裂。
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .alpha(if (sidecarOn) 1f else 0.55f)
                                ) {
                                    val taskBoundProvider = providerNameForRef(override)
                                    V2Entry(
                                        icon = row.icon,
                                        title = stringResource(row.titleRes),
                                        subtitle = taskBoundProvider?.let {
                                            stringResource(R.string.default_model_provider_tag, it)
                                        },
                                        value = if (override.isEmpty()) {
                                            stringResource(R.string.task_model_inherit, inheritSource)
                                        } else {
                                            parseModelRef(override, providerIds)?.model ?: override
                                        },
                                        onClick = { pickingTask = row.task },
                                        trailing = {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                // 已覆盖时给一键恢复继承，不必再进弹层找「继承」选项：
                                                // 传空串＝删除该键，见 SettingsViewModel.setTaskModelOverride。
                                                if (override.isNotEmpty()) {
                                                    IconButton(onClick = { settingsVm.setTaskModelOverride(row.task, "") }) {
                                                        Icon(
                                                            imageVector = Icons.Default.Close,
                                                            contentDescription = stringResource(R.string.task_model_clear),
                                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                                Icon(
                                                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.outline,
                                                    modifier = Modifier.padding(start = 4.dp)
                                                )
                                            }
                                        }
                                    )
                                // 第二行只放旁路能力开关与提示词入口：第一行原有的
                                // 图标/标题/模型值/箭头不动，模型选择按钮不会被挤掉；
                                // 左侧起点与标题列对齐，读起来仍是同一项的附属控件。
                                // 原先这里重复四遍的说明长句已删，统一说明移到页面底部。
                                if (sidecarKind != null) {
                                    val kind = sidecarKind
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = Spacing.lg + 38.dp + Spacing.md, end = Spacing.lg, bottom = Spacing.sm),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        V2ActionChip(
                                            icon = Icons.Default.Edit,
                                            text = stringResource(R.string.task_sidecar_prompt_edit),
                                            // 已有自定义提示词时点亮胶囊，让「这项被覆盖过」
                                            // 在列表里直接可辨，不必点进弹层才知道。
                                            accent = state.sidecarPrompts[kind.key].orEmpty().isNotBlank(),
                                            onClick = { editingPrompt = kind }
                                        )
                                        Spacer(Modifier.weight(1f))
                                        Switch(
                                            checked = sidecarOn,
                                            onCheckedChange = { enabled ->
                                                // 记忆抽取改写既有的 autoMemory，不写 sidecarEnabled 的
                                                // memory 键，避免两个开关管同一件事。
                                                if (kind == SidecarKind.MEMORY) {
                                                    settingsVm.setAutoMemory(enabled)
                                                } else {
                                                    scope.launch { store.setSidecarEnabled(kind, enabled) }
                                                }
                                            }
                                        )
                                    }
                                }
                                }   // Column 收尾：模型行与控件条同属一个变暗容器
                            }
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.default_model_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp, top = 6.dp)
                )
                Text(
                    text = stringResource(R.string.task_sidecar_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.xs)
                )
            }
        }
    }

    pickingRole?.let { (key, title) ->
        val storedValue = current[key].orEmpty()
        val selectedRef = parseModelRef(storedValue, providerIds)
        ModelPickerSheet(
            currentModel = selectedRef?.model ?: storedValue,
            options = options,
            title = title,
            allowDefault = key != "chat",
            defaultLabel = when (key) {
                "fallback" -> stringResource(R.string.default_model_no_fallback)
                "image" -> stringResource(R.string.default_model_no_image)
                "video" -> stringResource(R.string.default_model_no_video)
                else -> stringResource(R.string.model_picker_use_chat)
            },
            currentProviderId = selectedRef?.providerId ?: state.providerId,
            onSelect = { option ->
                // 所有模型角色（包括主对话）都先携带 providerId；路由层会把主对话选项
                // 原子切换为对应供应商槽位，其它角色则保存为 providerId@model。
                val stored = if (option.model.isBlank()) ""
                    else formatModelRef(option.providerId, option.model)
                onSetRoleModel(key, stored)
                pickingRole = null
            },
            onManage = {
                pickingRole = null
                onOpenProviderConfig()
            },
            onDismiss = { pickingRole = null }
        )
    }

    // 任务级覆盖与角色行共用同一个弹层：默认项（allowDefault）就是「继承」，
    // 选它等于清空该键，与行尾的一键恢复继承语义相同。
    pickingTask?.let { task ->
        val storedValue = state.taskModelOverrides[task].orEmpty()
        val selectedRef = parseModelRef(storedValue, providerIds)
        val row = taskRows.firstOrNull { it.task == task }
        if (row != null) {
            ModelPickerSheet(
                currentModel = selectedRef?.model ?: storedValue,
                options = options,
                title = stringResource(row.titleRes),
                allowDefault = true,
                defaultLabel = stringResource(
                    R.string.task_model_inherit,
                    stringResource(if (row.inheritsQuick) R.string.role_quick else R.string.role_compress)
                ),
                currentProviderId = selectedRef?.providerId ?: state.providerId,
                onSelect = { option ->
                    // 与角色行同一套存法：providerId@model；空模型＝恢复继承。
                    val stored = if (option.model.isBlank()) ""
                        else formatModelRef(option.providerId, option.model)
                    settingsVm.setTaskModelOverride(task, stored)
                    pickingTask = null
                },
                onManage = {
                    pickingTask = null
                    onOpenProviderConfig()
                },
                onDismiss = { pickingTask = null }
            )
        }
    }

    // 提示词覆盖：弹层只改「指令正文」，内置默认值在顶部灰色区只读预览。
    // 保存/恢复默认都走 SettingsStore.setSidecarPrompt（空白值＝删键，回退内置默认）。
    editingPrompt?.let { kind ->
        val row = taskRows.firstOrNull { it.task == kind.key }
        if (row != null) {
            val taskTitle = stringResource(row.titleRes)
            var draft by remember(kind) { mutableStateOf(state.sidecarPrompts[kind.key].orEmpty()) }
            AppAlertDialog(
                onDismissRequest = { editingPrompt = null },
                title = { Text(stringResource(R.string.task_sidecar_prompt_title, taskTitle)) },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = stringResource(R.string.task_sidecar_prompt_default_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                        ) {
                            Text(
                                text = defaultSidecarPrompt(kind),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(Spacing.md)
                            )
                        }
                        Text(
                            text = stringResource(R.string.task_sidecar_prompt_override_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            minLines = 6,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = stringResource(R.string.task_sidecar_prompt_material_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                },
                confirmButton = {
                    Row {
                        AppDialogConfirmButton(onClick = {
                            // 空串＝清除覆盖，落盘形态与「从没配过」一致。
                            scope.launch { store.setSidecarPrompt(kind, "") }
                            editingPrompt = null
                        }, danger = true) { Text(stringResource(R.string.task_sidecar_prompt_reset)) }
                        AppDialogConfirmButton(onClick = {
                            // trim 后为空同样视为恢复默认（setSidecarPrompt 对空白值做删键）。
                            scope.launch { store.setSidecarPrompt(kind, draft.trim()) }
                            editingPrompt = null
                        }) { Text(stringResource(R.string.task_sidecar_prompt_save)) }
                    }
                },
                dismissButton = {
                    AppDialogDismissButton(onClick = { editingPrompt = null }) {
                        Text(stringResource(R.string.task_sidecar_prompt_cancel))
                    }
                }
            )
        }
    }
}

/**
 * 某一项的「内置默认提示词」预览文本（只读）。
 *
 * 实参是中文占位，只为在弹层里展示默认指令正文，不会真的发请求；运行期用户问题、
 * 助手回答、记忆块、对话/任务原文都会自动附在提示词后面。
 */
private fun defaultSidecarPrompt(kind: SidecarKind): String = when (kind) {
    SidecarKind.TITLE -> SidecarPrompts.Default.title("（此处是用户问题）", "（此处是助手回答）")
    SidecarKind.MEMORY -> SidecarPrompts.Default.memory("（此处是已有记忆）", "（此处是本次对话）")
    SidecarKind.SUMMARY -> SidecarPrompts.Default.summary(null, "（此处是新增对话）", false)
    SidecarKind.PLAN -> SidecarPrompts.Default.plan("（此处是任务原文）")
}