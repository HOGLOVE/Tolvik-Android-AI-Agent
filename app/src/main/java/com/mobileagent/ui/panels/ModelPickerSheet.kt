package com.mobileagent.ui.panels

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.ModelOption
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 模型选择浮层：搜索 + 按供应商分组的模型卡片（支持折叠与收藏）。
 * [allowDefault] 为真时顶部多一个“使用对话模型（默认）”项（用于各角色）。
 * [favoriteModels] 是 `providerId|model` 的键集合，[onToggleFavorite] 回调同样的键。
 * [currentProviderId] 是当前选中模型所属的供应商；用于区分同名模型，
 * 不给（null）时退化成只按模型名匹配。
 */
@Composable
fun ModelPickerSheet(
    currentModel: String,
    options: List<ModelOption>,
    onSelect: (ModelOption) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit,
    title: String? = null,
    allowDefault: Boolean = false,
    defaultLabel: String? = null,
    favoriteModels: List<String> = emptyList(),
    onToggleFavorite: (String) -> Unit = {},
    currentProviderId: String? = null
) {
    var query by remember { mutableStateOf("") }
    val collapsedGroups = remember { mutableStateMapOf<String, Boolean>() }
    val favoriteSet = remember(favoriteModels) { favoriteModels.toSet() }
    val groups = remember(options, query, currentProviderId) {
        ModelPickerFilter.filterAndGroup(options, query, currentProviderId)
    }
    val favorites = remember(options, favoriteModels, query) {
        ModelPickerFilter.favoriteOptions(options, favoriteModels, query)
    }

    AppBottomSheet(onDismiss = onDismiss, maxHeightFraction = 0.55f) {
        SheetTitle(title ?: stringResource(R.string.model_picker_title))

        SearchField(query = query, onQueryChange = { query = it })

        val favTitle = stringResource(R.string.mp_favorites_group)
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
        ) {
            if (allowDefault) {
                item(key = "__default__") {
                    PickerRow(
                        text = defaultLabel ?: stringResource(R.string.model_picker_use_chat),
                        mono = false,
                        selected = currentModel.isBlank(),
                        onClick = { onSelect(ModelOption("", "", "")) }
                    )
                    HorizontalDivider()
                }
            }

            if (options.isEmpty() && !allowDefault) {
                item(key = "__empty__") {
                    Text(
                        text = stringResource(R.string.model_picker_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = Spacing.sm)
                    )
                }
            }

            if (options.isNotEmpty() && groups.isEmpty()) {
                item(key = "__no_match__") {
                    Text(
                        text = stringResource(R.string.mp_no_match),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = Spacing.sm)
                    )
                }
            }

            if (favorites.isNotEmpty()) {
                val favKey = "__favorites__"
                val favCollapsed = collapsedGroups[favKey] == true
                item(key = "header:$favKey") {
                    GroupHeader(
                        name = favTitle,
                        count = favorites.size,
                        collapsed = favCollapsed,
                        onToggle = { collapsedGroups[favKey] = !favCollapsed }
                    )
                }
                if (!favCollapsed) {
                    items(
                        items = favorites,
                        key = { "fav:${it.favoriteKey()}" }
                    ) { option ->
                        val key = option.favoriteKey()
                        ModelCard(
                            option = option,
                            selected = ModelPickerFilter.isCurrent(
                                option = option,
                                currentModel = currentModel,
                                currentProviderId = currentProviderId
                            ),
                            favorited = true,
                            onClick = { onSelect(option) },
                            onToggleFavorite = { onToggleFavorite(key) }
                        )
                    }
                }
            }

            groups.forEach { (providerName, group) ->
                val isCollapsed = collapsedGroups[providerName] == true
                item(key = "header:$providerName") {
                    GroupHeader(
                        name = providerName,
                        count = group.size,
                        collapsed = isCollapsed,
                        onToggle = { collapsedGroups[providerName] = !isCollapsed }
                    )
                }
                if (!isCollapsed) {
                    items(
                        items = group,
                        key = { "group:$providerName:${it.favoriteKey()}" }
                    ) { option ->
                        val key = option.favoriteKey()
                        ModelCard(
                            option = option,
                            selected = ModelPickerFilter.isCurrent(
                                option = option,
                                currentModel = currentModel,
                                currentProviderId = currentProviderId
                            ),
                            favorited = key in favoriteSet,
                            onClick = { onSelect(option) },
                            onToggleFavorite = { onToggleFavorite(key) }
                        )
                    }
                }
            }
        }

        TextButton(
            onClick = onManage,
            modifier = Modifier.padding(top = Spacing.sm)
        ) {
            Text(stringResource(R.string.model_picker_manage))
        }
    }
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = {
            Text(
                text = stringResource(R.string.mp_search_hint),
                style = MaterialTheme.typography.bodyMedium
            )
        },
        leadingIcon = {
            Icon(
                Icons.Default.Search,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.mp_search_clear),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.xs)
    )
}

@Composable
private fun GroupHeader(name: String, count: Int, collapsed: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(top = Spacing.md, bottom = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (collapsed) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
            contentDescription = stringResource(
                if (collapsed) R.string.mp_expand else R.string.mp_collapse
            ),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = name,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier
                .weight(1f)
                .padding(start = Spacing.xs)
        )
        Text(
            text = stringResource(R.string.mp_group_count, count),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ModelCard(
    option: ModelOption,
    selected: Boolean,
    favorited: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.xs)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(Radius.md),
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.secondaryContainer
                },
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Default.Memory,
                        contentDescription = null,
                        tint = if (selected) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = Spacing.md)
            ) {
                Text(
                    text = option.model,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (selected || favorited) {
                    val currentLabel = stringResource(R.string.mp_badge_current)
                    val favoriteLabel = stringResource(R.string.mp_badge_favorite)
                    Row(
                        modifier = Modifier.padding(top = Spacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        if (selected) {
                            StatusBadge(
                                text = currentLabel,
                                container = MaterialTheme.colorScheme.primary,
                                content = MaterialTheme.colorScheme.onPrimary
                            )
                        }
                        if (favorited) {
                            StatusBadge(
                                text = favoriteLabel,
                                container = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                content = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onToggleFavorite),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (favorited) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    contentDescription = stringResource(
                        if (favorited) R.string.mp_favorite_remove else R.string.mp_favorite_add
                    ),
                    tint = if (favorited) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun StatusBadge(text: String, container: Color, content: Color) {
    Surface(shape = RoundedCornerShape(Radius.sm), color = container) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 2.dp)
        )
    }
}

@Composable
private fun PickerRow(text: String, mono: Boolean, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        if (selected) {
            Icon(
                Icons.Default.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
