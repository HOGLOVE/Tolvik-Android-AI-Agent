package com.mobileagent.ui.settings.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.plugin.PluginIntegrity
import com.mobileagent.model.PluginButtonVariant
import com.mobileagent.model.PluginUiItem
import com.mobileagent.model.PluginUiScreen
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val SHA256_SHORT_LEN = 16

/**
 * 把连续的 button 收成一行（最多 [maxPerRow] 个）。
 *
 * 只在**渲染**时分组，解析结果保持原样；输入/toggle 等元素会把分组自然打断，
 * 因此「保存 + 测试连接」这类并列动作会贴在一起，不会各自占一整行。
 */
internal fun <T> groupRuns(items: List<T>, isButton: (T) -> Boolean, maxPerRow: Int = 2): List<List<T>> {
    val rows = mutableListOf<List<T>>()
    var pending = mutableListOf<T>()
    fun flush() {
        if (pending.isEmpty()) return
        pending.chunked(maxPerRow).forEach { rows.add(it) }
        pending = mutableListOf()
    }
    items.forEach { item ->
        if (isButton(item)) {
            pending.add(item)
        } else {
            flush()
            rows.add(listOf(item))
        }
    }
    flush()
    return rows
}

/** 渲染插件声明的界面（描述式 UI），并把按钮动作回传给插件。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginUiView(
    pluginName: String,
    screen: PluginUiScreen?,
    onAction: (String, String) -> Unit,
    onBack: () -> Unit,
    // 插件安装目录；给出时展示 classes.dex 的 SHA-256（声明式插件没有 dex，不显示）
    pluginDir: String? = null
) {
    // key 用 pluginName：切到另一个插件时必须换一份状态，否则残留上一个插件的键值
    val values = remember(pluginName) { mutableStateMapOf<String, String>() }

    LaunchedEffect(screen, pluginName) {
        val merged = mergePluginUiValues(values, screen?.items.orEmpty())
        // 先清后填：只保留当前界面声明过的键（用户已改过的值由 merge 保留）
        values.keys.retainAll(merged.keys)
        values.putAll(merged)
    }

    // 按钮点击的统一处理：回传当前取值 + 清掉敏感输入
    val fireAction: (String) -> Unit = { action ->
        val payload = values.toJson()
        onAction(action, payload)
        // 凭证仅在本次点击时送入插件；点击后清空界面状态，避免旋转屏幕或返回时残留。
        screen?.items.orEmpty().collectSensitiveInputs()
            .forEach { values[it] = "" }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(pluginName) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 放在 screen==null 的提前返回之前：没有自定义界面的插件也能看到校验信息
            if (pluginDir != null) PluginIntegritySection(pluginDir)

            if (screen == null) {
                Text(
                    text = stringResource(R.string.plugui_no_ui),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                return@Column
            }

            if (screen.title.isNotBlank()) {
                Text(screen.title, style = MaterialTheme.typography.titleMedium)
            }

            PluginItemList(items = screen.items, values = values, onAction = fireAction)
        }
    }
}

/**
 * 渲染一组元素，并把连续按钮按「最多两个一行」分组。
 *
 * 顶层与 section 内部共用这套逻辑，保证旧插件（没有 section）与卡片式界面视觉一致。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PluginItemList(
    items: List<PluginUiItem>,
    values: MutableMap<String, String>,
    onAction: (String) -> Unit
) {
    val rows = remember(items) { groupRuns(items, { it is PluginUiItem.Button }) }
    rows.forEachIndexed { rowIdx, row ->
        if (row.size > 1) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                row.forEachIndexed { idx, item ->
                    androidx.compose.runtime.key(pluginItemKey(item, rowIdx * 1000 + idx)) {
                        PluginItem(item, values, onAction)
                    }
                }
            }
        } else {
            val single = row.first()
            androidx.compose.runtime.key(pluginItemKey(single, rowIdx)) {
                PluginItem(single, values, onAction)
            }
        }
    }
}

@Composable
private fun PluginItem(
    item: PluginUiItem,
    values: MutableMap<String, String>,
    onAction: (String) -> Unit
) {
    when (item) {
        is PluginUiItem.Heading -> Text(item.text, style = MaterialTheme.typography.titleSmall)

        is PluginUiItem.Text -> Text(
            item.text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        PluginUiItem.Divider -> HorizontalDivider()

        is PluginUiItem.Section -> PluginSection(item, values, onAction)

        is PluginUiItem.Input -> OutlinedTextField(
            value = values[item.key] ?: item.value,
            onValueChange = { values[item.key] = it },
            label = { Text(item.label.ifBlank { item.key }) },
            singleLine = true,
            visualTransformation = if (item.sensitive) PasswordVisualTransformation() else VisualTransformation.None,
            modifier = Modifier.fillMaxWidth()
        )

        is PluginUiItem.Toggle -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = item.label.ifBlank { item.key },
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = (values[item.key] ?: item.value.toString()) == "true",
                onCheckedChange = { values[item.key] = it.toString() }
            )
        }

        is PluginUiItem.Select -> Column {
            Text(
                text = item.label.ifBlank { item.key },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item.options.forEach { option ->
                    val active = (values[item.key] ?: item.value) == option
                    Surface(
                        shape = RoundedCornerShape(Radius.lg),
                        color = if (active) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        modifier = Modifier.clickable { values[item.key] = option }
                    ) {
                        Text(
                            text = option,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (active) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp)
                        )
                    }
                }
            }
        }

        is PluginUiItem.Button -> PluginButton(item, onClick = { onAction(item.action) })
    }
}

/** 圆角浅色卡片：标题 titleSmall、描述 bodySmall，内部元素紧凑排列。 */
@Composable
private fun PluginSection(
    section: PluginUiItem.Section,
    values: MutableMap<String, String>,
    onAction: (String) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (section.title.isNotBlank()) {
                Text(section.title, style = MaterialTheme.typography.titleSmall)
            }
            if (section.description.isNotBlank()) {
                Text(
                    text = section.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            PluginItemList(items = section.items, values = values, onAction = onAction)
        }
    }
}

/**
 * 按钮按 variant 换样式：primary=Button，danger=红框 OutlinedButton，其余 FilledTonalButton。
 *
 * 缺省（旧插件的 button 没有 variant）走 FilledTonalButton，比原来的 TextButton 更显眼但与主操作区分。
 */
@Composable
private fun PluginButton(button: PluginUiItem.Button, onClick: () -> Unit) {
    val label = button.label.ifBlank { button.action }
    when (button.variant) {
        PluginButtonVariant.Primary -> Button(onClick = onClick) { Text(label) }
        PluginButtonVariant.Danger -> OutlinedButton(
            onClick = onClick,
            colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.error
            ),
            border = androidx.compose.foundation.BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
            )
        ) { Text(label) }

        PluginButtonVariant.Secondary -> FilledTonalButton(onClick = onClick) { Text(label) }
    }
}

/** 递归收集敏感输入框的 key（section 内的也要清）。 */
private fun List<PluginUiItem>.collectSensitiveInputs(): List<String> =
    flatMap { item ->
        when (item) {
            is PluginUiItem.Input -> if (item.sensitive) listOf(item.key) else emptyList()
            is PluginUiItem.Section -> item.items.collectSensitiveInputs()
            else -> emptyList()
        }
    }

private fun Map<String, String>.toJson(): String =
    JsonObject(mapValues { JsonPrimitive(it.value) }).toString()

/**
 * 插件详情里的完整性信息：`classes.dex` 的 SHA-256。
 *
 * 默认**收起**成一行摘要（状态 + 前 16 位），点一下展开完整 SHA-256；收起只是为了少占地方，
 * 校验内容与安全语义不变：摘要仍由 [PluginIntegrity.sha256] 现场计算，不做任何截断外的加工。
 *
 * 读文件与算摘要在 IO 线程做（几 MB 的 dex 不该卡住组合）；插件没有 dex（声明式）
 * 或文件读不到时整段不显示，不干扰插件自己的界面。
 */
@Composable
private fun PluginIntegritySection(pluginDir: String) {
    // lint 误报：value 已在 producer lambda 顶层赋值（包在 withContext 里），
    // 检测器漏判。当前 composeCompiler 2.0.21 / Compose BOM 2024.12.01 会误报；
    // 升级 Compose 后复查此抑制是否可删。
    @Suppress("ProduceStateDoesNotAssignValue")
    val sha256 by produceState<String?>(initialValue = null, pluginDir) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val dex = File(pluginDir, "classes.dex")
                if (dex.isFile) PluginIntegrity.sha256(dex) else null
            }.getOrNull()
        }
    }
    val hash = sha256 ?: return
    var expanded by remember(pluginDir) { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.plugin_sec_sha256_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = if (expanded) {
                            stringResource(R.string.plugin_sec_sha256_full, hash)
                        } else {
                            stringResource(R.string.plugin_sec_sha256_short, hash.take(SHA256_SHORT_LEN))
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = stringResource(
                        if (expanded) R.string.plugin_sec_expand_off else R.string.plugin_sec_expand_on
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun pluginItemKey(item: PluginUiItem, fallbackIdx: Int): String = when (item) {
    is PluginUiItem.Input -> "input:${item.key}"
    is PluginUiItem.Toggle -> "toggle:${item.key}"
    is PluginUiItem.Select -> "select:${item.key}"
    is PluginUiItem.Button -> "btn:${item.action}:$fallbackIdx"
    is PluginUiItem.Heading -> "heading:${item.text}:$fallbackIdx"
    is PluginUiItem.Text -> "text:${item.text.hashCode()}:$fallbackIdx"
    is PluginUiItem.Section -> "section:${item.title}:$fallbackIdx"
    else -> "${item::class.simpleName}:$fallbackIdx"
}
