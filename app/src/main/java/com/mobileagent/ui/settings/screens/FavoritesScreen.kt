package com.mobileagent.ui.settings.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.FavoriteEntity
import com.mobileagent.model.ROLE_USER
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

private enum class FavoriteRoleFilter { ALL, AI, USER }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FavoritesScreen(
    favorites: List<FavoriteEntity>,
    onDelete: (Long) -> Unit,
    onBack: () -> Unit
) {
    val configuration = LocalConfiguration.current
    val timeFormat = remember(configuration) { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    val clipboard = LocalClipboardManager.current

    var query by rememberSaveable { mutableStateOf("") }
    var roleFilter by rememberSaveable { mutableStateOf(FavoriteRoleFilter.ALL) }
    var copiedId by remember { mutableStateOf<Long?>(null) }
    var pendingDelete by remember { mutableStateOf<FavoriteEntity?>(null) }

    LaunchedEffect(copiedId) {
        if (copiedId != null) {
            delay(1500)
            copiedId = null
        }
    }

    val userCount = remember(favorites) { favorites.count { it.role == ROLE_USER } }
    val aiCount = remember(favorites) { favorites.size - userCount }
    val visible = remember(favorites, query, roleFilter) {
        val needle = query.trim()
        favorites.filter { item ->
            val matchRole = when (roleFilter) {
                FavoriteRoleFilter.ALL -> true
                FavoriteRoleFilter.USER -> item.role == ROLE_USER
                FavoriteRoleFilter.AI -> item.role != ROLE_USER
            }
            val matchQuery = needle.isEmpty() ||
                item.content.contains(needle, ignoreCase = true) ||
                (item.model?.contains(needle, ignoreCase = true) == true)
            matchRole && matchQuery
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Text(stringResource(R.string.favorites_title))
                        if (favorites.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(Radius.lg),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = favorites.size.toString(),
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
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (favorites.isEmpty()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    V2EmptyState(
                        icon = Icons.Default.Star,
                        message = stringResource(R.string.fav_empty)
                    )
                }
            } else {
                Column(modifier = Modifier.fillMaxSize()) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.fav_search_hint)) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { query = "" }) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = stringResource(R.string.fav_search_clear)
                                    )
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page, vertical = Spacing.sm)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = Spacing.page, end = Spacing.page, bottom = Spacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = roleFilter == FavoriteRoleFilter.ALL,
                            onClick = { roleFilter = FavoriteRoleFilter.ALL },
                            label = { Text(stringResource(R.string.fav_filter_all, favorites.size)) }
                        )
                        FilterChip(
                            selected = roleFilter == FavoriteRoleFilter.AI,
                            onClick = { roleFilter = FavoriteRoleFilter.AI },
                            label = { Text(stringResource(R.string.fav_filter_ai, aiCount)) }
                        )
                        FilterChip(
                            selected = roleFilter == FavoriteRoleFilter.USER,
                            onClick = { roleFilter = FavoriteRoleFilter.USER },
                            label = { Text(stringResource(R.string.fav_filter_user, userCount)) }
                        )
                    }

                    if (visible.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = Spacing.xl),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            Text(
                                text = stringResource(R.string.fav_search_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(
                                onClick = {
                                    query = ""
                                    roleFilter = FavoriteRoleFilter.ALL
                                }
                            ) {
                                Text(stringResource(R.string.fav_reset_filters))
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = Spacing.page,
                                end = Spacing.page,
                                top = Spacing.xs,
                                bottom = Spacing.xl
                            ),
                            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            items(items = visible, key = { it.id }) { favorite ->
                                val isUser = favorite.role == ROLE_USER
                                val copied = copiedId == favorite.id
                                Surface(
                                    shape = RoundedCornerShape(Radius.md),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth()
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
                                                    text = if (isUser) stringResource(R.string.fav_me) else "AI",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (isUser) {
                                                        MaterialTheme.colorScheme.onSecondaryContainer
                                                    } else {
                                                        MaterialTheme.colorScheme.onPrimaryContainer
                                                    },
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                            favorite.model?.takeIf { it.isNotBlank() }?.let { model ->
                                                Surface(
                                                    shape = RoundedCornerShape(Radius.sm),
                                                    color = MaterialTheme.colorScheme.surfaceVariant
                                                ) {
                                                    Text(
                                                        text = model,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                            Text(
                                                text = timeFormat.format(Date(favorite.createdAt)),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.outline,
                                                modifier = Modifier.weight(1f)
                                            )
                                            IconButton(
                                                onClick = {
                                                    runCatching { clipboard.setText(AnnotatedString(favorite.content)) }
                                                    copiedId = favorite.id
                                                },
                                                modifier = Modifier.size(34.dp)
                                            ) {
                                                Icon(
                                                    imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                                                    contentDescription = stringResource(
                                                        if (copied) R.string.fav_copied else R.string.fav_copy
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
                                                onClick = { pendingDelete = favorite },
                                                modifier = Modifier.size(34.dp)
                                            ) {
                                                Icon(
                                                    Icons.Default.Delete,
                                                    contentDescription = stringResource(R.string.fav_delete),
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                        Text(
                                            text = favorite.content,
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

    pendingDelete?.let { target ->
        AppAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.fav_delete_confirm_title)) },
            text = { Text(stringResource(R.string.fav_delete_confirm_desc)) },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        pendingDelete = null
                        onDelete(target.id)
                    },
                    danger = true
                ) {
                    Text(stringResource(R.string.common_delete))
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}
