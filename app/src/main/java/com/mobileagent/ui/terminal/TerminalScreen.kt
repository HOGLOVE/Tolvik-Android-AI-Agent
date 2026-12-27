package com.mobileagent.ui.terminal

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.R
import com.mobileagent.data.linux.TerminalSession
import com.mobileagent.ui.theme.Spacing

/**
 * 终端页：多标签常驻会话（状态点 + 关闭 + 新建）、输出区（运行中显示块光标）、
 * 键栏（历史 ↑↓ / 中断 / 清屏）与输入行。命令在会话里执行，cd 与环境变量都会保留。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(
    sessions: List<TerminalSession>,
    activeId: Long?,
    active: TerminalSession.Ui?,
    linuxReady: Boolean,
    ptyReady: Boolean,
    input: String,
    fontScale: Float,
    message: String?,
    onInputChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onHistoryStep: (Boolean) -> Unit,
    onSelectSession: (Long) -> Unit,
    onNewSession: () -> Unit,
    onCloseSession: (Long) -> Unit,
    onInterrupt: () -> Unit,
    onClear: () -> Unit,
    onCopyAll: () -> String,
    onCycleFontScale: () -> Unit,
    onShowMessage: (String) -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val lines = active?.lines.orEmpty()
    var menuOpen by remember { mutableStateOf(false) }
    val copiedText = stringResource(R.string.term_copied)

    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            info.totalItemsCount == 0 ||
                (info.visibleItemsInfo.lastOrNull()?.index ?: -1) >= info.totalItemsCount - 1
        }
    }

    LaunchedEffect(activeId, active?.totalAppended, lines.size, active?.running) {
        // 用户往上翻看历史时别抢滚动位置：只在已贴底时才跟随新输出；运行期间用瞬时滚动避免高频动画抖动
        if (lines.isNotEmpty() && atBottom) {
            val targetIndex = if (active?.running == true) lines.size else lines.lastIndex
            if (active?.running == true) {
                listState.scrollToItem(targetIndex)
            } else {
                listState.animateScrollToItem(targetIndex)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.term_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.term_menu))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.term_menu_copy_all)) },
                            onClick = {
                                menuOpen = false
                                coroutineScope.launch {
                                    val text = withContext(Dispatchers.Default) {
                                        onCopyAll().take(256 * 1024)
                                    }
                                    val copiedOk = runCatching {
                                        clipboard.setText(AnnotatedString(text))
                                    }.isSuccess
                                    if (copiedOk) onShowMessage(copiedText)
                                }
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.term_menu_font, fontScale.toInt())) },
                            onClick = {
                                menuOpen = false
                                onCycleFontScale()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.term_menu_clear)) },
                            onClick = {
                                menuOpen = false
                                onClear()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.term_menu_close)) },
                            enabled = activeId != null,
                            onClick = {
                                menuOpen = false
                                activeId?.let(onCloseSession)
                            }
                        )
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
            TerminalSessionTabs(
                sessions = sessions,
                activeId = activeId,
                onSelectSession = onSelectSession,
                onCloseSession = onCloseSession,
                onNewSession = onNewSession
            )

            TerminalEnvRow(
                linuxReady = linuxReady,
                ptyReady = ptyReady,
                cwd = active?.cwd
            )

            HorizontalDivider(modifier = Modifier.padding(top = Spacing.xs))

            TerminalOutput(
                state = listState,
                lines = lines,
                lineBaseId = active?.lineBaseId ?: 0L,
                fontScale = fontScale,
                running = active?.running == true
            )

            TerminalKeys(
                onHistoryStep = onHistoryStep,
                onInterrupt = onInterrupt,
                onClear = onClear
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.primary
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = onInputChange,
                    modifier = Modifier.weight(1f).padding(start = Spacing.xs),
                    placeholder = { Text(stringResource(R.string.term_input_hint)) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 4
                )
                IconButton(onClick = onSubmit, enabled = input.isNotBlank()) {
                    Icon(Icons.Default.ArrowUpward, contentDescription = stringResource(R.string.term_send))
                }
            }

            message?.let { text ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = stringResource(R.string.common_close),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(onClick = onDismissMessage)
                    )
                }
            }
        }
        }
    }
}
