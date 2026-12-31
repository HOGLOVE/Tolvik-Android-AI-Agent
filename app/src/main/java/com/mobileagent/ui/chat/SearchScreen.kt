package com.mobileagent.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_USER
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

private enum class SearchRoleFilter { ALL, AI, USER }

/** 以首次命中关键词为中心截取上下文，并用高亮样式标出所有匹配位置。 */
private fun buildHighlightedSnippet(
    content: String,
    query: String,
    highlightBg: Color,
    highlightFg: Color
): AnnotatedString {
    val clean = content.replace('\n', ' ')
    val needle = query.trim()
    if (needle.isEmpty()) {
        return AnnotatedString(clean.take(160))
    }
    val firstIdx = clean.indexOf(needle, ignoreCase = true)
    val start = if (firstIdx > 36) firstIdx - 28 else 0
    val end = (start + 160).coerceAtMost(clean.length)
    val slice = clean.substring(start, end)
    val prefix = if (start > 0) "…" else ""
    val suffix = if (end < clean.length) "…" else ""
    val combined = prefix + slice + suffix

    return buildAnnotatedString {
        append(combined)
        var cursor = prefix.length
        while (cursor < combined.length - suffix.length) {
            val hit = combined.indexOf(needle, startIndex = cursor, ignoreCase = true)
            if (hit < 0 || hit >= combined.length - suffix.length) break
            addStyle(
                style = SpanStyle(
                    background = highlightBg,
                    color = highlightFg,
                    fontWeight = FontWeight.SemiBold
                ),
                start = hit,
                end = (hit + needle.length).coerceAtMost(combined.length - suffix.length)
            )
            cursor = hit + needle.length
        }
    }
}

/** 全局搜索：跨会话查找消息内容。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    query: String,
    results: List<MessageEntity>,
    sessionTitles: Map<Long, String>,
    onQueryChange: (String) -> Unit,
    onOpenSession: (MessageEntity) -> Unit,
    onBack: () -> Unit
) {
    var roleFilter by rememberSaveable { mutableStateOf(SearchRoleFilter.ALL) }
    val userCount = remember(results) { results.count { it.role == ROLE_USER } }
    val aiCount = remember(results) { results.size - userCount }
    val visibleResults = remember(results, roleFilter) {
        when (roleFilter) {
            SearchRoleFilter.ALL -> results
            SearchRoleFilter.USER -> results.filter { it.role == ROLE_USER }
            SearchRoleFilter.AI -> results.filter { it.role != ROLE_USER }
        }
    }
    val highlightBg = MaterialTheme.colorScheme.primaryContainer
    val highlightFg = MaterialTheme.colorScheme.onPrimaryContainer

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.search_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    label = { Text(stringResource(R.string.search_hint)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { onQueryChange("") }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = stringResource(R.string.search_clear)
                                )
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.page, vertical = Spacing.sm)
                )

                if (query.isNotBlank() && results.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = Spacing.page, end = Spacing.page, bottom = Spacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = roleFilter == SearchRoleFilter.ALL,
                            onClick = { roleFilter = SearchRoleFilter.ALL },
                            label = { Text(stringResource(R.string.search_filter_all, results.size)) }
                        )
                        FilterChip(
                            selected = roleFilter == SearchRoleFilter.AI,
                            onClick = { roleFilter = SearchRoleFilter.AI },
                            label = { Text(stringResource(R.string.search_filter_ai, aiCount)) }
                        )
                        FilterChip(
                            selected = roleFilter == SearchRoleFilter.USER,
                            onClick = { roleFilter = SearchRoleFilter.USER },
                            label = { Text(stringResource(R.string.search_filter_user, userCount)) }
                        )
                    }
                }

                when {
                    query.isBlank() -> V2EmptyState(
                        icon = Icons.Default.Search,
                        message = stringResource(R.string.search_empty_prompt)
                    )

                    visibleResults.isEmpty() -> V2EmptyState(
                        icon = Icons.Default.Search,
                        message = stringResource(R.string.search_no_results)
                    )

                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = Spacing.page,
                            end = Spacing.page,
                            top = Spacing.xs,
                            bottom = Spacing.xl
                        ),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        item(key = "__hits__") {
                            Text(
                                text = stringResource(R.string.search_hits, visibleResults.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.padding(horizontal = Spacing.xs)
                            )
                        }
                        items(items = visibleResults, key = { it.id }) { message ->
                            val isUser = message.role == ROLE_USER
                            val snippet = remember(message.id, message.content, query, highlightBg, highlightFg) {
                                buildHighlightedSnippet(
                                    content = message.content,
                                    query = query,
                                    highlightBg = highlightBg,
                                    highlightFg = highlightFg
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(Radius.md),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenSession(message) }
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(Radius.sm),
                                            color = if (isUser) {
                                                MaterialTheme.colorScheme.secondaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.primaryContainer
                                            }
                                        ) {
                                            Text(
                                                text = if (isUser) stringResource(R.string.msg_sender_me) else "AI",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (isUser) {
                                                    MaterialTheme.colorScheme.onSecondaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                },
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                        Text(
                                            text = sessionTitles[message.sessionId] ?: stringResource(R.string.drawer_title),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    Text(
                                        text = snippet,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
