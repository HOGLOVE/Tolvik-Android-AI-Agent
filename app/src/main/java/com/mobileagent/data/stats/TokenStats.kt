package com.mobileagent.data.stats

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.mobileagent.model.TokenStatArchiveEntity
import com.mobileagent.model.TokenStatEntity
import java.util.Calendar
import androidx.annotation.StringRes
import com.mobileagent.R
import java.util.Locale
import java.util.TimeZone

/** 统计页的时间范围。 */
enum class StatsRange(@StringRes val labelRes: Int) {
    TODAY(R.string.stats_range_today),
    WEEK(R.string.stats_range_week),
    MONTH(R.string.stats_range_month),
    ALL(R.string.stats_range_all)
}

data class StatsSummary(
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val requests: Int,
    val retries: Int,
    val okCount: Int,
    val failedCount: Int,
    val cacheCreationTokens: Long = 0L,
    val warmPromptTokens: Long = 0L,
    val warmCachedTokens: Long = 0L,
    val coldPromptTokens: Long = 0L,
    val coldCachedTokens: Long = 0L
) {
    val totalTokens: Long get() = promptTokens + completionTokens

    /** 无请求时没有意义，返回 null。 */
    val successRate: Float? get() = requests.takeIf { it > 0 }?.let { okCount.toFloat() / it }

    /** 供应商不回缓存信息时为 null。 */
    val cacheHitRate: Float?
        get() = promptTokens.takeIf { it > 0 }?.let { cachedTokens.toFloat() / it }

    /** 热轮缓存命中率（无热轮记录时为 null）。 */
    val warmCacheHitRate: Float?
        get() = warmPromptTokens.takeIf { it > 0 }?.let { warmCachedTokens.toFloat() / it }

    /** 冷轮缓存命中率（无冷轮记录时为 null）。 */
    val coldCacheHitRate: Float?
        get() = coldPromptTokens.takeIf { it > 0 }?.let { coldCachedTokens.toFloat() / it }
}

/** 趋势里的一个桶。 */
data class SeriesPoint(
    val label: String,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long
)

data class GroupStat(
    val key: String,
    val calls: Int,
    val promptTokens: Long,
    val completionTokens: Long,
    val retries: Int,
    val okCount: Int,
    val cachedTokens: Long = 0L,
    val cacheCreationTokens: Long = 0L
) {
    val totalTokens: Long get() = promptTokens + completionTokens

    val successRate: Float? get() = calls.takeIf { it > 0 }?.let { okCount.toFloat() / it }

    /** 该分组的缓存命中率（无 prompt 或未上报缓存时为 0 / null）。 */
    val cacheHitRate: Float? get() = promptTokens.takeIf { it > 0 }?.let { cachedTokens.toFloat() / it }
}

/** token 统计的聚合逻辑：纯函数，便于单测。 */
object TokenStats {
    private val CSV_TIME_FORMATTER: java.time.format.DateTimeFormatter =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)


    private const val HOUR_MS = 60L * 60 * 1000
    private const val DAY_MS = 24L * HOUR_MS

    fun dayStart(millis: Long, zone: TimeZone = TimeZone.getDefault()): Long =
        Calendar.getInstance(zone).apply {
            timeInMillis = millis
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    /** 区间起点；[StatsRange.ALL] 返回 0。按本地日历偏移，避免 DST 切换日偏差 1 小时。 */
    fun rangeStart(range: StatsRange, now: Long, zone: TimeZone = TimeZone.getDefault()): Long =
        when (range) {
            StatsRange.ALL -> 0L
            StatsRange.TODAY -> dayStart(now, zone)
            StatsRange.WEEK -> shiftDays(dayStart(now, zone), -6, zone)
            StatsRange.MONTH -> shiftDays(dayStart(now, zone), -29, zone)
        }

    private fun shiftDays(dayMillis: Long, deltaDays: Int, zone: TimeZone): Long =
        Calendar.getInstance(zone).apply {
            timeInMillis = dayMillis
            add(Calendar.DAY_OF_YEAR, deltaDays)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    /**
     * [millis] 所在本地小时的起始毫秒：本地午夜起按整小时偏移。
     * 与 [series] 的 TODAY 分桶同源（桶起点 = 本地午夜 + i*HOUR_MS），
     * 所以 +5:30/+5:45 这类半小时时区下也能对上号。
     */
    fun hourStart(millis: Long, zone: TimeZone = TimeZone.getDefault()): Long {
        val day = dayStart(millis, zone)
        return day + ((millis - day) / HOUR_MS) * HOUR_MS
    }

    /**
     * 趋势图所有桶的起始毫秒（升序）：今天 24 个小时桶，近 7 天 7 个日桶，
     * 近 30 天 30 个日桶。
     *
     * 选「全部」时，桶从**最早一条记录**所在日算到今天（[allStarts]），
     * 而不是固定 30 天——否则汇总数字是全量、图上只画近 30 天，两者对不上。
     * 传入的 [rows] 只用于取最早时间；为空时退回 30 天窗口。
     * 抽出来给 [series] 与 [seriesWithArchive] 共用，保证实时行与存档行落到同一批桶里。
     */
    fun bucketStarts(
        range: StatsRange,
        now: Long,
        zone: TimeZone = TimeZone.getDefault(),
        earliestMillis: Long? = null
    ): List<Long> {
        if (range == StatsRange.ALL) return allStarts(earliestMillis, now, zone)
        val todayStart = dayStart(now, zone)
        if (range == StatsRange.TODAY) {
            return (0 until 24).map { todayStart + it * HOUR_MS }
        }
        val buckets = if (range == StatsRange.WEEK) 7 else 30
        return (0 until buckets).map { shiftDays(todayStart, it - (buckets - 1), zone) }
    }

    /**
     * 「全部」的日桶：从最早记录所在日到今天。
     * 上限 [MAX_BUCKETS] 天：极早的记录（如导入的旧数据）不应画出上千个空桶。
     */
    private fun allStarts(earliestMillis: Long?, now: Long, zone: TimeZone): List<Long> {
        val todayStart = dayStart(now, zone)
        val earliest = earliestMillis ?: return defaultDayStarts(todayStart, zone)
        if (earliest >= todayStart) return listOf(todayStart)
        val earliestDay = dayStart(earliest, zone)
        var span = 1
        var cursor = earliestDay
        while (cursor < todayStart && span < MAX_BUCKETS) {
            cursor = shiftDays(cursor, 1, zone)
            span += 1
        }
        val buckets = span.coerceIn(1, MAX_BUCKETS)
        // 超出上限时从今天往前取，保证最近的数据一定在窗口内
        return (0 until buckets).map { shiftDays(todayStart, it - (buckets - 1), zone) }
    }

    private fun defaultDayStarts(todayStart: Long, zone: TimeZone): List<Long> =
        (0 until 30).map { shiftDays(todayStart, it - 29, zone) }

    /**
     * 「删除当前范围内全部记录」传给 DAO 的 since 值：与 [rangeStart] 同源，
     * 但语义是「删到哪为止」——[StatsRange.ALL] 取 0，配合 `createdAt >= since`
     * 即等于删整表。单独包一层是为了让「ALL 删全部」这条规则有据可查、可单测。
     */
    fun rangeDeleteSince(range: StatsRange, now: Long, zone: TimeZone = TimeZone.getDefault()): Long =
        rangeStart(range, now, zone)

    /**
     * 「分组删除」时筛选待存档行的谓词：只留 [since] 以来、且属于该分组的行。
     *
     * 必须与 DAO 的删除条件一一对应（分组键一致 + 同一个 [since] 下界），否则会出现两种偏差：
     * 取多了 → 没删掉的行也进了存档，汇总虚高；取少了 → 删掉的行没进存档，汇总回退。
     * 抽成纯函数是为了让「doomed 与 delete 同源」这条规则可单测。
     */
    fun archiveCandidates(
        rows: List<TokenStatEntity>,
        since: Long,
        dimension: String,
        groupKey: String
    ): List<TokenStatEntity> = rows.filter { row ->
        row.createdAt >= since && when (dimension) {
            TokenStatArchiveEntity.DIM_PROVIDER -> providerKey(row) == groupKey
            TokenStatArchiveEntity.DIM_MODEL -> row.model == groupKey
            else -> false
        }
    }

    fun summarize(rows: List<TokenStatEntity>): StatsSummary = StatsSummary(
        promptTokens = rows.sumOf { it.promptTokens.toLong() },
        completionTokens = rows.sumOf { it.completionTokens.toLong() },
        cachedTokens = rows.sumOf { it.cachedTokens.toLong() },
        requests = rows.size,
        retries = rows.sumOf { it.retries },
        okCount = rows.count { it.ok },
        failedCount = rows.count { !it.ok },
        cacheCreationTokens = rows.sumOf { it.cacheCreationTokens.toLong() },
        warmPromptTokens = rows.filter { it.isWarmRound }.sumOf { it.promptTokens.toLong() },
        warmCachedTokens = rows.filter { it.isWarmRound }.sumOf { it.cachedTokens.toLong() },
        coldPromptTokens = rows.filter { !it.isWarmRound }.sumOf { it.promptTokens.toLong() },
        coldCachedTokens = rows.filter { !it.isWarmRound }.sumOf { it.cachedTokens.toLong() }
    )

    /**
     * 趋势分桶：今天按小时（24 桶），近 7 天按天（7 桶），其余按天取最近 30 天。
     */
    fun series(
        rows: List<TokenStatEntity>,
        range: StatsRange,
        now: Long,
        zone: TimeZone = TimeZone.getDefault(),
        /** 小时轴标签格式化；默认保持中文「N时」，Compose 侧注入本地化字符串。 */
        hourLabel: (Int) -> String = { hour -> "${hour}时" }
    ): List<SeriesPoint> {
        val hourly = range == StatsRange.TODAY
        val starts = bucketStarts(range, now, zone, rows.minOfOrNull { it.createdAt })
        val buckets = starts.size

        val prompt = LongArray(buckets)
        val completion = LongArray(buckets)
        val cached = LongArray(buckets)
        val start = starts.firstOrNull() ?: 0L
        val endExclusive = if (starts.isEmpty()) {
            0L
        } else if (hourly) {
            starts.last() + HOUR_MS
        } else {
            shiftDays(starts.last(), 1, zone)
        }
        rows.forEach { row ->
            // 用二分定位 DST 感知的桶边界，避免跨夏令时（23h/25h）按固定 DAY_MS 除法偏移 1 天，
            // 同时严格过滤超出最后一个桶上界 [endExclusive) 的未来时间戳
            if (row.createdAt < start || row.createdAt >= endExclusive) return@forEach
            val rawIdx = starts.binarySearch(row.createdAt)
            val index = if (rawIdx >= 0) rawIdx else -rawIdx - 2
            if (index in 0 until buckets) {
                prompt[index] += row.promptTokens
                completion[index] += row.completionTokens
                cached[index] += row.cachedTokens
            }
        }

        return labeledSeries(starts, prompt, completion, cached, hourly, zone, hourLabel)
    }

    /** 桶数组 → 带标签的 [SeriesPoint]；[series] 与 [seriesWithArchive] 共用。 */
    private fun labeledSeries(
        starts: List<Long>,
        prompt: LongArray,
        completion: LongArray,
        cached: LongArray,
        hourly: Boolean,
        zone: TimeZone,
        hourLabel: (Int) -> String
    ): List<SeriesPoint> {
        val calendar = Calendar.getInstance(zone)
        return starts.indices.map { index ->
            calendar.timeInMillis = starts[index]
            val label = if (hourly) {
                hourLabel(calendar.get(Calendar.HOUR_OF_DAY))
            } else {
                "${calendar.get(Calendar.MONTH) + 1}/${calendar.get(Calendar.DAY_OF_MONTH)}"
            }
            SeriesPoint(label, prompt[index], completion[index], cached[index])
        }
    }
    /**
     * 供应商分组键（纯函数）：显示名优先、为空回退 id。
     * 实时分组、存档累加（[accumulateArchive]）与按分组删除三处**必须共用**这一个函数，
     * 否则「显示的键」与「能删到的键」会不一致——表现为删完分组还在，或存档写错维度。
     */
    fun providerKey(row: TokenStatEntity): String =
        row.providerName.ifBlank { row.providerId }

    fun groupByProvider(rows: List<TokenStatEntity>): List<GroupStat> =
        rows.groupBy { providerKey(it) }
            .map { (key, group) -> groupStat(key, group) }
            .sortedByDescending { it.totalTokens }

    fun groupByModel(
        rows: List<TokenStatEntity>,
        /** 模型名称为空时的分组回退名；默认中文，Compose 侧注入本地化字符串。 */
        unknownModelLabel: String = "(未知模型)"
    ): List<GroupStat> =
        rows.groupBy { it.model.ifBlank { unknownModelLabel } }
            .map { (key, group) -> groupStat(key, group) }
            .sortedByDescending { it.totalTokens }

    private fun groupStat(key: String, group: List<TokenStatEntity>): GroupStat = GroupStat(
        key = key,
        calls = group.size,
        promptTokens = group.sumOf { it.promptTokens.toLong() },
        completionTokens = group.sumOf { it.completionTokens.toLong() },
        retries = group.sumOf { it.retries },
        okCount = group.count { it.ok },
        cachedTokens = group.sumOf { it.cachedTokens.toLong() },
        cacheCreationTokens = group.sumOf { it.cacheCreationTokens.toLong() }
    )

    /** 690.1M / 12.3k / 456 这种压缩格式。 */
    fun formatTokens(value: Long): String = when {
        value >= 1_000_000 -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
        value >= 1_000 -> String.format(Locale.US, "%.1fk", value / 1_000.0)
        else -> value.toString()
    }

    fun formatRate(rate: Float?): String =
        if (rate == null) "—" else String.format(Locale.US, "%.1f%%", rate * 100)

    /**
     * 按每 1M token 的单价估算费用（USD）；两个单价都为 0 视为未配置，返回 null。
     * 缓存 token 已含在 [promptTokens] 里，不单独计价。
     */
    fun estimateCost(
        promptTokens: Long,
        completionTokens: Long,
        inputPricePerM: Double,
        outputPricePerM: Double
    ): Double? {
        if (!inputPricePerM.isFinite() || !outputPricePerM.isFinite() ||
            inputPricePerM < 0.0 || outputPricePerM < 0.0 ||
            (inputPricePerM == 0.0 && outputPricePerM == 0.0)
        ) return null
        return promptTokens.coerceAtLeast(0L) / 1_000_000.0 * inputPricePerM +
            completionTokens.coerceAtLeast(0L) / 1_000_000.0 * outputPricePerM
    }

    /** 14.6 → "$14.60"（两位小数，Locale.US）。 */
    fun formatCost(cost: Double): String =
        if (cost > 0.0 && cost < 0.01) String.format(Locale.US, "\$%.4f", cost)
        else String.format(Locale.US, "\$%.2f", cost)

    /** 导出 CSV（当前时间范围明细），字段含缓存读取/建缓存/热冷轮/重试/成败。 */
    fun formatCsv(rows: List<TokenStatEntity>): String {
        fun esc(s: String): String {
            val safe = if (s.isNotEmpty() && s[0] in charArrayOf('=', '+', '-', '@', '\t', '\r')) "'$s" else s
            return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
                "\"" + safe.replace("\"", "\"\"") + "\""
            } else safe
        }
        val fmt = CSV_TIME_FORMATTER
        val zone = java.time.ZoneId.systemDefault()
        val sb = StringBuilder()
        sb.appendLine("timestamp,provider,model,prompt_tokens,completion_tokens,cached_tokens,cache_creation_tokens,warm_round,retries,ok")
        rows.forEach { r ->
            sb.appendLine(
                listOf(
                    java.time.Instant.ofEpochMilli(r.createdAt).atZone(zone).format(fmt),
                    esc(r.providerName.ifBlank { r.providerId }),
                    esc(r.model),
                    r.promptTokens.toString(),
                    r.completionTokens.toString(),
                    r.cachedTokens.toString(),
                    r.cacheCreationTokens.toString(),
                    if (r.isWarmRound) "1" else "0",
                    r.retries.toString(),
                    if (r.ok) "1" else "0"
                ).joinToString(",")
            )
        }
        return sb.toString()
    }

    /** Token 统计列表的分页大小：唯一来源，UI 与 ViewModel 都引用它。 */
    const val PAGE_SIZE = 20

    /** 「全部」趋势图最多画多少个日桶：防止极早的旧数据画出上千个空桶。 */
    const val MAX_BUCKETS = 180

    /** 分页页数：0 条时算 1 页（这样空态也能显示「第 1 / 1 页」）。 */
    fun pageCount(total: Int, pageSize: Int): Int =
        if (total <= 0) 1 else (total + pageSize - 1) / pageSize

    /**
     * 把请求的页号收敛到合法区间。删记录后总条数变少，原页号可能越界
     * （例如共 21 条停在第 2 页，删完剩 20 条就只剩 1 页）。
     */
    fun clampPage(index: Int, total: Int, pageSize: Int): Int =
        index.coerceIn(0, pageCount(total, pageSize) - 1)


    // -------------------------------------------------------------------------
    // 已删除记录的历史累计（存档）
    //
    // 删除记录只清列表、不清汇总：删除前先把这些行的贡献累加进 token_stats_archive，
    // 之后汇总/趋势/分组 = 实时行 + 存档行。纯函数化是为了让累加、合并、读取都能单测。
    // -------------------------------------------------------------------------

    /**
     * 把待删除的 [rows] 换算成存档贡献行，五个键位：
     * day / hour / provider / model 四种维度各一条（同一时间桶内多条记录会产出多行同键贡献，
     * 由 [mergeArchive] 合并）。day 维度完整划分每条记录，汇总与「按天」趋势都从它取数；
     * provider/model 维度按本地日分桶，读取时按范围过滤，避免删掉的记录串到别的时间范围。
     */
    fun accumulateArchive(
        rows: List<TokenStatEntity>,
        zone: TimeZone = TimeZone.getDefault()
    ): List<TokenStatArchiveEntity> {
        if (rows.isEmpty()) return emptyList()
        val out = ArrayList<TokenStatArchiveEntity>(rows.size * 4)
        rows.forEach { row ->
            val day = dayStart(row.createdAt, zone).toString()
            fun add(dimension: String, timeBucket: String, groupKey: String) {
                out += TokenStatArchiveEntity(
                    dimension = dimension,
                    timeBucket = timeBucket,
                    groupKey = groupKey,
                    promptTokens = row.promptTokens.toLong(),
                    completionTokens = row.completionTokens.toLong(),
                    cachedTokens = row.cachedTokens.toLong(),
                    calls = 1,
                    retries = row.retries,
                    okCount = if (row.ok) 1 else 0,
                    cacheCreationTokens = row.cacheCreationTokens.toLong(),
                    warmPromptTokens = if (row.isWarmRound) row.promptTokens.toLong() else 0L,
                    warmCachedTokens = if (row.isWarmRound) row.cachedTokens.toLong() else 0L,
                    coldPromptTokens = if (!row.isWarmRound) row.promptTokens.toLong() else 0L,
                    coldCachedTokens = if (!row.isWarmRound) row.cachedTokens.toLong() else 0L
                )
            }
            add(TokenStatArchiveEntity.DIM_DAY, day, "")
            add(TokenStatArchiveEntity.DIM_HOUR, hourStart(row.createdAt, zone).toString(), "")
            // 分组键与实时分组同源：供应商显示名为空时回退 id；模型名允许为空，读取时再本地化
            add(TokenStatArchiveEntity.DIM_PROVIDER, day, providerKey(row))
            add(TokenStatArchiveEntity.DIM_MODEL, day, row.model)
        }
        return out
    }

    /**
     * 分组删除专用：只留 day / hour 维度的贡献，丢掉 provider / model 维度。
     * 分组删除要让该分组从分组列表里消失，但顶部汇总与趋势图不扣被删的数，
     * 所以被删记录只进「总量」存档，不进分组存档。
     */
    fun totalsOnly(contributions: List<TokenStatArchiveEntity>): List<TokenStatArchiveEntity> =
        contributions.filter {
            it.dimension == TokenStatArchiveEntity.DIM_DAY || it.dimension == TokenStatArchiveEntity.DIM_HOUR
        }

    /**
     * 把 [incoming] 累加进 [existing]，返回「受影响的合并行」——只含 [incoming] 中出现过的
     * (dimension, timeBucket, groupKey)，调用方可直接 upsert 这些行；未涉及的既有行原样留在
     * 库里，不必重写。[incoming] 内部同键的多行也会先合并，避免 upsert 互相覆盖丢数据。
     */
    fun mergeArchive(
        existing: List<TokenStatArchiveEntity>,
        incoming: List<TokenStatArchiveEntity>
    ): List<TokenStatArchiveEntity> {
        if (incoming.isEmpty()) return emptyList()
        val touched = incoming.map { it.dimension to it.timeBucket to it.groupKey }.toSet()
        val base = existing.filter { (it.dimension to it.timeBucket to it.groupKey) in touched }
        return (base + incoming)
            .groupBy { it.dimension to it.timeBucket to it.groupKey }
            .map { (_, group) -> group.reduce { acc, row -> acc + row } }
    }

    /**
     * [since] 以来的存档汇总（[since] 由 [rangeStart] 算，ALL 取 0 = 全量）。
     * 失败数 = 次数 - 成功数，与实时 [summarize] 口径一致。
     */
    fun summarizeArchived(archive: List<TokenStatArchiveEntity>): StatsSummary {
        // 只认 day 维度：每条被删记录在 day/hour/provider/model 各有一份贡献，全加会重复计数
        val days = archive.filter { it.dimension == TokenStatArchiveEntity.DIM_DAY }
        val calls = days.sumOf { it.calls }
        val ok = days.sumOf { it.okCount }
        return StatsSummary(
            promptTokens = days.sumOf { it.promptTokens },
            completionTokens = days.sumOf { it.completionTokens },
            cachedTokens = days.sumOf { it.cachedTokens },
            requests = calls,
            retries = days.sumOf { it.retries },
            okCount = ok,
            failedCount = (calls - ok).coerceAtLeast(0),
            cacheCreationTokens = days.sumOf { it.cacheCreationTokens },
            warmPromptTokens = days.sumOf { it.warmPromptTokens },
            warmCachedTokens = days.sumOf { it.warmCachedTokens },
            coldPromptTokens = days.sumOf { it.coldPromptTokens },
            coldCachedTokens = days.sumOf { it.coldCachedTokens }
        )
    }

    /** 汇总相加：实时汇总 + 存档汇总。 */
    fun mergeSummary(live: StatsSummary, archived: StatsSummary): StatsSummary = StatsSummary(
        promptTokens = live.promptTokens + archived.promptTokens,
        completionTokens = live.completionTokens + archived.completionTokens,
        cachedTokens = live.cachedTokens + archived.cachedTokens,
        requests = live.requests + archived.requests,
        retries = live.retries + archived.retries,
        okCount = live.okCount + archived.okCount,
        failedCount = live.failedCount + archived.failedCount,
        cacheCreationTokens = live.cacheCreationTokens + archived.cacheCreationTokens,
        warmPromptTokens = live.warmPromptTokens + archived.warmPromptTokens,
        warmCachedTokens = live.warmCachedTokens + archived.warmCachedTokens,
        coldPromptTokens = live.coldPromptTokens + archived.coldPromptTokens,
        coldCachedTokens = live.coldCachedTokens + archived.coldCachedTokens
    )

    /**
     * 趋势 = 实时行 + 存档行（今天看 hour 维度，其余看 day 维度）。
     * 存档桶起点与 [bucketStarts] 完全对齐，所以删过的记录仍落在原来的桶上，曲线不回退。
     */
    fun seriesWithArchive(
        rows: List<TokenStatEntity>,
        archive: List<TokenStatArchiveEntity>,
        range: StatsRange,
        now: Long,
        zone: TimeZone = TimeZone.getDefault(),
        hourLabel: (Int) -> String = { hour -> "${hour}时" }
    ): List<SeriesPoint> {
        val hourly = range == StatsRange.TODAY
        val dimension = if (hourly) {
            TokenStatArchiveEntity.DIM_HOUR
        } else {
            TokenStatArchiveEntity.DIM_DAY
        }
        // ALL 的时间轴要同时看实时行与存档行：实时记录都归档后 rows 为空，
        // 只按 rows 取最早时间会让时间轴退回 30 天
        val earliest = if (range == StatsRange.ALL) {
            // timeBucket 是毫秒数的字符串（本地日/小时起点），需要转回 Long
            (rows.map { it.createdAt } + archive.mapNotNull { it.timeBucket.toLongOrNull() }).minOrNull()
        } else {
            rows.minOfOrNull { it.createdAt }
        }
        val starts = bucketStarts(range, now, zone, earliest)
        val buckets = starts.size
        val prompt = LongArray(buckets)
        val completion = LongArray(buckets)
        val cached = LongArray(buckets)

        // 实时行：与 series() 同口径，按 DST 感知的桶起点二分定位，并过滤超出窗口上界 [endExclusive) 的记录
        val start = starts.firstOrNull() ?: 0L
        val endExclusive = if (starts.isEmpty()) {
            0L
        } else if (hourly) {
            starts.last() + HOUR_MS
        } else {
            shiftDays(starts.last(), 1, zone)
        }
        rows.forEach { row ->
            if (row.createdAt < start || row.createdAt >= endExclusive) return@forEach
            val rawIdx = starts.binarySearch(row.createdAt)
            val index = if (rawIdx >= 0) rawIdx else -rawIdx - 2
            if (index in 0 until buckets) {
                prompt[index] += row.promptTokens
                completion[index] += row.completionTokens
                cached[index] += row.cachedTokens
            }
        }

        // 存档行：bucket 毫秒数在升序的桶起点里二分定位
        archive.forEach { row ->
            if (row.dimension != dimension) return@forEach
            val key = row.timeBucket.toLongOrNull() ?: return@forEach
            val index = starts.binarySearch(key)
            if (index < 0) return@forEach
            prompt[index] += row.promptTokens
            completion[index] += row.completionTokens
            cached[index] += row.cachedTokens
        }

        return labeledSeries(starts, prompt, completion, cached, hourly, zone, hourLabel)
    }

    /** 分组统计相加：同键合并后仍按总 token 降序，与实时分组排序一致。 */
    fun mergeGroups(live: List<GroupStat>, archived: List<GroupStat>): List<GroupStat> =
        (live + archived)
            .groupBy { it.key }
            .map { (key, group) ->
                group.reduce { acc, stat ->
                    GroupStat(
                        key = key,
                        calls = acc.calls + stat.calls,
                        promptTokens = acc.promptTokens + stat.promptTokens,
                        completionTokens = acc.completionTokens + stat.completionTokens,
                        retries = acc.retries + stat.retries,
                        okCount = acc.okCount + stat.okCount,
                        cachedTokens = acc.cachedTokens + stat.cachedTokens,
                        cacheCreationTokens = acc.cacheCreationTokens + stat.cacheCreationTokens
                    )
                }
            }
            .sortedByDescending { it.totalTokens }

    /** 按供应商分组 = 实时行 + 存档行。 */
    fun groupByProviderWithArchive(
        rows: List<TokenStatEntity>,
        archive: List<TokenStatArchiveEntity>
    ): List<GroupStat> = mergeGroups(
        groupByProvider(rows),
        archive.filter { it.dimension == TokenStatArchiveEntity.DIM_PROVIDER }
            .map { it.toGroupStat() }
    )

    /** 按模型分组 = 实时行 + 存档行；空模型名的存档键用 [unknownModelLabel] 显示。 */
    fun groupByModelWithArchive(
        rows: List<TokenStatEntity>,
        archive: List<TokenStatArchiveEntity>,
        unknownModelLabel: String = "(未知模型)"
    ): List<GroupStat> = mergeGroups(
        groupByModel(rows, unknownModelLabel),
        archive.filter { it.dimension == TokenStatArchiveEntity.DIM_MODEL }
            .map { it.toGroupStat(label = it.groupKey.ifBlank { unknownModelLabel }) }
    )

    /** 存档行 → 分组统计（key 即分组名）。 */
    fun TokenStatArchiveEntity.toGroupStat(label: String = groupKey): GroupStat = GroupStat(
        key = label,
        calls = calls,
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        retries = retries,
        okCount = okCount,
        cachedTokens = cachedTokens,
        cacheCreationTokens = cacheCreationTokens
    )
}
