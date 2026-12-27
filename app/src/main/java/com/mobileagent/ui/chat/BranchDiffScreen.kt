package com.mobileagent.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import com.mobileagent.ui.settings.V2EmptyState
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_USER
import com.mobileagent.ui.settings.components.EntryGroup
import com.mobileagent.ui.theme.Spacing

/** 分支对比：展示分支与来源会话的共同前缀与各自新增的消息。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BranchDiffScreen(
    state: BranchDiffState?,
    onBack: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.branch_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (state == null) {
                item(key = "branch_error") {
                    Text(
                        text = stringResource(R.string.branch_error),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(Spacing.xl)
                    )
                }
                return@LazyColumn
            }

            item(key = "branch_header") {
                Column {
                    Text(
                        text = stringResource(R.string.branch_source, state.baseTitle),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = Spacing.xl, top = Spacing.md)
                    )
                    Text(
                        text = stringResource(R.string.branch_branch, state.branchTitle),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = Spacing.xl)
                    )
                    Text(
                        text = stringResource(R.string.branch_common, state.diff.commonCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(start = Spacing.xl, top = Spacing.xs, bottom = Spacing.sm)
                    )
                }
            }

            if (!state.diff.hasDifference) {
                item(key = "branch_identical") {
                    Text(
                        text = stringResource(R.string.branch_identical),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(Spacing.xl)
                    )
                }
                return@LazyColumn
            }

            item(key = "header_branch_only") {
                EntryGroup(title = stringResource(R.string.branch_only_in_branch)) {
                    if (state.diff.branchOnly.isEmpty()) {
                        V2EmptyState(
                            icon = Icons.Default.Info,
                            message = stringResource(R.string.branch_none_new)
                        )
                    }
                }
            }
            items(state.diff.branchOnly, key = { "branch_${it.id}" }) { message ->
                DiffMessageRow(message)
            }
            item(key = "branch_divider") {
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            }
            item(key = "header_base_only") {
                EntryGroup(title = stringResource(R.string.branch_only_in_source)) {
                    if (state.diff.baseOnly.isEmpty()) {
                        V2EmptyState(
                            icon = Icons.Default.Info,
                            message = stringResource(R.string.branch_none_new)
                        )
                    }
                }
            }
            items(state.diff.baseOnly, key = { "base_${it.id}" }) { message ->
                DiffMessageRow(message)
            }
        }
    }
}

@Composable
private fun DiffMessageRow(message: MessageEntity) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.xl, vertical = Spacing.xs)
    ) {
        Text(
            text = if (message.role == ROLE_USER) stringResource(R.string.msg_sender_me) else "AI",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = message.content.replace('\n', ' ').take(200),
            style = MaterialTheme.typography.bodySmall
        )
    }
}
