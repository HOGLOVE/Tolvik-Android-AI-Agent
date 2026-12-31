package com.mobileagent.ui.chat.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.QueryStats
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Star
import com.mobileagent.ui.panels.AppConfirmDialog
import com.mobileagent.ui.panels.AppDialogTone
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.mobileagent.R
import com.mobileagent.model.SessionEntity
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.theme.Spacing
import kotlin.math.roundToInt

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SessionSidebarContent(
    sessions: List<SessionEntity>,
    currentId: Long?,
    /** 处于「未完成」状态的会话 id，用来打 ⚡ 徽标。 */
    interruptedSessionIds: Set<Long>,
    onSelect: (Long) -> Unit,
    onDelete: (Long) -> Unit,
    onContinueWithContext: (Long) -> Unit,
    onClose: () -> Unit,
    onNewSession: () -> Unit,
    assistantName: String,
    onOpenAssistant: () -> Unit,
    onOpenFavorites: () -> Unit,
    onOpenTokenStats: () -> Unit,
    onCompareBranch: (Long) -> Unit,
    /**
     * 长按菜单「重新生成标题」：交给 ChatViewModel 走「占位 → 生成 → 落库」流程。
     * 第二参数 overwriteUserTitle：true 表示用户在二次确认弹窗里明确同意覆盖人工标题。
     */
    onRegenerateTitle: (Long, Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    showCloseButton: Boolean = true
) {
    // 人工命名的会话（titleSource == "user"）必须先弹二次确认：这里存待确认的会话 id。
    // null = 没有待确认的会话，不渲染对话框。
    var confirmRegenerateId by remember { mutableStateOf<Long?>(null) }
    // 删除会话的二次确认：菜单点击只记下 id，真正删除在 AlertDialog 里确认之后才发生。
    var confirmDeleteId by remember { mutableStateOf<Long?>(null) }
    // 长按菜单改为抽屉级状态：挂在 item 里的 DropdownMenu 会被 LazyColumn 裁切、位置漂到屏幕左下，
    // 所以只记「哪个会话」+「卡片在窗口中的位置」，由根 Box 里的 Popup 按显式坐标渲染。
    var menuSessionId by remember { mutableStateOf<Long?>(null) }
    var menuAnchor by remember { mutableStateOf<Rect?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var onlyUnfinished by rememberSaveable { mutableStateOf(false) }
    val itemBounds = remember { HashMap<Long, Rect>() }
    LaunchedEffect(sessions) {
        val validIds = sessions.mapTo(HashSet()) { it.id }
        itemBounds.keys.retainAll(validIds)
    }

    // 菜单要用的会话对象；会话被删除或被筛掉后查不到，就把菜单状态清掉，避免渲染空菜单。
    val menuSession = menuSessionId?.let { id -> sessions.firstOrNull { it.id == id } }
    LaunchedEffect(menuSessionId, menuSession) {
        if (menuSessionId != null && menuSession == null) {
            menuSessionId = null
            menuAnchor = null
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // 关菜单（选择会话、菜单项动作、dismiss 共用），两处状态一起清，不留旧值。
        val closeMenu = {
            menuSessionId = null
            menuAnchor = null
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.xl, end = Spacing.sm, top = Spacing.sm, bottom = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Text(
                        text = stringResource(R.string.drawer_title),
                        style = MaterialTheme.typography.titleLarge
                    )
                    if (sessions.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(Radius.lg),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Text(
                                text = sessions.size.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                IconButton(onClick = onNewSession) {
                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.drawer_new_session))
                }
                if (showCloseButton) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.drawer_close_sidebar))
                    }
                }
            }

            HorizontalDivider()

            val unfinishedCount = remember(sessions, interruptedSessionIds) {
                sessions.count { it.id in interruptedSessionIds }
            }
            if (unfinishedCount == 0 && onlyUnfinished) {
                onlyUnfinished = false
            }

            if (sessions.isNotEmpty()) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.drawer_search_hint)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = stringResource(R.string.drawer_search_clear)
                                )
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.md, vertical = Spacing.sm)
                )
                if (unfinishedCount > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = !onlyUnfinished,
                            onClick = { onlyUnfinished = false },
                            label = { Text(stringResource(R.string.drawer_filter_all, sessions.size)) }
                        )
                        FilterChip(
                            selected = onlyUnfinished,
                            onClick = { onlyUnfinished = !onlyUnfinished },
                            label = { Text(stringResource(R.string.drawer_filter_unfinished, unfinishedCount)) }
                        )
                    }
                }
            }

            val todayLabel = stringResource(R.string.drawer_group_today)
            val yesterdayLabel = stringResource(R.string.drawer_group_yesterday)
            val earlierLabel = stringResource(R.string.drawer_group_earlier)
            val filteredSessions = remember(sessions, searchQuery, onlyUnfinished, interruptedSessionIds) {
                val needle = searchQuery.trim()
                sessions.filter { session ->
                    val matchUnfinished = !onlyUnfinished || session.id in interruptedSessionIds
                    val matchQuery = needle.isEmpty() || session.title.contains(needle, ignoreCase = true)
                    matchUnfinished && matchQuery
                }
            }
            val groupedSessions = remember(filteredSessions, todayLabel, yesterdayLabel, earlierLabel) {
                groupByDate(filteredSessions, today = todayLabel, yesterday = yesterdayLabel, earlier = earlierLabel)
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = Spacing.md, vertical = Spacing.sm)
            ) {
                if (sessions.isEmpty()) {
                    item {
                        V2EmptyState(
                            icon = Icons.Default.Info,
                            message = stringResource(R.string.drawer_empty)
                        )
                    }
                } else if (filteredSessions.isEmpty()) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = Spacing.xl),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            Text(
                                text = stringResource(R.string.drawer_search_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(
                                onClick = {
                                    searchQuery = ""
                                    onlyUnfinished = false
                                }
                            ) {
                                Text(stringResource(R.string.drawer_reset_filters))
                            }
                        }
                    }
                }
                groupedSessions.forEach { (label, items) ->
                    item(key = "header-$label") {
                        Text(
                            text = "$label · ${items.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = Spacing.sm, top = Spacing.md, bottom = Spacing.xs)
                        )
                    }
                    items(items, key = { it.id }) { session ->
                        val selected = session.id == currentId
                        val unfinished = session.id in interruptedSessionIds

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.md))
                                .background(
                                    if (selected) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        androidx.compose.ui.graphics.Color.Transparent
                                    }
                                )
                                .combinedClickable(
                                    role = Role.Button,
                                    onClick = {
                                        closeMenu()
                                        onSelect(session.id)
                                    },
                                    onLongClick = {
                                        menuAnchor = itemBounds[session.id]
                                        menuSessionId = session.id
                                    }
                                )
                                .padding(horizontal = Spacing.md, vertical = Spacing.md)
                                .onGloballyPositioned { itemBounds[session.id] = it.boundsInWindow() },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = session.title,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                modifier = Modifier.weight(1f)
                            )
                            if (unfinished) {
                                Surface(
                                    shape = RoundedCornerShape(Radius.lg),
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    modifier = Modifier.padding(start = Spacing.sm)
                                ) {
                                    Text(
                                        text = stringResource(R.string.taskctx_unfinished_badge),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier
                                            .widthIn(max = 88.dp)
                                            .padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(Radius.md))
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = onOpenAssistant)
                        .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Psychology,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                    Column(modifier = Modifier.padding(start = Spacing.sm)) {
                        Text(
                            text = assistantName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                        Text(
                            text = stringResource(R.string.assistant_picker_title),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(onClick = onOpenFavorites) {
                    Icon(
                        Icons.Default.Star,
                        contentDescription = stringResource(R.string.favorites_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onOpenTokenStats) {
                    Icon(
                        Icons.Default.QueryStats,
                        contentDescription = stringResource(R.string.stats_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        Icons.Default.Settings,
                        contentDescription = stringResource(R.string.settings_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 抽屉级长按菜单：锚点取自卡片 Row 的窗口坐标，宽度固定、高度按三项估算，
        // 贴卡片右缘向下展开，并夹在屏幕边距内（不会跑到屏幕左下）。
        val anchor = menuAnchor
        if (menuSession != null && anchor != null) {
            val menuWidth = 240.dp
            val menuHeight = 190.dp
            val margin = 8.dp
            val configuration = LocalConfiguration.current
            val density = LocalDensity.current
            val menuWidthPx = with(density) { menuWidth.toPx() }
            val menuHeightPx = with(density) { menuHeight.toPx() }
            val marginPx = with(density) { margin.toPx() }
            val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
            val screenHeightPx = with(density) { configuration.screenHeightDp.dp.toPx() }
            // coerceIn 要求 min ≤ max：屏幕比「菜单 + 左右边距」还窄时退化到贴左边距，避免抛异常。
            val maxX = (screenWidthPx - menuWidthPx - marginPx).coerceAtLeast(marginPx)
            val maxY = (screenHeightPx - menuHeightPx - marginPx).coerceAtLeast(marginPx)
            val x = (anchor.right - menuWidthPx).coerceIn(marginPx, maxX)
            val y = anchor.top.coerceIn(marginPx, maxY)

            Popup(
                offset = IntOffset(x.roundToInt(), y.roundToInt()),
                onDismissRequest = { closeMenu() },
                properties = PopupProperties(focusable = true)
            ) {
                val menuUnfinished = menuSession.id in interruptedSessionIds
                Surface(
                    modifier = Modifier.width(menuWidth),
                    shape = RoundedCornerShape(Radius.md),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 6.dp,
                    shadowElevation = 8.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column {
                        if (menuUnfinished) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.taskctx_continue_with_context)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                onClick = {
                                    closeMenu()
                                    onContinueWithContext(menuSession.id)
                                }
                            )
                        }
                        if (menuSession.branchFromId != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.drawer_compare_branch)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.AutoMirrored.Filled.CallSplit,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                onClick = {
                                    closeMenu()
                                    onCompareBranch(menuSession.id)
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.drawer_regenerate_title)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            onClick = {
                                closeMenu()
                                // 人工标题不允许静默覆盖：先记下 id 弹确认框，用户点了「确定」才真正开始。
                                if (menuSession.titleSource == "user") {
                                    confirmRegenerateId = menuSession.id
                                } else {
                                    onRegenerateTitle(menuSession.id, false)
                                }
                            }
                        )
                        // 破坏性项与上面的动作隔离，避免误触。
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 4.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.drawer_delete_session),
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error
                                )
                            },
                            onClick = {
                                val pendingId = menuSession.id
                                closeMenu()
                                confirmDeleteId = pendingId
                            }
                        )
                    }
                }
            }
        }
    }

    // 覆盖人工标题的二次确认。放在 Column 外层（同一 Composable 内），
    // 这样它不会被抽屉的滚动容器裁掉，也不会因为菜单关闭而消失。
    confirmRegenerateId?.let { pendingId ->
        AppConfirmDialog(
            title = stringResource(R.string.drawer_regenerate_title_confirm_title),
            message = stringResource(R.string.drawer_regenerate_title_confirm_message),
            confirmText = stringResource(R.string.chat_confirm),
            dismissText = stringResource(R.string.common_cancel),
            icon = Icons.Default.AutoAwesome,
            tone = AppDialogTone.ACCENT,
            onConfirm = {
                confirmRegenerateId = null
                onRegenerateTitle(pendingId, true)
            },
            onDismiss = { confirmRegenerateId = null }
        )
    }

    // 删除会话的二次确认：不可撤销，确认按钮用 error 色强调破坏性。
    confirmDeleteId?.let { pendingId ->
        val pendingTitle = sessions.firstOrNull { it.id == pendingId }?.title.orEmpty()
        AppConfirmDialog(
            title = stringResource(R.string.drawer_delete_confirm_title),
            message = stringResource(R.string.drawer_delete_confirm_message, pendingTitle),
            confirmText = stringResource(R.string.drawer_delete_session),
            dismissText = stringResource(R.string.common_cancel),
            icon = Icons.Default.Delete,
            tone = AppDialogTone.DANGER,
            onConfirm = {
                confirmDeleteId = null
                menuSessionId = null
                menuAnchor = null
                onDelete(pendingId)
            },
            onDismiss = { confirmDeleteId = null }
        )
    }
}

/** 按今天 / 昨天 / 更早分组，保持传入顺序（已按 updatedAt 倒序）。 */
private fun groupByDate(
    sessions: List<SessionEntity>,
    today: String,
    yesterday: String,
    earlier: String
): List<Pair<String, List<SessionEntity>>> {
    val calendar = java.util.Calendar.getInstance()
    val todayStart = calendar.apply {
        set(java.util.Calendar.HOUR_OF_DAY, 0)
        set(java.util.Calendar.MINUTE, 0)
        set(java.util.Calendar.SECOND, 0)
        set(java.util.Calendar.MILLISECOND, 0)
    }.timeInMillis
    val yesterdayStart = todayStart - 24L * 60 * 60 * 1000

    return sessions.groupBy { session ->
        when {
            session.updatedAt >= todayStart -> today
            session.updatedAt >= yesterdayStart -> yesterday
            else -> earlier
        }
    }.toList()
}