package com.mobileagent.ui.settings.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.R
import com.mobileagent.browser.BrowserSiteAllowlist
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.common.ResponsiveLayout
import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import kotlinx.coroutines.delay

/**
 * 已放行的浏览器站点页（v2 新增独立页）。
 *
 * 原为主页行内「点击即清空」，现改为页内展示 + 单项撤销 + 全部撤销（二次确认）。
 * 数据源仍是 BrowserSiteAllowlist，不新增任何存储；不改放行/撤销的业务语义。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserSitesScreen(onBack: () -> Unit) {
    // 同设置主页：StateFlow 停收不丢值，回前台立即恢复当前放行列表。
    val hosts by BrowserSiteAllowlist.hostsFlow.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    var query by rememberSaveable { mutableStateOf("") }
    var copiedHost by remember { mutableStateOf<String?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(copiedHost) {
        if (copiedHost != null) {
            delay(1500)
            copiedHost = null
        }
    }

    val visibleHosts = remember(hosts, query) {
        val needle = query.trim()
        if (needle.isEmpty()) hosts else hosts.filter { it.contains(needle, ignoreCase = true) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Text(stringResource(R.string.settings_browser_allow_title))
                        if (hosts.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(Radius.lg),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = hosts.size.toString(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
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
        ResponsiveContentFrame(
            modifier = Modifier.fillMaxSize().padding(padding),
            maxWidth = ResponsiveLayout.SETTINGS_CONTENT_MAX_WIDTH_DP.dp
        ) {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (hosts.isNotEmpty()) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.sites_search_hint)) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { query = "" }) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = stringResource(R.string.sites_search_clear)
                                    )
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page, vertical = Spacing.sm)
                    )
                }

                val groupTitle = if (hosts.isNotEmpty()) {
                    "${stringResource(R.string.settings_browser_allow_title)} · ${visibleHosts.size}"
                } else {
                    stringResource(R.string.settings_browser_allow_title)
                }
                V2Group(title = groupTitle) {
                    if (hosts.isEmpty()) {
                        V2EmptyState(
                            icon = Icons.Default.Info,
                            message = stringResource(R.string.settings_browser_allow_empty)
                        )
                    } else if (visibleHosts.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = Spacing.xl),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            Text(
                                text = stringResource(R.string.sites_search_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = { query = "" }) {
                                Text(stringResource(R.string.sites_search_clear))
                            }
                        }
                    } else {
                        visibleHosts.forEachIndexed { idx, host ->
                            if (idx > 0) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = Spacing.lg))
                            }
                            val copied = copiedHost == host
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = Spacing.lg, end = Spacing.xs, top = Spacing.sm, bottom = Spacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Public,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = host,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = {
                                        runCatching { clipboard.setText(AnnotatedString(host)) }
                                        copiedHost = host
                                    },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                                        contentDescription = stringResource(
                                            if (copied) R.string.sites_copied else R.string.sites_copy_host
                                        ),
                                        tint = if (copied) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { BrowserSiteAllowlist.revoke(host) },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        Icons.Default.DeleteOutline,
                                        contentDescription = stringResource(R.string.common_delete),
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (hosts.isNotEmpty()) {
                    OutlinedButton(
                        onClick = { showClearConfirm = true },
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page, vertical = Spacing.lg)
                    ) {
                        Text(stringResource(R.string.settings_v2_sites_clear_all, hosts.size))
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AppAlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.settings_browser_allow_title)) },
            text = { Text(stringResource(R.string.settings_v2_sites_clear_confirm)) },
            confirmButton = {
                AppDialogConfirmButton(onClick = {
                    BrowserSiteAllowlist.clear()
                    showClearConfirm = false
                }, danger = true) { Text(stringResource(R.string.settings_clear)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { showClearConfirm = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}
