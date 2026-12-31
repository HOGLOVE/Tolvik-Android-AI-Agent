package com.mobileagent.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_USER
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.settings.components.EntryGroup
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

private enum class BranchDiffFilter { ALL, BRANCH_ONLY, SOURCE_ONLY }

private const val DIFF_PREVIEW_LIMIT = 200

/** 分支对比：展示分支与来源会话的共同前缀与各自新增的消息。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BranchDiffScreen(
    state: BranchDiffState?,
    onBack: () -> Unit
) {
    var filter by remember { mutableStateOf(BranchDiffFilter.ALL) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.branch_title)) },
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
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = Spacing.xl)
            ) {
                if (state == null) {
                    item(key = "branch_error") {
                        V2EmptyState(
                            icon = Icons.Default.Info,
                            message = stringResource(R.string.branch_error)
                        )
                    }
                    return@LazyColumn
                }

                item(key = "branch_header") {
                    BranchOverviewCard(state = state)
                }

                if (!state.diff.hasDifference) {
                    item(key = "branch_identical") {
                        V2EmptyState(
                            icon = Icons.AutoMirrored.Filled.CallSplit,
                            message = stringResource(R.string.branch_identical)
                        )
                    }
                    return@LazyColumn
                }

                item(key = "branch_filters") {
                    val totalDiff = state.diff.branchOnly.size + state.diff.baseOnly.size
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        FilterChip(
                            selected = filter == BranchDiffFilter.ALL,
                            onClick = { filter = BranchDiffFilter.ALL },
                            label = { Text(stringResource(R.string.branch_filter_all, totalDiff)) }
                        )
                        FilterChip(
                            selected = filter == BranchDiffFilter.BRANCH_ONLY,
                            onClick = { filter = BranchDiffFilter.BRANCH_ONLY },
                            label = { Text(stringResource(R.string.branch_filter_branch, state.diff.branchOnly.size)) }
                        )
                        FilterChip(
                            selected = filter == BranchDiffFilter.SOURCE_ONLY,
                            onClick = { filter = BranchDiffFilter.SOURCE_ONLY },
                            label = { Text(stringResource(R.string.branch_filter_source, state.diff.baseOnly.size)) }
                        )
                    }
                }

                val showBranch = filter == BranchDiffFilter.ALL || filter == BranchDiffFilter.BRANCH_ONLY
                val showSource = filter == BranchDiffFilter.ALL || filter == BranchDiffFilter.SOURCE_ONLY

                if (showBranch) {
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
                        DiffMessageRow(message = message, accent = true)
                    }
                }

                if (showBranch && showSource) {
                    item(key = "branch_divider") {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                        )
                    }
                }

                if (showSource) {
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
                        DiffMessageRow(message = message, accent = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun BranchOverviewCard(state: BranchDiffState) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.md)
    ) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.branch_source, state.baseTitle),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(R.string.branch_branch, state.branchTitle),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                BranchStatTile(
                    label = stringResource(R.string.branch_stat_common),
                    value = state.diff.commonCount.toString(),
                    accent = false,
                    modifier = Modifier.weight(1f)
                )
                BranchStatTile(
                    label = stringResource(R.string.branch_stat_branch_only),
                    value = state.diff.branchOnly.size.toString(),
                    accent = state.diff.branchOnly.isNotEmpty(),
                    modifier = Modifier.weight(1f)
                )
                BranchStatTile(
                    label = stringResource(R.string.branch_stat_source_only),
                    value = state.diff.baseOnly.size.toString(),
                    accent = false,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun BranchStatTile(
    label: String,
    value: String,
    accent: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(Radius.sm),
        color = if (accent) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DiffMessageRow(message: MessageEntity, accent: Boolean) {
    val isUser = message.role == ROLE_USER
    val normalized = remember(message.content) { message.content.trim() }
    val collapsible = normalized.length > DIFF_PREVIEW_LIMIT
    var expanded by remember(message.id) { mutableStateOf(false) }
    val displayText = if (expanded || !collapsible) {
        normalized
    } else {
        normalized.replace('\n', ' ').take(DIFF_PREVIEW_LIMIT) + "…"
    }

    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            1.dp,
            if (accent) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.xs)
            .clip(RoundedCornerShape(Radius.md))
            .then(if (collapsible) Modifier.clickable { expanded = !expanded } else Modifier)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                StatusBadge(
                    text = if (isUser) stringResource(R.string.msg_sender_me) else "AI",
                    accent = isUser
                )
                if (collapsible) {
                    Text(
                        text = stringResource(
                            if (expanded) R.string.branch_msg_collapse else R.string.branch_msg_expand
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Text(
                text = displayText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
