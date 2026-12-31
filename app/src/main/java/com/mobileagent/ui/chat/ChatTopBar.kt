package com.mobileagent.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 聊天页顶栏（从 [ChatScreen] 抽出）：会话标题与助手切换、抽屉入口、搜索、工作区芯片与更多菜单。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatTopBar(
    sessionTitle: String?,
    assistantName: String,
    activeWorkspaceName: String,
    isExpandedWindow: Boolean,
    showTopBarMenu: Boolean,
    onShowTopBarMenuChange: (Boolean) -> Unit,
    onOpenDrawer: () -> Unit,
    actions: ChatActions,
    modifier: Modifier = Modifier
) {
    TopAppBar(
        modifier = modifier,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            scrolledContainerColor = MaterialTheme.colorScheme.surface
        ),
        title = {
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(Radius.sm))
                    .clickable(
                        onClickLabel = stringResource(R.string.assistant_picker_switch_cd),
                        onClick = actions.onOpenAssistant
                    )
                    .padding(horizontal = Spacing.xs, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = sessionTitle ?: stringResource(R.string.chat_default_title),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = assistantName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        },
        navigationIcon = {
            if (!isExpandedWindow) {
                IconButton(onClick = onOpenDrawer) {
                    Icon(Icons.Default.Menu, contentDescription = stringResource(R.string.chat_cd_sessions))
                }
            }
        },
        actions = {
            IconButton(onClick = actions.onOpenSearch) {
                Icon(Icons.Default.Search, contentDescription = stringResource(R.string.search_title))
            }
            AssistChip(
                onClick = actions.onOpenWorkspacePicker,
                modifier = Modifier.widthIn(max = 124.dp),
                label = {
                    Text(
                        text = activeWorkspaceName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = {
                    Icon(
                        Icons.Default.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                }
            )
            Box {
                IconButton(onClick = { onShowTopBarMenuChange(true) }) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.chat_cd_more))
                }
                DropdownMenu(
                    expanded = showTopBarMenu,
                    onDismissRequest = { onShowTopBarMenuChange(false) }
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.term_title)) },
                        leadingIcon = { Icon(Icons.Default.Terminal, contentDescription = null) },
                        onClick = {
                            onShowTopBarMenuChange(false)
                            actions.onOpenTerminal()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_new_session)) },
                        leadingIcon = { Icon(Icons.Default.Add, contentDescription = null) },
                        onClick = {
                            onShowTopBarMenuChange(false)
                            actions.onNewSession()
                        }
                    )
                }
            }
        }
    )
}
