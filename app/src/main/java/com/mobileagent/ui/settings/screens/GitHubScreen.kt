package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.BorderStroke
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.FilledTonalButton
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.R
import com.mobileagent.data.github.DeviceFlowPrompt
import com.mobileagent.data.github.maskToken
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2ClickableRow
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.ui.common.ResponsiveContentFrame

/** GitHub 未返回 verification_uri 时的兜底地址。 */
private const val VERIFY_URI_FALLBACK = "https://github.com/login/device"

/**
 * 生成 PAT 的直达地址：scope 与描述都由 URL 预填，用户进去只需点最下面的生成按钮。
 * 用 fine-grained 之外的经典 token 页是因为它能用查询参数预填 scope。
 */
private const val PAT_CREATE_URI =
    "https://github.com/settings/tokens/new?scopes=read:user&description=Tolvik"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GitHubScreen(
    login: String,
    name: String,
    savedClientId: String,
    busy: Boolean,
    message: String?,
    devicePrompt: DeviceFlowPrompt?,
    onLoginWithToken: (String) -> Unit,
    onStartDeviceFlow: () -> Unit,
    onCancelDeviceFlow: () -> Unit,
    onLogout: () -> Unit,
    onSetClientId: (String) -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var confirmLogout by remember { mutableStateOf(false) }

    // 令牌本地草稿：只在点「登录」时提交，不逐键写库
    var tokenDraft by remember(login) { mutableStateOf("") }

    // client_id 草稿：逐键写 DataStore 会回灌并打断输入法（项目已踩过），失焦/离开/点按钮时提交
    var clientIdDraft by remember(savedClientId) { mutableStateOf(savedClientId) }
    val commitClientId by rememberUpdatedState {
        val value = clientIdDraft.trim()
        if (value != savedClientId) onSetClientId(value)
    }
    DisposableEffect(Unit) { onDispose { commitClientId() } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.gh_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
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
            message?.let { text ->
                val isError = isGitHubErrorMessage(text)
                val container = if (isError) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.tertiaryContainer
                }
                val contentColor = if (isError) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onTertiaryContainer
                }
                Surface(
                    shape = RoundedCornerShape(Radius.md),
                    color = container,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.page, vertical = Spacing.sm)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = Spacing.md, top = Spacing.sm, bottom = Spacing.sm, end = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Icon(
                            imageVector = if (isError) Icons.Default.ErrorOutline else Icons.Default.CheckCircleOutline,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = onDismissMessage, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.common_close),
                                tint = contentColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            if (login.isNotBlank()) {
                GitHubAccountGroup(
                    login = login,
                    name = name,
                    onLogoutClick = { confirmLogout = true }
                )
            } else {
                Text(
                    text = stringResource(R.string.gh_token_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp)
                )

                GitHubTokenGroup(
                    busy = busy,
                    devicePrompt = devicePrompt,
                    tokenDraft = tokenDraft,
                    onTokenChange = { tokenDraft = it },
                    onLoginWithToken = onLoginWithToken
                )

                GitHubDeviceGroup(
                    busy = busy,
                    devicePrompt = devicePrompt,
                    savedClientId = savedClientId,
                    clientIdDraft = clientIdDraft,
                    onClientIdChange = { clientIdDraft = it },
                    onCommitClientId = { commitClientId() },
                    onStartDeviceFlow = onStartDeviceFlow,
                    onCancelDeviceFlow = onCancelDeviceFlow
                )
            }
        }
            }
    }

    if (confirmLogout) {
        AppAlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text(stringResource(R.string.gh_logout)) },
            text = { Text(stringResource(R.string.gh_logout_confirm)) },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        confirmLogout = false
                        onLogout()
                    }
                ) { Text(stringResource(R.string.gh_logout)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { confirmLogout = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

private fun openUri(context: Context, uri: String): Boolean =
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri))) }.isSuccess

@Composable
private fun GitHubAccountGroup(
    login: String,
    name: String,
    onLogoutClick: () -> Unit
) {
    val context = LocalContext.current
    V2Group(title = stringResource(R.string.gh_group)) {
        // 已登录状态卡：主色容器突出当前帐号，徽标显性化登录态
        Surface(
            shape = RoundedCornerShape(Radius.md),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.page, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = Spacing.page, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.AccountCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(44.dp)
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 12.dp)
                ) {
                    Text(
                        text = "@$login",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    if (name.isNotBlank()) {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
                StatusBadge(
                    text = stringResource(R.string.gh_logged_in_as, login),
                    accent = true
                )
            }
        }
        V2ClickableRow(
            title = stringResource(R.string.gh_open_profile),
            onClick = { openUri(context, "https://github.com/$login") }
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = Spacing.page))
        // 退出登录置底：error 色调按钮，回调仍走原 onLogoutClick
        Button(
            onClick = onLogoutClick,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.page, vertical = 12.dp)
        ) {
            Text(stringResource(R.string.gh_logout))
        }
    }
}

@Composable
private fun GitHubTokenGroup(
    busy: Boolean,
    devicePrompt: DeviceFlowPrompt?,
    tokenDraft: String,
    onTokenChange: (String) -> Unit,
    onLoginWithToken: (String) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var showOpenFailed by remember { mutableStateOf(false) }
    var showToken by remember { mutableStateOf(false) }
    val unusualPrefix = tokenDraft.isNotBlank() && !hasKnownGitHubTokenPrefix(tokenDraft)
    V2Group(title = stringResource(R.string.gh_token_section)) {
        val tokenBusy = busy && devicePrompt == null
        OutlinedTextField(
            value = tokenDraft,
            onValueChange = { onTokenChange(normalizeToken(it)) },
            label = { Text(stringResource(R.string.gh_token_label)) },
            singleLine = true,
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { showToken = !showToken }) {
                        Icon(
                            imageVector = if (showToken) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = stringResource(
                                if (showToken) R.string.gh_token_hide else R.string.gh_token_show
                            ),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    if (tokenDraft.isNotEmpty()) {
                        IconButton(onClick = { onTokenChange("") }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.gh_token_clear),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            },
            supportingText = if (unusualPrefix) {
                {
                    Text(
                        text = stringResource(R.string.gh_token_prefix_warn),
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            } else null,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.page)
        )
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            TextButton(
                onClick = {
                    // 令牌通常是从 GitHub 网页复制过来的，逐字输入不现实；这里直接取剪贴板
                    val text = normalizeToken(clipboard.getText()?.text.orEmpty())
                    if (text.isNotEmpty()) onTokenChange(text)
                }
            ) {
                Text(stringResource(R.string.gh_paste))
            }
            Button(
                onClick = { onLoginWithToken(tokenDraft) },
                enabled = !busy && tokenDraft.isNotBlank()
            ) {
                if (tokenBusy) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(R.string.gh_login))
                }
            }
            TextButton(
                onClick = { showOpenFailed = !openUri(context, PAT_CREATE_URI) }
            ) {
                Text(stringResource(R.string.gh_pat_create))
            }
        }
        if (showOpenFailed) {
            // 系统里没有可用浏览器时把地址显式给出来，用户可自行长按复制
            Text(
                text = stringResource(R.string.gh_pat_open_failed, PAT_CREATE_URI),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = Spacing.page, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun GitHubDeviceGroup(
    busy: Boolean,
    devicePrompt: DeviceFlowPrompt?,
    savedClientId: String,
    clientIdDraft: String,
    onClientIdChange: (String) -> Unit,
    onCommitClientId: () -> Unit,
    onStartDeviceFlow: () -> Unit,
    onCancelDeviceFlow: () -> Unit
) {
    val context = LocalContext.current
    val prompt = devicePrompt
    // 设备码是次要通道（要 client_id、且要走 github.com），默认收起，免得首屏把用户带错路
    var expanded by remember(prompt) { mutableStateOf(prompt != null) }
    V2Group(title = stringResource(R.string.gh_device_section)) {
        TextButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.padding(horizontal = 8.dp)
        ) {
            Text(
                stringResource(
                    if (expanded) R.string.gh_advanced_hide else R.string.gh_advanced_show
                )
            )
        }
        if (expanded || prompt != null) {
            DeviceFlowBody(
                busy = busy,
                prompt = prompt,
                savedClientId = savedClientId,
                clientIdDraft = clientIdDraft,
                onClientIdChange = onClientIdChange,
                onCommitClientId = onCommitClientId,
                onStartDeviceFlow = onStartDeviceFlow,
                onCancelDeviceFlow = onCancelDeviceFlow
            )
        }
    }
}

@Composable
private fun DeviceFlowBody(
    busy: Boolean,
    prompt: DeviceFlowPrompt?,
    savedClientId: String,
    clientIdDraft: String,
    onClientIdChange: (String) -> Unit,
    onCommitClientId: () -> Unit,
    onStartDeviceFlow: () -> Unit,
    onCancelDeviceFlow: () -> Unit
) {
    val context = LocalContext.current
    Text(
        text = stringResource(R.string.gh_client_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = Spacing.page, vertical = 4.dp)
    )
    OutlinedTextField(
        value = clientIdDraft,
        onValueChange = onClientIdChange,
        label = { Text(stringResource(R.string.gh_client_id)) },
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.page)
            .onFocusChanged { state -> if (!state.isFocused) onCommitClientId() }
    )
    if (savedClientId.isNotBlank()) {
        Text(
            text = stringResource(R.string.gh_saved_masked, maskToken(savedClientId)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 4.dp)
        )
    }
    if (prompt == null) {
        Button(
            onClick = {
                onCommitClientId()
                onStartDeviceFlow()
            },
            enabled = !busy,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp)
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Text(stringResource(R.string.gh_device_login))
            }
        }
    } else {
        Text(
            text = stringResource(R.string.gh_user_code_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 4.dp)
        )
        val clipboard = LocalClipboardManager.current
        var copied by remember(prompt.userCode) { mutableStateOf(false) }
        Surface(
            shape = RoundedCornerShape(Radius.md),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.page, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = prompt.userCode,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 3.sp,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                FilledTonalButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(prompt.userCode))
                        copied = true
                    }
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(if (copied) R.string.gh_code_copied else R.string.gh_copy_code),
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
            }
        }
        Row(
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    openUri(context, prompt.bestUri.ifBlank { VERIFY_URI_FALLBACK })
                }
            ) {
                Text(stringResource(R.string.gh_open_verify))
            }
            TextButton(onClick = onCancelDeviceFlow) {
                Text(stringResource(R.string.gh_cancel))
            }
        }
    }
}

/**
 * GitHub 网页上复制出来的令牌常夹带换行、空格，甚至整段「ghp_xxx」前后还有说明文字。
 * 这里只做最小清洗：去掉所有空白字符，剩下的交给控制器校验前缀。
 */
private fun normalizeToken(raw: String): String = raw.filterNot { it.isWhitespace() }

private fun hasKnownGitHubTokenPrefix(token: String): Boolean =
    token.startsWith("ghp_") ||
        token.startsWith("github_pat_") ||
        token.startsWith("gho_") ||
        token.startsWith("ghu_") ||
        token.startsWith("ghs_")

private fun isGitHubErrorMessage(text: String): Boolean {
    val lower = text.lowercase()
    return lower.contains("失败") ||
        lower.contains("错误") ||
        lower.contains("拒绝") ||
        lower.contains("过期") ||
        lower.contains("failed") ||
        lower.contains("error") ||
        lower.contains("denied") ||
        lower.contains("expired") ||
        lower.contains("401")
}
