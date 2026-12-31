package com.mobileagent.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import com.mobileagent.R
import com.mobileagent.agent.ToolDecision
import com.mobileagent.browser.BrowserActConfirmPolicy
import com.mobileagent.browser.BrowserEngine
import com.mobileagent.browser.BrowserSiteAllowlist
import com.mobileagent.ui.panels.AppPermissionDialog

/**
 * 工具执行确认弹窗（从 [ChatScreen] 抽出）：含浏览器站点一键放行入口。
 */
@Composable
internal fun ChatToolConfirmDialog(
    pending: PendingConfirmation,
    onResolveConfirmation: (ToolDecision) -> Unit
) {
    val diff = pending.diffPreview
    val siteHost = remember(pending.toolName, pending) {
        if (pending.toolName == BrowserActConfirmPolicy.TOOL) {
            BrowserEngine.currentHostOrNull()
        } else {
            null
        }
    }
    AppPermissionDialog(
        title = stringResource(R.string.chat_confirm_tool_title),
        subtitle = stringResource(R.string.chat_confirm_tool_message),
        toolName = pending.toolName,
        previewHeader = if (diff != null) stringResource(R.string.chat_confirm_tool_diff) else "JSON",
        previewContent = diff ?: pending.argsJson,
        isDiffPreview = diff != null,
        rememberHint = stringResource(R.string.chat_confirm_tool_remember),
        denyText = stringResource(R.string.chat_confirm_tool_deny),
        allowOnceText = stringResource(R.string.chat_confirm_tool_allow_once),
        allowAlwaysText = if (!pending.perCallOnly) stringResource(R.string.chat_confirm_tool_allow_always) else null,
        allowSiteText = if (siteHost != null) stringResource(R.string.chat_confirm_tool_allow_site) else null,
        onDeny = { onResolveConfirmation(ToolDecision.DENY) },
        onAllowOnce = { onResolveConfirmation(ToolDecision.ALLOW_ONCE) },
        onAllowAlways = if (!pending.perCallOnly) {
            { onResolveConfirmation(ToolDecision.ALLOW_FOR_SESSION) }
        } else {
            null
        },
        onAllowSite = if (siteHost != null) {
            {
                BrowserSiteAllowlist.allow(siteHost)
                onResolveConfirmation(ToolDecision.ALLOW_FOR_SESSION)
            }
        } else {
            null
        }
    )
}
