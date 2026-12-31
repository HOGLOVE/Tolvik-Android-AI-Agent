package com.mobileagent.ui.settings.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.KeyPoolStrategy
import com.mobileagent.model.LEGACY_PRIMARY_KEY_ID
import com.mobileagent.model.ProviderKeyPool
import com.mobileagent.model.reorderApiKeyPriority
import com.mobileagent.model.sanitizeApiKeyField
import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import com.mobileagent.ui.settings.V2Card
import com.mobileagent.ui.settings.V2OptionCard
import com.mobileagent.ui.settings.stripLineBreaks
import com.mobileagent.ui.theme.LocalSemanticColors
import com.mobileagent.ui.theme.Radius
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
    var strategyExpanded by remember(pool.providerId) { mutableStateOf(false) }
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

    val semantic = LocalSemanticColors.current
    val scheme = MaterialTheme.colorScheme
    // 可用性只看「启用 + 有密钥 + 未在冷却」，invalid 只是诊断标记（最近一次 401），不参与可用性判定。
    val usableCount = entries.count {
        it.enabled && it.hasSecret && it.health.cooldownUntilEpochMs <= clockNow
    }
    val cooldownCount = entries.count {
        it.enabled && it.health.cooldownUntilEpochMs > clockNow
    }
    val invalidCount = entries.count {
        it.enabled && it.health.cooldownUntilEpochMs <= clockNow && it.health.invalid
    }
    val hasUnsavedChanges = strategy != pool.strategy ||
        entries.size != pool.entries.size ||
        entries.any { cur ->
            val persisted = pool.entries.firstOrNull { it.id == cur.id }
            persisted == null || cur.secret.isNotBlank() ||
                cur.label != persisted.label || cur.enabled != persisted.enabled ||
                cur.priority != persisted.priority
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

    val strategyTitle: @Composable (KeyPoolStrategy) -> String = { option ->
        when (option) {
            KeyPoolStrategy.ROUND_ROBIN -> stringResource(R.string.key_pool_round_robin)
            KeyPoolStrategy.PRIORITY -> stringResource(R.string.key_pool_priority)
            KeyPoolStrategy.RANDOM -> stringResource(R.string.key_pool_random)
            KeyPoolStrategy.LEAST_USED -> stringResource(R.string.key_pool_least_used)
            KeyPoolStrategy.SESSION_STICKY -> stringResource(R.string.key_pool_session_sticky)
        }
    }
    val strategyDesc: @Composable (KeyPoolStrategy) -> String = { option ->
        when (option) {
            KeyPoolStrategy.ROUND_ROBIN -> stringResource(R.string.key_pool_round_robin_desc)
            KeyPoolStrategy.PRIORITY -> stringResource(R.string.key_pool_priority_desc)
            KeyPoolStrategy.RANDOM -> stringResource(R.string.key_pool_random_desc)
            KeyPoolStrategy.LEAST_USED -> stringResource(R.string.key_pool_least_used_desc)
            KeyPoolStrategy.SESSION_STICKY -> stringResource(R.string.key_pool_session_sticky_desc)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            stringResource(R.string.key_pool_intro),
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant
        )

        // 顶部紧凑三格 KPI 概览 + 可折叠策略选择条（首屏直接露出 Key 列表）
        V2Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    KeyPoolKpiTile(
                        count = usableCount,
                        label = stringResource(R.string.key_pool_kpi_usable),
                        containerColor = semantic.successContainer,
                        contentColor = semantic.success,
                        modifier = Modifier.weight(1f)
                    )
                    KeyPoolKpiTile(
                        count = cooldownCount,
                        label = stringResource(R.string.key_pool_kpi_cooldown),
                        containerColor = if (cooldownCount > 0) semantic.warningContainer else scheme.surfaceVariant,
                        contentColor = if (cooldownCount > 0) semantic.warning else scheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    KeyPoolKpiTile(
                        count = invalidCount,
                        label = stringResource(R.string.key_pool_kpi_invalid),
                        containerColor = if (invalidCount > 0) scheme.errorContainer else scheme.surfaceVariant,
                        contentColor = if (invalidCount > 0) scheme.error else scheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                }

                Surface(
                    color = scheme.surfaceContainerLow,
                    shape = RoundedCornerShape(Radius.md),
                    border = BorderStroke(1.dp, scheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.md))
                        .clickable { strategyExpanded = !strategyExpanded }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.key_pool_strategy),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant
                            )
                            Text(
                                text = "${strategyTitle(strategy)} · ${strategyDesc(strategy)}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = stringResource(
                                if (strategyExpanded) R.string.key_pool_strategy_collapse
                                else R.string.key_pool_strategy_expand
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.primary
                        )
                        Icon(
                            imageVector = if (strategyExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            contentDescription = null,
                            tint = scheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                AnimatedVisibility(visible = strategyExpanded) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        KeyPoolStrategy.entries.forEach { option ->
                            V2OptionCard(
                                title = strategyTitle(option),
                                description = strategyDesc(option),
                                selected = strategy == option,
                                onClick = {
                                    strategy = option
                                    strategyExpanded = false
                                    markDirty()
                                }
                            )
                        }
                    }
                }
            }
        }

        if (strategy == KeyPoolStrategy.PRIORITY) {
            Text(
                stringResource(R.string.key_pool_priority_hint),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant
            )
        }

        // 密钥列表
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
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }
                }

                displayEntries.forEachIndexed { displayIndex, entry ->
                    androidx.compose.runtime.key(entry.id) {
                        val cooldownSec = if (entry.health.cooldownUntilEpochMs > clockNow) {
                            val rem = (entry.health.cooldownUntilEpochMs - clockNow).coerceAtLeast(0L)
                            ((rem / 1_000L) + if (rem % 1_000L == 0L) 0L else 1L)
                                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        } else 0
                        val (badgeText, badgeBg, badgeFg) = when {
                            !entry.enabled -> Triple(
                                stringResource(R.string.key_pool_badge_disabled),
                                scheme.surfaceVariant,
                                scheme.onSurfaceVariant
                            )
                            !entry.hasSecret -> Triple(
                                stringResource(R.string.key_pool_badge_missing),
                                scheme.errorContainer,
                                scheme.error
                            )
                            cooldownSec > 0 -> Triple(
                                stringResource(R.string.key_pool_badge_cooldown, cooldownSec),
                                semantic.warningContainer,
                                semantic.warning
                            )
                            entry.health.invalid -> Triple(
                                stringResource(R.string.key_pool_badge_invalid),
                                scheme.errorContainer,
                                scheme.error
                            )
                            entry.health.consecutiveFailures > 0 -> Triple(
                                stringResource(R.string.key_pool_badge_failures, entry.health.consecutiveFailures),
                                semantic.warningContainer,
                                semantic.warning
                            )
                            else -> Triple(
                                stringResource(R.string.key_pool_badge_available),
                                semantic.successContainer,
                                semantic.success
                            )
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
                        val hasHealthIssue = cooldownSec > 0 || entry.health.invalid || entry.health.consecutiveFailures > 0

                        Surface(
                            color = scheme.surfaceContainerLow,
                            shape = RoundedCornerShape(Radius.md),
                            border = BorderStroke(1.dp, scheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            if (strategy == KeyPoolStrategy.PRIORITY) {
                                                Surface(
                                                    color = scheme.surfaceVariant,
                                                    shape = RoundedCornerShape(6.dp)
                                                ) {
                                                    Text(
                                                        text = "#${displayIndex + 1}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = scheme.onSurfaceVariant,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                            Text(
                                                text = entryLabel,
                                                style = MaterialTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            Surface(
                                                color = badgeBg,
                                                contentColor = badgeFg,
                                                shape = RoundedCornerShape(50)
                                            ) {
                                                Text(
                                                    text = badgeText,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.Medium,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                        Text(
                                            text = "${stringResource(R.string.key_pool_status_usage, entry.health.totalUses)} · " +
                                                if (entry.hasSecret) stringResource(R.string.key_pool_secret_saved)
                                                else stringResource(R.string.key_pool_secret_missing),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Switch(
                                        checked = entry.enabled,
                                        onCheckedChange = { enabled ->
                                            entries = entries.map { candidate ->
                                                if (candidate.id == entry.id) candidate.copy(enabled = enabled) else candidate
                                            }
                                            markDirty()
                                        }
                                    )
                                }

                                when {
                                    testResult == "testing" -> Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                        Text(stringResource(R.string.key_pool_testing), style = MaterialTheme.typography.labelSmall)
                                    }
                                    testResult == "success" -> Surface(
                                        color = semantic.successContainer,
                                        contentColor = semantic.success,
                                        shape = RoundedCornerShape(Radius.sm),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            stringResource(R.string.key_pool_test_success),
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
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
                                        Surface(
                                            color = scheme.errorContainer,
                                            contentColor = scheme.error,
                                            shape = RoundedCornerShape(Radius.sm),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Text(
                                                    summary,
                                                    modifier = Modifier.weight(1f),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                TextButton(onClick = { testDetail = rawError }) {
                                                    Text(stringResource(R.string.key_pool_view_details))
                                                }
                                            }
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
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
                                        if (hasHealthIssue) {
                                            TextButton(onClick = { onResetHealth(entry.id) }) {
                                                Text(stringResource(R.string.key_pool_reset))
                                            }
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (strategy == KeyPoolStrategy.PRIORITY) {
                                            IconButton(
                                                onClick = { movePriorityEntry(displayIndex, displayIndex - 1) },
                                                enabled = displayIndex > 0,
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    Icons.Default.KeyboardArrowUp,
                                                    contentDescription = stringResource(R.string.key_pool_move_up),
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                            IconButton(
                                                onClick = { movePriorityEntry(displayIndex, displayIndex + 1) },
                                                enabled = displayIndex < displayEntries.lastIndex,
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    Icons.Default.KeyboardArrowDown,
                                                    contentDescription = stringResource(R.string.key_pool_move_down),
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = { removingEntryId = entry.id },
                                            modifier = Modifier.size(36.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Delete,
                                                contentDescription = stringResource(R.string.key_pool_remove),
                                                tint = scheme.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }

                                if (isUnsavedEntry) {
                                    Text(
                                        stringResource(R.string.key_pool_save_before_test),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = semantic.warning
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
            color = scheme.onSurfaceVariant
        )

        if (hasUnsavedChanges) {
            Surface(
                color = semantic.warningContainer,
                contentColor = semantic.warning,
                shape = RoundedCornerShape(Radius.md),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.key_pool_unsaved_banner),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }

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
            "success" -> Text(stringResource(R.string.key_pool_saved), style = MaterialTheme.typography.labelSmall, color = scheme.primary)
            "failed" -> Text(stringResource(R.string.key_pool_save_failed), style = MaterialTheme.typography.labelSmall, color = scheme.error)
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
                        color = scheme.onSurfaceVariant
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

@Composable
private fun KeyPoolKpiTile(
    count: Int,
    label: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(Radius.md),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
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
