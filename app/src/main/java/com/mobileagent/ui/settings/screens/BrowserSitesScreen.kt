package com.mobileagent.ui.settings.screens
import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.ui.unit.dp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.R
import com.mobileagent.browser.BrowserSiteAllowlist
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.common.ResponsiveLayout
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Spacing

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
    var showClearConfirm by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_browser_allow_title)) },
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
                V2Group(title = stringResource(R.string.settings_browser_allow_title)) {
                    if (hosts.isEmpty()) {
                        V2EmptyState(
                            icon = Icons.Default.Info,
                            message = stringResource(R.string.settings_browser_allow_empty)
                        )
                    } else {
                        hosts.forEach { host ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(host, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                                IconButton(onClick = { BrowserSiteAllowlist.revoke(host) }) {
                                    Icon(
                                        Icons.Default.DeleteOutline,
                                        contentDescription = stringResource(R.string.common_delete),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            HorizontalDivider(modifier = Modifier.padding(horizontal = Spacing.lg))
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.lg)
                ) {
                    TextButton(
                        enabled = hosts.isNotEmpty(),
                        onClick = { showClearConfirm = true }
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
