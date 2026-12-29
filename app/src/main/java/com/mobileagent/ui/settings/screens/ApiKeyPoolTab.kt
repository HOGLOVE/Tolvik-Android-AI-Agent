package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.KeyPoolStrategy
import com.mobileagent.model.LEGACY_PRIMARY_KEY_ID
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.model.reorderApiKeyPriority
import com.mobileagent.model.sanitizeApiKeyField
import com.mobileagent.ui.settings.stripLineBreaks
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.V2Card
import com.mobileagent.ui.settings.V2OptionCard
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.util.humanizeError
import kotlinx.coroutines.delay
import java.util.UUID

@Composable
internal fun ApiKeyPoolTab(
    pool: ProviderKeyPool,
    onSave: (ProviderKeyPool, (Result<Unit>) -> Unit) -> Unit,
    onResetHealth: (String) -> Unit,
    onTestKey: (String) -> Unit,
    testResults: Map<String, String>
) {
    var strategy by remember(pool.providerId, pool.strategy) { mutableStateOf(pool.strategy) }
    // health/usage 会随每次请求刷新；这些元数据变化不能重置用户尚未保存的草稿。
    val entriesResetKey = remember(pool.providerId, pool.entries) {
        pool.entries.map { entry ->
            listOf(entry.id, entry.label, entry.enabled, entry.priority, entry.createdAtEpochMs, entry.hasSecret)
        }
    }
    var entries by remember(pool.providerId, entriesResetKey) { mutableStateOf(pool.entries) }
    var label by remember(pool.providerId) { mutableStateOf("") }
    var secret by remember(pool.providerId) { mutableStateOf("") }
    var editingEntryId by remember(pool.providerId) { mutableStateOf<String?>(null) }
    var editingLabel by remember(pool.providerId) { mutableStateOf("") }
    var replacementSecret by remember(pool.providerId) { mutableStateOf("") }
    var removingEntryId by remember(pool.providerId) { mutableStateOf<String?>(null) }
    var testDetail by remember(pool.providerId) { mutableStateOf<String?>(null) }
    var saveResult by remember(pool.providerId) { mutableStateOf<String?>(null) }
    val nextUnnamedLabel = stringResource(R.string.key_pool_unnamed, entries.size + 1)
    var clockNow by remember(pool.providerId) { mutableLongStateOf(System.currentTimeMillis()) }
    val maxCooldownUntil = remember(entries) { entries.maxOfOrNull { it.health.cooldownUntilEpochMs } ?: 0L }
    LaunchedEffect(pool.providerId, maxCooldownUntil) {
        clockNow = System.currentTimeMillis()
        while (maxCooldownUntil > clockNow) {
            delay(1_000L)
            clockNow = System.currentTimeMillis()
        }
    }
    val enabledCount = entries.count { it.enabled }
    // 可用性只看「启用 + 有密钥 + 未在冷却」，invalid 只是诊断标记（最近一次 401），不参与可用性判定。
    val usableCount = entries.count {
        it.enabled && it.hasSecret && it.health.cooldownUntilEpochMs <= clockNow
    }
    val displayEntries = remember(entries, strategy) {
        if (strategy == KeyPoolStrategy.PRIORITY) {
            entries.sortedWith(compareBy<ApiKeyEntry> { it.priority }.thenBy { it.createdAtEpochMs })
        } else entries
    }
    fun markDirty() { saveResult = null }
    fun movePriorityEntry(from: Int, to: Int) {
        entries = reorderApiKeyPriority(entries, from, to)
        markDirty()
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            stringResource(R.string.key_pool_intro),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        V2Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.key_pool_summary, entries.size, enabledCount, usableCount),
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    stringResource(R.string.key_pool_summary_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 四选一策略改为四张带说明的选项卡（v2 原型 .opt-card），选中态与回调不变。
        V2Group(title = stringResource(R.string.key_pool_strategy)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                KeyPoolStrategy.entries.forEach { option ->
                    V2OptionCard(
                        title = when (option) {
                            KeyPoolStrategy.ROUND_ROBIN -> stringResource(R.string.key_pool_round_robin)
                            KeyPoolStrategy.PRIORITY -> stringResource(R.string.key_pool_priority)
                            KeyPoolStrategy.RANDOM -> stringResource(R.string.key_pool_random)
                            KeyPoolStrategy.LEAST_USED -> stringResource(R.string.key_pool_least_used)
                            KeyPoolStrategy.SESSION_STICKY -> "会话粘滞"
                        },
                        description = when (option) {
                            KeyPoolStrategy.ROUND_ROBIN -> "按顺序轮流分配请求，均衡分摊负载"
                            KeyPoolStrategy.PRIORITY -> "优先使用排在前面的 Key，前面的不可用时再顺延"
                            KeyPoolStrategy.RANDOM -> "每次运行随机挑选一把可用 Key"
                            KeyPoolStrategy.LEAST_USED -> "优先使用历史调用次数最少的 Key"
                            KeyPoolStrategy.SESSION_STICKY -> "同一会话固定使用同一把 Key，提升提示词缓存命中率"
                        },
                        selected = strategy == option,
                        onClick = { strategy = option; markDirty() }
                    )
                }
            }
        }
        if (strategy == KeyPoolStrategy.PRIORITY) {
            Text(
                stringResource(R.string.key_pool_priority_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 密钥列表：外层一张卡（按反馈），内部每个 Key 仍是独立卡片。
        V2Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(stringResource(R.string.key_pool_entries, entries.size), style = MaterialTheme.typography.titleSmall)
                if (displayEntries.isEmpty()) {
                    V2Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.key_pool_empty_title), style = MaterialTheme.typography.titleSmall)
                            Text(
                                stringResource(R.string.key_pool_empty_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                displayEntries.forEachIndexed { displayIndex, entry ->
                    androidx.compose.runtime.key(entry.id) {
                    val healthStatus = when {
                        !entry.enabled -> stringResource(R.string.key_pool_status_disabled)
                        !entry.hasSecret -> stringResource(R.string.key_pool_status_missing)
                        // 401/403 都是有限冷却：invalid 只标记最近一次 401，冷却中优先显示倒计时。
                        entry.health.cooldownUntilEpochMs > clockNow -> stringResource(
                            R.string.key_pool_status_cooldown,
                            (((entry.health.cooldownUntilEpochMs - clockNow).coerceAtLeast(0L) / 1_000L) +
                                if ((entry.health.cooldownUntilEpochMs - clockNow).coerceAtLeast(0L) % 1_000L == 0L) 0L else 1L
                            ).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        )
                        entry.health.invalid -> stringResource(
                            R.string.key_pool_status_invalid,
                            entry.health.lastErrorCode ?: 401
                        )
                        entry.health.consecutiveFailures > 0 -> stringResource(
                            R.string.key_pool_status_failures,
                            entry.health.consecutiveFailures,
                            entry.health.lastErrorCode ?: 0
                        )
                        else -> stringResource(R.string.key_pool_status_available)
                    }
                    val testResult = testResults[entry.id]
                    val persistedEntry = pool.entries.firstOrNull { it.id == entry.id }
                    val isUnsavedEntry = persistedEntry == null || entry.secret.isNotBlank() ||
                        entry.label != persistedEntry.label || entry.enabled != persistedEntry.enabled ||
                        entry.priority != persistedEntry.priority
                    val canTestPersistedKey = entry.enabled && entry.hasSecret && !isUnsavedEntry
                    val entryLabel = when {
                        entry.label.isNotBlank() -> entry.label
                        entry.id == LEGACY_PRIMARY_KEY_ID -> stringResource(R.string.key_pool_primary_label)
                        else -> stringResource(R.string.key_pool_unnamed, displayIndex + 1)
                    }

                    V2Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(entryLabel, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        if (entry.hasSecret) stringResource(R.string.key_pool_secret_saved)
                                        else stringResource(R.string.key_pool_secret_missing),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(stringResource(R.string.key_pool_enabled), style = MaterialTheme.typography.labelSmall)
                                Switch(
                                    checked = entry.enabled,
                                    onCheckedChange = { enabled ->
                                        entries = entries.map { candidate ->
                                            if (candidate.id == entry.id) candidate.copy(enabled = enabled) else candidate
                                        }
                                        markDirty()
                                    }
                                )
                                IconButton(onClick = { removingEntryId = entry.id }) {
                                    Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.key_pool_remove))
                                }
                            }

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    healthStatus,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when {
                                        // 与 healthStatus 的优先级保持一致：冷却中优先显示倒计时（tertiary），
                                        // invalid 只是诊断标记，冷却结束后才以 error 色提示最近一次 401。
                                        entry.health.cooldownUntilEpochMs > clockNow -> MaterialTheme.colorScheme.tertiary
                                        entry.health.invalid -> MaterialTheme.colorScheme.error
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                                Text(
                                    stringResource(R.string.key_pool_status_usage, entry.health.totalUses),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                FilledTonalButton(
                                    onClick = { onTestKey(entry.id) },
                                    enabled = canTestPersistedKey && testResult != "testing"
                                ) {
                                    Text(stringResource(R.string.key_pool_test))
                                }
                                TextButton(onClick = {
                                    editingEntryId = entry.id
                                    editingLabel = entry.label
                                    replacementSecret = ""
                                }) {
                                    Text(stringResource(R.string.key_pool_edit))
                                }
                                TextButton(onClick = { onResetHealth(entry.id) }) {
                                    Text(stringResource(R.string.key_pool_reset))
                                }
                            }
                            if (strategy == KeyPoolStrategy.PRIORITY) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(stringResource(R.string.key_pool_priority_order, displayIndex + 1), style = MaterialTheme.typography.labelSmall)
                                    TextButton(
                                        onClick = { movePriorityEntry(displayIndex, displayIndex - 1) },
                                        enabled = displayIndex > 0
                                    ) { Text(stringResource(R.string.key_pool_move_up)) }
                                    TextButton(
                                        onClick = { movePriorityEntry(displayIndex, displayIndex + 1) },
                                        enabled = displayIndex < displayEntries.lastIndex
                                    ) { Text(stringResource(R.string.key_pool_move_down)) }
                                }
                            }

                            when {
                                testResult == "testing" -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Text(stringResource(R.string.key_pool_testing), style = MaterialTheme.typography.labelSmall)
                                }
                                testResult == "success" -> Text(
                                    stringResource(R.string.key_pool_test_success),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                testResult?.startsWith("failed:") == true -> {
                                    val rawError = testResult.removePrefix("failed:").trim()
                                    val httpCode = HTTP_CODE_REGEX.find(rawError)?.groupValues?.getOrNull(1)?.toIntOrNull()
                                    val summary = when (httpCode) {
                                        401 -> stringResource(R.string.key_pool_error_401)
                                        403 -> stringResource(R.string.key_pool_error_403)
                                        429 -> stringResource(R.string.key_pool_error_429)
                                        null -> humanizeError(IllegalStateException(rawError))
                                        else -> stringResource(R.string.key_pool_error_http, httpCode)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            summary,
                                            modifier = Modifier.weight(1f),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error,
                                            maxLines = 2
                                        )
                                        TextButton(onClick = { testDetail = rawError }) {
                                            Text(stringResource(R.string.key_pool_view_details))
                                        }
                                    }
                                }
                            }
                            if (isUnsavedEntry) {
                                Text(
                                    stringResource(R.string.key_pool_save_before_test),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }
                    }
                    }
                }
            }
        }

        // 添加 API Key：独立卡片。
        V2Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(stringResource(R.string.key_pool_add_title), style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it; markDirty() },
                    label = { Text(stringResource(R.string.key_pool_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = stripLineBreaks(it); markDirty() },
                    label = { Text(stringResource(R.string.key_pool_secret)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        val value = sanitizeApiKeyField(secret)
                        if (value.isNotEmpty()) {
                            entries = entries + ApiKeyEntry(
                                id = UUID.randomUUID().toString(),
                                label = label.trim().ifBlank { nextUnnamedLabel },
                                secret = value,
                                priority = (entries.maxOfOrNull { it.priority } ?: -1) + 1,
                                hasSecret = true
                            )
                            markDirty()
                            label = ""
                            secret = ""
                        }
                    },
                    enabled = secret.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.key_pool_add)) }
            }
        }

        Text(
            stringResource(R.string.key_pool_failure_policy),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(
            onClick = {
                val normalized = if (strategy == KeyPoolStrategy.PRIORITY) {
                    val ordered = entries.sortedWith(compareBy<ApiKeyEntry> { it.priority }.thenBy { it.createdAtEpochMs })
                    ordered.mapIndexed { index, item -> item.copy(priority = index) }
                } else entries
                saveResult = "saving"
                onSave(pool.copy(strategy = strategy, entries = normalized)) { result ->
                    if (result.isSuccess) {
                        // 仅清理与已保存快照一致的条目明文，保留保存期间用户对其它条目的并发编辑。
                        val savedSecrets = normalized.associate { it.id to it.secret }
                        entries = entries.map { cur ->
                            val saved = savedSecrets[cur.id]
                            if (saved != null && cur.secret == saved) cur.copy(secret = "") else cur
                        }
                        saveResult = "success"
                    } else {
                        saveResult = "failed"
                    }
                }
            },
            enabled = saveResult != "saving",
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (saveResult == "saving") stringResource(R.string.key_pool_saving) else stringResource(R.string.key_pool_save))
        }
        when (saveResult) {
            "success" -> Text(stringResource(R.string.key_pool_saved), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            "failed" -> Text(stringResource(R.string.key_pool_save_failed), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
    }

    val editingEntry = entries.firstOrNull { it.id == editingEntryId }
    if (editingEntry != null) {
        AppAlertDialog(
            onDismissRequest = {
                editingEntryId = null
                replacementSecret = ""
            },
            title = { Text(stringResource(R.string.key_pool_edit_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = editingLabel,
                        onValueChange = { editingLabel = it },
                        label = { Text(stringResource(R.string.key_pool_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = replacementSecret,
                        onValueChange = { replacementSecret = stripLineBreaks(it) },
                        label = { Text(stringResource(R.string.key_pool_replace_secret)) },
                        placeholder = { Text(stringResource(R.string.key_pool_keep_secret_hint)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        stringResource(R.string.key_pool_edit_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                AppDialogConfirmButton(onClick = {
                    val replacement = sanitizeApiKeyField(replacementSecret)
                    entries = entries.map { candidate ->
                        if (candidate.id != editingEntry.id) candidate
                        else candidate.copy(
                            label = editingLabel.trim(),
                            secret = replacement.ifBlank { candidate.secret },
                            hasSecret = candidate.hasSecret || replacement.isNotBlank(),
                            health = if (replacement.isNotBlank()) com.mobileagent.model.StoredApiKeyHealth() else candidate.health
                        )
                    }
                    markDirty()
                    editingEntryId = null
                    replacementSecret = ""
                }) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = {
                    editingEntryId = null
                    replacementSecret = ""
                }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    val removingEntry = entries.firstOrNull { it.id == removingEntryId }
    if (removingEntry != null) {
        AppAlertDialog(
            onDismissRequest = { removingEntryId = null },
            title = { Text(stringResource(R.string.key_pool_remove_title)) },
            text = { Text(stringResource(R.string.key_pool_remove_confirm, removingEntry.label.ifBlank { removingEntry.id })) },
            confirmButton = {
                AppDialogConfirmButton(onClick = {
                    entries = entries.filterNot { it.id == removingEntry.id }
                    markDirty()
                    removingEntryId = null
                }, danger = true) { Text(stringResource(R.string.key_pool_remove)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { removingEntryId = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    testDetail?.let { raw ->
        val safeRaw = remember(raw) { redactKeyTestDetail(raw) }
        val httpCode = HTTP_CODE_REGEX.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val advice = when (httpCode) {
            401 -> stringResource(R.string.key_pool_error_401)
            403 -> stringResource(R.string.key_pool_error_403)
            429 -> stringResource(R.string.key_pool_error_429)
            else -> stringResource(R.string.key_pool_error_detail_hint)
        }
        AppAlertDialog(
            onDismissRequest = { testDetail = null },
            title = { Text(stringResource(R.string.key_pool_test_details_title)) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(advice, style = MaterialTheme.typography.bodyMedium)
                    Text(safeRaw, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                AppDialogConfirmButton(onClick = { testDetail = null }) { Text(stringResource(R.string.common_close)) }
            }
        )
    }
}

private val KEY_TEST_REDACT_PATTERNS = listOf(
    Regex("sk-[A-Za-z0-9_\\-]{6,}"),
    Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]{6,}"),
    Regex("(?i)\\\"(?:api_?key|authorization|x-api-key)\\\"\\s*:\\s*\\\"[^\\\"]*\\\"")
)

private fun redactKeyTestDetail(value: String): String {
    var safe = value.take(2_000)
    KEY_TEST_REDACT_PATTERNS.forEach { safe = it.replace(safe, "***") }
    return safe
}

private val HTTP_CODE_REGEX = Regex("HTTP\\s+(\\d{3})")
