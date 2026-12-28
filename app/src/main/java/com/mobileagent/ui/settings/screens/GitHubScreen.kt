package com.mobileagent.ui.settings.screens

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
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material3.AlertDialog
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
 *
 * scope 固定 `repo,workflow`：容器内的 git 需要 `repo` 才能 push，
 * 改动 `.github/workflows/` 下的文件还需要 `workflow`；只预填 `read:user`
 * 会让用户在容器里 push 时才撞上 403，且无法回头补勾。
 */
private const val PAT_CREATE_URI =
    "https://github.com/settings/tokens/new?scopes=repo,workflow&description=Tolvik"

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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.page, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onDismissMessage) { Text(stringResource(R.string.common_close)) }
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
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text(stringResource(R.string.gh_logout)) },
            text = { Text(stringResource(R.string.gh_logout_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmLogout = false
                        onLogout()
                    }
                ) { Text(stringResource(R.string.gh_logout)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmLogout = false }) {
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
    V2Group(title = stringResource(R.string.gh_token_section)) {
        val tokenBusy = busy && devicePrompt == null
        OutlinedTextField(
            value = tokenDraft,
            onValueChange = { onTokenChange(normalizeToken(it)) },
            label = { Text(stringResource(R.string.gh_token_label)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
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
        Text(
            text = prompt.userCode,
            style = MaterialTheme.typography.headlineMedium,
            fontFamily = FontFamily.Monospace,
            letterSpacing = 4.sp,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 4.dp)
        )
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
