package com.mobileagent.ui.settings

import com.mobileagent.data.prefs.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.data.stats.BudgetLimits
import com.mobileagent.data.stats.BudgetPolicy
import com.mobileagent.data.stats.TokenStats
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 会话用量统计最多回看多少条消息。
 *
 * 设置页只在打开/保存后算一次，2000 条足够覆盖一个很长的会话；
 * 不设上限则要把整个会话的消息全读进内存，长会话会明显卡一下。
 */
private const val SESSION_USAGE_MESSAGE_LIMIT = 2000

/** 预算页一次取数的快照（今日 token / 今日费用 / 最近会话 token）。 */
private data class UsageSnapshot(
    val today: Long,
    val cost: Double?,
    val session: Long?,
    val hasSession: Boolean
)

/**
 * Token 预算设置页（1.21.52）。
 *
 * 读写都直接走 [com.mobileagent.data.prefs.SettingsStore]（与 CleartextHostsCard 同一做法）：
 * 这两个上限只被 AgentRunner 读，不需要进 SettingsViewModel 的 state，
 * 也就不必为一个新页面去改 ViewModel（那里一改就要连带改它的构造函数与所有调用点）。
 *
 * 保存是显式的（不是边输边存）：预算值一旦写进去就会拦人，输到一半的「10000」→「1」
 * 中间态被持久化会让下一次对话直接超限。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BudgetSettingsScreen(
    onBack: () -> Unit,
    onOpenTokenStats: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { ServiceLocator.from(context).settingsStore }
    // 用 WithLifecycle 版本：页面不可见时停掉 DataStore 的收集，
    // 回前台重新收集时 DataStore 会先吐当前值，因此不会停在旧值上。
    val settings by store.settings.collectAsStateWithLifecycle(initialValue = null)

    // 输入框的编辑态：null = 跟随已保存的值（用户没动过），非 null = 用户正在改。
    var dailyInput by remember { mutableStateOf<String?>(null) }
    var sessionInput by remember { mutableStateOf<String?>(null) }
    var costInput by remember { mutableStateOf<String?>(null) }
    // 单价两输入（原型预算页要求）：读写仍走已有的 store.setInputPricePerM/setOutputPricePerM，
    // 与用量统计页的价格弹窗共用同一份设置，不新增存储 key、不改任何 setter 语义。
    var inputPriceInput by remember { mutableStateOf<String?>(null) }
    var outputPriceInput by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    val savedDaily = settings?.dailyTokenLimit ?: 0L
    val savedSession = settings?.sessionTokenLimit ?: 0L
    val savedCost = settings?.dailyCostLimitUsd ?: 0.0
    val savedInputPrice = settings?.inputPricePerM ?: 0.0
    val savedOutputPrice = settings?.outputPricePerM ?: 0.0
    val dailyText = dailyInput ?: if (savedDaily > 0) savedDaily.toString() else ""
    val sessionText = sessionInput ?: if (savedSession > 0) savedSession.toString() else ""
    val costText = costInput ?: formatCostInput(savedCost)
    val inputPriceText = inputPriceInput ?: formatCostInput(savedInputPrice)
    val outputPriceText = outputPriceInput ?: formatCostInput(savedOutputPrice)
    val parsedDaily = BudgetPolicy.parseLimitInput(dailyText)
    val parsedSession = BudgetPolicy.parseLimitInput(sessionText)
    val parsedCost = BudgetPolicy.parseCostInput(costText)
    val parsedInputPrice = BudgetPolicy.parseCostInput(inputPriceText)
    val parsedOutputPrice = BudgetPolicy.parseCostInput(outputPriceText)
    val inputValid = parsedDaily != null && parsedSession != null && parsedCost != null &&
        parsedInputPrice != null && parsedOutputPrice != null
    // settings 还没发射（首帧）时禁止保存：此时两个输入都读成空串 = 0，
    // 用户手快点一下就把上限全关了。
    val canSave = inputValid && settings != null
    val hasUnsavedChanges = settings != null && (
        parsedDaily != savedDaily ||
            parsedSession != savedSession ||
            parsedCost != savedCost ||
            parsedInputPrice != savedInputPrice ||
            parsedOutputPrice != savedOutputPrice
        )

    fun saveAll() {
        val daily = parsedDaily ?: return
        val session = parsedSession ?: return
        val cost = parsedCost ?: return
        val inPrice = parsedInputPrice ?: return
        val outPrice = parsedOutputPrice ?: return
        scope.launch {
            store.setDailyTokenLimit(daily)
            store.setSessionTokenLimit(session)
            store.setDailyCostLimitUsd(cost)
            store.setInputPricePerM(inPrice)
            store.setOutputPricePerM(outPrice)
            dailyInput = null
            sessionInput = null
            costInput = null
            inputPriceInput = null
            outputPriceInput = null
            saved = true
        }
    }

    // 用量展示：今日走 token_stats 聚合；会话用量走消息上的用量元信息
    // （AgentRunner 的预算检查也是同一口径，两边数字才对得上）。
    var usedToday by remember { mutableStateOf<Long?>(null) }
    var usedCost by remember { mutableStateOf<Double?>(null) }
    var usedSession by remember { mutableStateOf<Long?>(null) }
    var hasSession by remember { mutableStateOf(false) }
    LaunchedEffect(
        settings?.dailyTokenLimit,
        settings?.sessionTokenLimit,
        settings?.dailyCostLimitUsd,
        settings?.inputPricePerM,
        settings?.outputPricePerM,
        saved
    ) {
        val locator = ServiceLocator.from(context)
        val personaId = settings?.activePersonaId ?: -1L
        val usage = withContext(Dispatchers.IO) {
            com.mobileagent.util.runCatchingCancellable {
                val summary = TokenStats.summarize(
                    locator.tokenStatDao.since(TokenStats.dayStart(System.currentTimeMillis()))
                )
                val today = summary.totalTokens
                // 费用按当前设置里的单价折算；单价未填时为 null（界面显示「—」）。
                val cost = TokenStats.estimateCost(
                    summary.promptTokens,
                    summary.completionTokens,
                    settings?.inputPricePerM ?: 0.0,
                    settings?.outputPricePerM ?: 0.0
                )
                // 最近会话：observeSessions 已按 updatedAt 倒序，取第一条即可。
                // 只用公开的 chatRepository（ServiceLocator 没有暴露 SessionDao/MessageDao）。
                val latest = locator.chatRepository.observeSessions(personaId).first().firstOrNull()
                val session = latest?.let { s ->
                    locator.chatRepository
                        .observeMessages(s.id, limit = SESSION_USAGE_MESSAGE_LIMIT)
                        .first()
                        .sumOf { m ->
                            (m.promptTokens ?: 0).toLong() + (m.completionTokens ?: 0).toLong()
                        }
                }
                UsageSnapshot(today, cost, session, latest != null)
            }.getOrNull()
        }
        usedToday = usage?.today
        usedCost = usage?.cost
        usedSession = usage?.session
        hasSession = usage?.hasSession ?: false
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.budget_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                },
                actions = {
                    if (hasUnsavedChanges) {
                        TextButton(onClick = { saveAll() }, enabled = canSave) {
                            Text(stringResource(R.string.common_save))
                        }
                    } else if (onOpenTokenStats != null) {
                        TextButton(onClick = onOpenTokenStats) {
                            Text(stringResource(R.string.budget_view_stats))
                        }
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
                    .padding(horizontal = Spacing.lg)
            ) {
                // 今日用量卡置顶：进页面先看「用了多少」，配可视化进度条与三段预警。
                val limits = BudgetLimits(savedDaily, savedSession)
                val dailyRatio = if (limits.dailyTokens > 0 && usedToday != null) {
                    usedToday!!.toFloat() / limits.dailyTokens.toFloat()
                } else null
                val costRatio = if (savedCost > 0.0 && usedCost != null) {
                    (usedCost!! / savedCost).toFloat()
                } else null
                val sessionRatio = if (hasSession && limits.sessionTokens > 0 && usedSession != null) {
                    usedSession!!.toFloat() / limits.sessionTokens.toFloat()
                } else null
                val maxRatio = listOfNotNull(dailyRatio, costRatio, sessionRatio).maxOrNull()

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = Spacing.lg),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(Spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.budget_usage_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            if (maxRatio != null) {
                                BudgetStatusPill(ratio = maxRatio)
                            }
                        }

                        BudgetUsageRow(
                            label = stringResource(
                                R.string.budget_usage_today,
                                usageText(usedToday, limits.dailyTokens)
                            ),
                            ratio = dailyRatio
                        )

                        usedCost?.let { cost ->
                            BudgetUsageRow(
                                label = stringResource(
                                    R.string.budget_usage_cost,
                                    costUsageText(cost, savedCost)
                                ),
                                ratio = costRatio
                            )
                        }

                        if (hasSession) {
                            BudgetUsageRow(
                                label = stringResource(
                                    R.string.budget_usage_session,
                                    usageText(usedSession, limits.sessionTokens)
                                ),
                                ratio = sessionRatio
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.budget_usage_session_none),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }

                if (hasUnsavedChanges) {
                    Surface(
                        shape = RoundedCornerShape(Radius.md),
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.4f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = Spacing.md)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Edit,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.budget_unsaved_banner),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            FilledTonalButton(
                                onClick = { saveAll() },
                                enabled = canSave
                            ) {
                                Text(stringResource(R.string.budget_save_now))
                            }
                        }
                    }
                }

                // 分组一：Token 上限（日 / 会话）+ 常用快捷预设
                V2Card(
                    modifier = Modifier.padding(top = Spacing.lg)
                ) {
                    Column(modifier = Modifier.padding(Spacing.lg)) {
                        Text(
                            text = stringResource(R.string.budget_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = dailyText,
                            onValueChange = {
                                dailyInput = it
                                saved = false
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = Spacing.md),
                            singleLine = true,
                            isError = parsedDaily == null,
                            label = { Text(stringResource(R.string.budget_daily_label)) },
                            placeholder = { Text(stringResource(R.string.budget_input_hint)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        FlowRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = Spacing.xs),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            val dailyPresets = listOf(
                                100_000L to "100K",
                                500_000L to "500K",
                                1_000_000L to "1M",
                                0L to stringResource(R.string.budget_preset_unlimited)
                            )
                            dailyPresets.forEach { (preset, label) ->
                                FilterChip(
                                    selected = parsedDaily == preset,
                                    onClick = {
                                        dailyInput = if (preset == 0L) "" else preset.toString()
                                        saved = false
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }
                        OutlinedTextField(
                            value = sessionText,
                            onValueChange = {
                                sessionInput = it
                                saved = false
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = Spacing.md),
                            singleLine = true,
                            isError = parsedSession == null,
                            label = { Text(stringResource(R.string.budget_session_label)) },
                            placeholder = { Text(stringResource(R.string.budget_input_hint)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                    }
                }

                // 分组二：费用上限与预设
                V2Card(
                    modifier = Modifier.padding(vertical = Spacing.lg)
                ) {
                    Column(modifier = Modifier.padding(Spacing.lg)) {
                        OutlinedTextField(
                            value = costText,
                            onValueChange = {
                                costInput = it
                                saved = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            isError = parsedCost == null,
                            label = { Text(stringResource(R.string.budget_cost_label)) },
                            placeholder = { Text(stringResource(R.string.budget_cost_hint)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                        )
                        FlowRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = Spacing.xs),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            val costPresets = listOf(
                                1.0 to "$1",
                                5.0 to "$5",
                                20.0 to "$20",
                                0.0 to stringResource(R.string.budget_preset_unlimited)
                            )
                            costPresets.forEach { (preset, label) ->
                                FilterChip(
                                    selected = parsedCost == preset,
                                    onClick = {
                                        costInput = formatCostInput(preset)
                                        saved = false
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.budget_cost_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = Spacing.xs)
                        )
                        if (!inputValid) {
                            Text(
                                text = stringResource(
                                    if (parsedDaily == null || parsedSession == null) {
                                        R.string.budget_input_invalid
                                    } else {
                                        R.string.budget_cost_invalid
                                    }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = Spacing.sm)
                            )
                        }
                        Text(
                            text = stringResource(R.string.budget_warn_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = Spacing.md)
                        )
                    }
                }

                // 分组三：单价（复用已有的 store 单价读写，与用量统计页价格弹窗同一份数据）。
                V2Card {
                    Column(modifier = Modifier.padding(Spacing.lg)) {
                        Text(
                            text = stringResource(R.string.budget_price_group),
                            style = MaterialTheme.typography.titleSmall
                        )
                        OutlinedTextField(
                            value = inputPriceText,
                            onValueChange = { inputPriceInput = it; saved = false },
                            modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
                            singleLine = true,
                            isError = parsedInputPrice == null,
                            label = { Text(stringResource(R.string.budget_input_price_label)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                        )
                        OutlinedTextField(
                            value = outputPriceText,
                            onValueChange = { outputPriceInput = it; saved = false },
                            modifier = Modifier.fillMaxWidth().padding(top = Spacing.md),
                            singleLine = true,
                            isError = parsedOutputPrice == null,
                            label = { Text(stringResource(R.string.budget_output_price_label)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                        )
                        Text(
                            text = stringResource(R.string.budget_cost_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = Spacing.xs)
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = Spacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            Button(
                                enabled = canSave,
                                onClick = { saveAll() }
                            ) { Text(stringResource(R.string.common_save)) }
                            TextButton(
                                onClick = { confirmClear = true },
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                )
                            ) { Text(stringResource(R.string.budget_clear)) }
                            if (saved && !hasUnsavedChanges) {
                                Text(
                                    text = stringResource(R.string.budget_saved),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(start = Spacing.xs)
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(Spacing.xl))
            }
        }
    }

    if (confirmClear) {
        AppAlertDialog(
            onDismissRequest = { confirmClear = false },
            icon = { Icon(Icons.Default.DeleteOutline, contentDescription = null) },
            title = { Text(stringResource(R.string.budget_clear_confirm_title)) },
            text = { Text(stringResource(R.string.budget_clear_confirm_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        scope.launch {
                            store.setDailyTokenLimit(0L)
                            store.setSessionTokenLimit(0L)
                            store.setDailyCostLimitUsd(0.0)
                            store.setInputPricePerM(0.0)
                            store.setOutputPricePerM(0.0)
                            dailyInput = null
                            sessionInput = null
                            costInput = null
                            inputPriceInput = null
                            outputPriceInput = null
                            saved = true
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.budget_clear_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun BudgetStatusPill(ratio: Float) {
    val (labelRes, container, content) = when {
        ratio >= 1f -> Triple(
            R.string.budget_status_over,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        ratio >= 0.8f -> Triple(
            R.string.budget_status_warn,
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        else -> Triple(
            R.string.budget_status_ok,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
    }
    Surface(shape = RoundedCornerShape(Radius.sm), color = container) {
        Text(
            text = stringResource(labelRes),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = content,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun BudgetUsageRow(label: String, ratio: Float?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.weight(1f)
            )
            if (ratio != null) {
                val pct = (ratio * 100f).roundToInt().coerceAtLeast(0)
                val pctColor = when {
                    ratio >= 1f -> MaterialTheme.colorScheme.error
                    ratio >= 0.8f -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onPrimaryContainer
                }
                Text(
                    text = "$pct%",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = pctColor
                )
            }
        }
        if (ratio != null) {
            val barColor = when {
                ratio >= 1f -> MaterialTheme.colorScheme.error
                ratio >= 0.8f -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.primary
            }
            LinearProgressIndicator(
                progress = { ratio.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = barColor,
                trackColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.16f)
            )
        }
    }
}

/**
 * 费用输入框的显示值：整数不补小数位（2.0 → "2"），有小数才保留两位。
 * 直接把 Double 转字符串会出现 "2.0"，用户一改一存就多出一个无用小数位。
 */
private fun formatCostInput(value: Double): String = when {
    value <= 0.0 -> ""
    value % 1.0 == 0.0 && value <= Long.MAX_VALUE.toDouble() -> value.toLong().toString()
    else -> String.format(java.util.Locale.US, "%.2f", value)
}

/** 「已用 / 上限」的费用串；未配上限时只显示已用值 + 本地化的「不限」。 */
@Composable
private fun costUsageText(used: Double, limitUsd: Double): String {
    val unlimited = stringResource(R.string.budget_unlimited)
    return if (limitUsd > 0.0) {
        "${BudgetPolicy.formatUsd(used)} / ${BudgetPolicy.formatUsd(limitUsd)}"
    } else {
        "${BudgetPolicy.formatUsd(used)} / $unlimited"
    }
}

@Composable
private fun usageText(used: Long?, limit: Long): String {
    val unlimited = stringResource(R.string.budget_unlimited)
    if (used == null) return if (limit > 0) "— / ${BudgetPolicy.formatTokens(limit)}" else "—"
    return if (limit > 0) {
        BudgetPolicy.formatUsage(used, limit)
    } else {
        "${BudgetPolicy.formatTokens(used)} / $unlimited"
    }
}
