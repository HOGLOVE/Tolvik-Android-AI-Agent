package com.mobileagent.ui.settings.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.data.stats.GroupStat
import com.mobileagent.data.stats.SeriesPoint
import com.mobileagent.data.stats.StatsRange
import com.mobileagent.data.stats.TokenStats
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import java.text.SimpleDateFormat
import java.util.Date

/** 顶部「单价设置」入口：显示当前单价或未设置；点击由宿主页处理。 */
@Composable
internal fun PriceEntry(
    inputPricePerM: Double,
    outputPricePerM: Double,
    onClick: () -> Unit
) {
    val summary = if (inputPricePerM > 0.0 || outputPricePerM > 0.0) {
        stringResource(
            R.string.stats2_price_summary,
            TokenStats.formatCost(inputPricePerM),
            TokenStats.formatCost(outputPricePerM)
        )
    } else {
        stringResource(R.string.stats2_price_unset)
    }
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = Spacing.sm)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.stats2_price_settings),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(start = Spacing.xs)
            )
        }
    }
}
@Composable
internal fun RangeRow(current: StatsRange, onSelect: (StatsRange) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        StatsRange.entries.forEach { range ->
            val selected = range == current
            Surface(
                shape = RoundedCornerShape(Radius.lg),
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier.clickable { onSelect(range) }
            ) {
                Text(
                    text = stringResource(range.labelRes),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = Spacing.md, vertical = 8.dp)
                )
            }
        }
    }
}
@Composable
internal fun StatCard(title: String, value: String, modifier: Modifier = Modifier, subtitle: String? = null) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(Spacing.md)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(top = 2.dp)
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
/**
 * 面积折线图：输入/输出/缓存三条序列，纵轴 0..max 分 10 档画水平虚线与左侧刻度，
 * 横轴保留首/中/末标签；点数少于 2 时降级为柱，不绘制折线。
 */
@Composable
internal fun TrendChart(points: List<SeriesPoint>) {
    val inputColor = MaterialTheme.colorScheme.primary
    val outputColor = MaterialTheme.colorScheme.secondary
    val cacheColor = MaterialTheme.colorScheme.outline
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val axisColor = MaterialTheme.colorScheme.outline
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = axisColor)
    val textMeasurer = rememberTextMeasurer()
    val maxValue = androidx.compose.runtime.remember(points) {
        points.maxOfOrNull {
            maxOf(it.promptTokens, it.completionTokens, it.cachedTokens)
        }?.coerceAtLeast(1L) ?: 1L
    }
    val ticks = androidx.compose.runtime.remember(maxValue, axisStyle, textMeasurer) {
        (10 downTo 0).map { level ->
            val layout = textMeasurer.measure(
                text = TokenStats.formatTokens(maxValue * level / 10),
                style = axisStyle
            )
            level to layout
        }
    }
    val series = androidx.compose.runtime.remember(points, inputColor, outputColor, cacheColor) {
        listOf(
            inputColor to points.map { it.promptTokens },
            outputColor to points.map { it.completionTokens },
            cacheColor to points.map { it.cachedTokens }
        )
    }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val dashEffect = androidx.compose.runtime.remember(density) {
        val dashPx = with(density) { 6.dp.toPx() }
        PathEffect.dashPathEffect(floatArrayOf(dashPx, dashPx))
    }
    Column {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(170.dp)
        ) {
            if (points.isEmpty()) return@Canvas
            // 纵轴 0..max 含首尾共 11 条网格线，刻度文字右对齐在左侧留白区
            val gutter = ticks.maxOf { it.second.size.width }.toFloat() + 8.dp.toPx()
            val chartWidth = (size.width - gutter).coerceAtLeast(1f)
            ticks.forEach { (level, layout) ->
                val y = size.height * (10 - level) / 10f
                drawLine(
                    color = gridColor,
                    start = Offset(gutter, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = dashEffect
                )
                drawText(
                    textLayoutResult = layout,
                    color = axisColor,
                    topLeft = Offset(gutter - 8.dp.toPx() - layout.size.width, y - layout.size.height / 2f)
                )
            }
            if (points.size >= 2) {
                val n = points.size
                fun x(index: Int) = gutter + chartWidth * index / (n - 1)
                fun y(value: Long) = size.height * (1f - value.toFloat() / maxValue)
                series.forEach { (color, values) ->
                    val area = Path().apply {
                        moveTo(x(0), size.height)
                        values.forEachIndexed { index, value -> lineTo(x(index), y(value)) }
                        lineTo(x(n - 1), size.height)
                        close()
                    }
                    drawPath(area, color.copy(alpha = 0.15f))
                }
                series.forEach { (color, values) ->
                    val line = Path().apply {
                        values.forEachIndexed { index, value ->
                            if (index == 0) moveTo(x(0), y(value)) else lineTo(x(index), y(value))
                        }
                    }
                    drawPath(
                        path = line,
                        color = color,
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            } else {
                // 单桶场景（分桶固定 >= 7，仅作防御）：退化为三根细柱
                val point = points.first()
                val bars = listOf(
                    inputColor to point.promptTokens,
                    outputColor to point.completionTokens,
                    cacheColor to point.cachedTokens
                )
                val barWidth = chartWidth * 0.12f
                val gap = barWidth
                val totalWidth = bars.size * barWidth + (bars.size - 1) * gap
                val startX = gutter + (chartWidth - totalWidth) / 2f
                bars.forEachIndexed { index, (color, value) ->
                    val barHeight = size.height * value.toFloat() / maxValue
                    drawRect(
                        color = color,
                        topLeft = Offset(startX + index * (barWidth + gap), size.height - barHeight),
                        size = Size(barWidth, barHeight)
                    )
                }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val labels = listOfNotNull(
                points.firstOrNull()?.label,
                points.getOrNull(points.size / 2)?.label,
                points.lastOrNull()?.label
            )
            labels.forEach {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}
@Composable
internal fun Legend() {
    val cacheColor = MaterialTheme.colorScheme.outline
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        LegendDot(MaterialTheme.colorScheme.primary, stringResource(R.string.stats_legend_input))
        LegendDot(MaterialTheme.colorScheme.secondary, stringResource(R.string.stats_legend_output))
        LegendDot(cacheColor, stringResource(R.string.stats2_legend_cache))
    }
}
@Composable
internal fun LegendDot(color: androidx.compose.ui.graphics.Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.size(8.dp).background(color, RoundedCornerShape(Radius.sm)))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = Spacing.xs)
        )
    }
}
@Composable
internal fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = Spacing.xl, top = Spacing.lg, bottom = Spacing.sm)
    )
}
/**
 * 「调用记录」section header：标题 + 行尾的范围删除按钮。
 * padding 与 [SectionTitle] 完全一致（start=xl / top=lg / bottom=sm）——
 * 只是把标题换成 weight(1f) 的 Text，右侧塞 IconButton，不改原有留白。
 * IconButton 自带 48dp 触摸目标，会吃掉左右 12dp，所以标题侧补一个 end padding
 * 抵消掉，视觉上和单独一行标题保持同一个左边界与行高节奏。
 */
@Composable
internal fun SectionTitleWithAction(
    text: String,
    actionContentDescription: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Spacing.xl, top = Spacing.lg, bottom = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .weight(1f)
                .padding(end = Spacing.md)
        )
        IconButton(
            onClick = onAction,
            modifier = Modifier.size(32.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = actionContentDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}
/** 分组删除的维度：供应商 / 模型。界面只用于分发回调，不参与聚合。 */
internal enum class GroupDimension { PROVIDER, MODEL }

/** 待确认的分组删除目标：[group] 携带 key 与条数，供确认弹窗展示。 */
internal data class GroupDeleteTarget(val dimension: GroupDimension, val group: GroupStat)

@Composable
internal fun GroupRow(
    group: GroupStat,
    showRate: Boolean = false,
    selected: Boolean = false,
    /** null = 不显示删除键（该维度不支持按分组删除时用）。 */
    onDelete: (() -> Unit)? = null,
    /** 非 null 时整行可点击（用于筛选明细）。 */
    onClick: (() -> Unit)? = null
) {
    val calls = stringResource(
        R.string.stats2_group_calls,
        group.calls,
        TokenStats.formatTokens(group.promptTokens),
        TokenStats.formatTokens(group.completionTokens)
    )
    val baseDetail = when {
        showRate -> stringResource(R.string.stats2_group_rate, TokenStats.formatRate(group.successRate))
        group.retries > 0 -> stringResource(R.string.stats_retries, group.retries)
        else -> stringResource(R.string.stats_no_retry)
    }
    val detailParts = buildList {
        add(baseDetail)
        if (group.cachedTokens > 0) {
            add("${stringResource(R.string.stats_cache_rate)} ${TokenStats.formatRate(group.cacheHitRate)}")
        }
        if (group.cacheCreationTokens > 0) {
            add(stringResource(R.string.stats_cache_created, TokenStats.formatTokens(group.cacheCreationTokens)))
        }
    }
    val detail = detailParts.joinToString(" · ")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .let { m ->
                if (selected) m.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)) else m
            }
            .let { m -> if (onClick != null) m.clickable(onClick = onClick) else m }
            .padding(start = Spacing.xl, end = Spacing.xs, top = Spacing.xs)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = group.key,
                    style = MaterialTheme.typography.bodyLarge,
                    fontFamily = FontFamily.Monospace,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (selected) {
                    Surface(
                        shape = RoundedCornerShape(Radius.sm),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = stringResource(R.string.stats_filter_selected_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }
            }
            Text(
                text = calls,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (onDelete != null) {
                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = stringResource(R.string.stats3_group_delete),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        Text(
            text = detail,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.padding(bottom = Spacing.xs)
        )
    }
    HorizontalDivider(modifier = Modifier.padding(horizontal = Spacing.xl))
}
@Composable
internal fun RecordRow(
    record: TokenStatEntity,
    timeFormat: SimpleDateFormat,
    onDelete: () -> Unit
) {
    val metaParts = buildList {
        add("入 ${TokenStats.formatTokens(record.promptTokens.toLong())}")
        add("出 ${TokenStats.formatTokens(record.completionTokens.toLong())}")
        if (record.cachedTokens > 0) {
            add("缓存 ${TokenStats.formatTokens(record.cachedTokens.toLong())}")
        }
        if (record.cacheCreationTokens > 0) {
            add("建缓存 ${TokenStats.formatTokens(record.cacheCreationTokens.toLong())}")
        }
        add(if (record.isWarmRound) "热轮" else "冷轮")
        if (record.retries > 0) {
            add("重试 ${record.retries}")
        }
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = timeFormat.format(Date(record.createdAt)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = record.providerName.ifBlank { record.providerId },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Spacing.md).weight(1f)
            )
            Text(
                text = record.model,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = if (record.ok) "" else stringResource(R.string.stats_failed),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = Spacing.sm)
            )
            // 单条删除：放在行尾，和顶栏「清空全部」分开，避免误触整表清空
            IconButton(
                onClick = onDelete,
                modifier = Modifier.padding(start = Spacing.xs).size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = stringResource(R.string.stats_delete_one),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Text(
            text = metaParts.joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.padding(bottom = 2.dp)
        )
    }
}
@Composable
internal fun Pager(pageIndex: Int, totalRecords: Int, onPrev: () -> Unit, onNext: () -> Unit) {
    val pages = TokenStats.pageCount(totalRecords, TokenStats.PAGE_SIZE)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onPrev, enabled = pageIndex > 0) { Text(stringResource(R.string.stats_prev)) }
        Text(
            text = stringResource(R.string.stats_page, pageIndex + 1, pages, totalRecords),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        TextButton(onClick = onNext, enabled = pageIndex < pages - 1) { Text(stringResource(R.string.stats_next)) }
    }
}
