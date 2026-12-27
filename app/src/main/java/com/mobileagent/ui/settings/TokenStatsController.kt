package com.mobileagent.ui.settings

import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.data.stats.GroupStat
import com.mobileagent.data.stats.SeriesPoint
import com.mobileagent.data.stats.StatsRange
import com.mobileagent.data.stats.StatsSummary
import com.mobileagent.data.stats.TokenStats
import com.mobileagent.model.TokenStatArchiveEntity
import com.mobileagent.model.TokenStatEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Token 统计页的状态：聚合结果由纯函数从 [rows] 与 [archive] 推导。 */
data class TokenStatsUi(
    val range: StatsRange = StatsRange.WEEK,
    val now: Long = 0L,
    val rows: List<TokenStatEntity> = emptyList(),
    /** 已删除调用记录的历史累计（删除只清列表、不清汇总）。 */
    val archive: List<TokenStatArchiveEntity> = emptyList(),
    val records: List<TokenStatEntity> = emptyList(),
    val totalRecords: Int = 0,
    val pageIndex: Int = 0,
    val inputPricePerM: Double = 0.0,
    val outputPricePerM: Double = 0.0,
    /** 小时轴标签格式化（由 ViewModel 按当前语言提供）；null 时用纯函数默认中文格式。 */
    private val hourLabel: ((Int) -> String)? = null,
    /** 模型名称为空时的分组回退名（由 ViewModel 按当前语言提供）；null 时用纯函数默认中文。 */
    private val unknownModelLabel: String? = null
) {
    private fun hourLabelOrDefault(): (Int) -> String = hourLabel ?: { hour -> "${hour}时" }
    /** 汇总 = 实时行 + 已删除记录的历史累计，删记录不会把总数打回去。 */
    val summary: StatsSummary by lazy {
        TokenStats.mergeSummary(TokenStats.summarize(rows), TokenStats.summarizeArchived(archive))
    }
    /** 小时轴标签按当前语言注入；缺省为中文「N时」（纯函数默认值，单测不受影响）。 */
    val series: List<SeriesPoint> by lazy {
        TokenStats.seriesWithArchive(rows, archive, range, now, hourLabel = hourLabelOrDefault())
    }
    val providers: List<GroupStat> by lazy { TokenStats.groupByProviderWithArchive(rows, archive) }
    /** 空模型名的回退名同样按当前语言注入。 */
    val models: List<GroupStat> by lazy {
        TokenStats.groupByModelWithArchive(rows, archive, unknownModelLabel ?: "(未知模型)")
    }

    /** 两个单价都为 0 时为 null（未配置单价）。 */
    val estimatedCost: Double? by lazy {
        TokenStats.estimateCost(summary.promptTokens, summary.completionTokens, inputPricePerM, outputPricePerM)
    }

    /**
     * 删除记录后的状态：[rows] 换成删后重取到的行，[archive] 换成累加后的存档，
     * [records] 回填删后当前页，[totalRecords] 用删后的总数，页号先按新总数收敛
     * （全删空时归 0）。range / 单价等其余字段原样保留。
     * 抽成纯函数是为了让删除后的空态、页号收敛、汇总不回退可单测。
     */
    fun afterRangeDeletion(
        rows: List<TokenStatEntity>,
        archive: List<TokenStatArchiveEntity>,
        totalRecords: Int,
        records: List<TokenStatEntity>
    ): TokenStatsUi = copy(
        rows = rows,
        archive = archive,
        totalRecords = totalRecords,
        records = records,
        pageIndex = TokenStats.clampPage(pageIndex, totalRecords, TokenStats.PAGE_SIZE)
    )
}

/**
 * Token 统计的读写（加载 / 翻页 / 删除 / 清空）。
 *
 * 从 [SettingsViewModel] 按域拆出（原文件 1154 行）。这里只有统计这一块状态与 DAO 访问，
 * 对外暴露的 [ui] 由 ViewModel 原样转发，界面侧调用点未变。
 */
internal class TokenStatsController(
    private val locator: ServiceLocator,
    private val scope: CoroutineScope,
    private val str: (Int, Array<out Any?>) -> String
) {
    private val statsMutationMutex = Mutex()
    private val _ui = MutableStateFlow(TokenStatsUi())
    val ui: StateFlow<TokenStatsUi> = _ui.asStateFlow()

    /** 单价改动后同步刷新镜像：否则费用卡片要等到切范围/重进页面才更新。 */
    fun mirrorPrices(inputPricePerM: Double, outputPricePerM: Double) {
        _ui.update {
            it.copy(
                inputPricePerM = inputPricePerM,
                outputPricePerM = outputPricePerM
            )
        }
    }

    fun mirrorInputPrice(inputPricePerM: Double) {
        _ui.update { it.copy(inputPricePerM = inputPricePerM) }
    }

    fun mirrorOutputPrice(outputPricePerM: Double) {
        _ui.update { it.copy(outputPricePerM = outputPricePerM) }
    }

    /** 加载指定范围的统计与第一页记录。 */
    private var loadStatsJob: Job? = null

    fun loadStats(range: StatsRange) {
        loadStatsJob?.cancel()
        loadStatsJob = scope.launch {
            statsMutationMutex.withLock {
                val rows = statsCatching {
                    locator.tokenStatDao.since(TokenStats.rangeStart(range, System.currentTimeMillis()))
                }.getOrDefault(emptyList())
                val archive = readArchive(range)
                val cur = _ui.value
                _ui.value = TokenStatsUi(
                    range = range,
                    now = System.currentTimeMillis(),
                    rows = rows,
                    archive = archive,
                    inputPricePerM = cur.inputPricePerM,
                    outputPricePerM = cur.outputPricePerM,
                    hourLabel = { hour -> str(R.string.stats_axis_hour, arrayOf(hour)) },
                    unknownModelLabel = str(R.string.stats_group_unknown_model, emptyArray())
                )
                loadPage(0)
            }
        }
    }

    fun statsPage(index: Int) {
        scope.launch {
            statsMutationMutex.withLock {
                loadPage(index)
            }
        }
    }

    /**
     * 删除单条调用记录。先把这条记录累加进历史累计存档（汇总/趋势/分组不回退），
     * 再删行并按当前范围重取 rows、回填当前页。页号越界由 [loadPage] 收敛。
     */
    fun deleteStat(id: Long) {
        scope.launch {
            statsMutationMutex.withLock {
                val range = _ui.value.range
                // 同一事务内查+归档+删除，配合互斥锁避免并发删除导致同一行被重复累加进存档。
                statsCatching {
                    locator.transactionRunner.run {
                        val row = locator.tokenStatDao.since(0L).firstOrNull { it.id == id }
                        if (row != null) archiveStatsInTx(listOf(row))
                        locator.tokenStatDao.deleteById(id)
                    }
                }
                val rows = statsCatching {
                    locator.tokenStatDao.since(TokenStats.rangeStart(range, System.currentTimeMillis()))
                }.getOrDefault(emptyList())
                val archive = readArchive(range)
                _ui.update { it.copy(rows = rows, archive = archive) }
                loadPage(_ui.value.pageIndex)
            }
        }
    }

    /**
     * 删除当前时间范围内的全部调用记录：先把范围内这些行累加进历史累计存档，再删。
     *
     * [since] 只算一次：delete 与随后的 re-fetch 复用同一个值。若各算一次
     * System.currentTimeMillis()，边界上刚落库的记录可能被删掉却还显示在列表里
     * （或反过来被 re-fetch 带回来）。range == [StatsRange.ALL] 时 since 为 0，
     * 等价于删整表。删完记录列表走空态，汇总/趋势/分组由存档接住，页号由
     * [TokenStatsUi.afterRangeDeletion] 收敛。其他范围、会话与设置不受影响。
     */
    fun deleteStatsInRange() {
        scope.launch {
            statsMutationMutex.withLock {
                val range = _ui.value.range
                val since = TokenStats.rangeDeleteSince(range, System.currentTimeMillis())
                statsCatching {
                    locator.transactionRunner.run {
                        val doomed = locator.tokenStatDao.since(since)
                        archiveStatsInTx(doomed)
                        locator.tokenStatDao.deleteSince(since)
                    }
                }
                val rows = statsCatching { locator.tokenStatDao.since(since) }.getOrDefault(emptyList())
                val archive = readArchive(range)
                _ui.update { it.copy(rows = rows, archive = archive) }
                loadPage(_ui.value.pageIndex)
            }
        }
    }

    /**
     * 清空全部调用记录（顶栏垃圾桶）：先把整表累加进历史累计存档，再清。
     * 记录列表归空，汇总/趋势/分组保留历史累计，页号归 0。
     */
    fun clearStats() {
        scope.launch {
            statsMutationMutex.withLock {
                val range = _ui.value.range
                statsCatching {
                    locator.transactionRunner.run {
                        val all = locator.tokenStatDao.since(0L)
                        archiveStatsInTx(all)
                        locator.tokenStatDao.clear()
                    }
                }
                val archive = readArchive(range)
                // 同步清空 rows，避免刚才归档进 archive 的行与旧 rows 双重累加造成汇总翻倍。
                _ui.update {
                    it.copy(
                        rows = emptyList(),
                        archive = archive,
                        records = emptyList(),
                        totalRecords = 0,
                        pageIndex = 0
                    )
                }
                loadPage(0)
            }
        }
    }

    /** 彻底清零：同时清空调用记录与历史累计存档，所有汇总/趋势/分组归零。 */
    fun clearAllIncludingArchive() {
        scope.launch {
            statsMutationMutex.withLock {
                statsCatching {
                    locator.transactionRunner.run {
                        locator.tokenStatDao.clear()
                        locator.tokenStatArchiveDao.clear()
                    }
                }
                _ui.update {
                    it.copy(
                        rows = emptyList(),
                        archive = emptyList(),
                        records = emptyList(),
                        totalRecords = 0,
                        pageIndex = 0
                    )
                }
            }
        }
    }

    /** 导出当前时间范围的调用明细 CSV。 */
    fun exportCsv(): String = TokenStats.formatCsv(_ui.value.rows)

    /**
     * 按供应商分组删除：同时删掉该分组在**当前范围内**的调用记录与分组存档行，
     * 让它从分组列表里消失；顶部汇总与趋势图不扣被删的数（被删记录只进 day/hour 存档）。
     *
     * 存档范围用当前 range 的 since：分组存档按本地日起点分桶，与 [TokenStats.rangeStart] 同源，
     * 不会多删或少删。[key] 必须来自 [TokenStats.providerKey]（分组行显示的就是它），见 DAO 注释。
     */
    fun deleteProviderGroup(key: String) {
        scope.launch {
            deleteGroup(TokenStatArchiveEntity.DIM_PROVIDER, key) { since ->
                locator.tokenStatDao.deleteByProviderKey(key, since)
            }
        }
    }

    /**
     * 按模型分组删除，口径同 [deleteProviderGroup]。
     *
     * [key] 是分组行显示的名字（空模型名已被替换成「未知模型」这类本地化标签），
     * 所以这里反向映射回库里的原始值：等于未知标签 → 空串，否则原样。
     */
    fun deleteModelGroup(key: String) {
        scope.launch {
            val unknownLabel = str(R.string.stats_group_unknown_model, emptyArray())
            val rawModel = if (key == unknownLabel) "" else key
            deleteGroup(TokenStatArchiveEntity.DIM_MODEL, rawModel) { since ->
                locator.tokenStatDao.deleteByModel(rawModel, since)
            }
        }
    }

    /**
     * 分组删除的公共流程（不走 [archiveStats]）：
     * 1. 被删记录只累加进 day/hour 存档（[TokenStats.totalsOnly]），顶部汇总与趋势图不扣；
     * 2. 删掉该分组在 [since] 以来的分组存档行，分组列表里不再残留；
     * 3. 删调用记录，再重取存档与 rows、回填当前页。
     * 待存档行与删除条件同源（[TokenStats.archiveCandidates]），避免汇总虚高或回退。
     */
    private suspend fun deleteGroup(
        dimension: String,
        groupKey: String,
        deleteRows: suspend (since: Long) -> Int
    ) {
        statsMutationMutex.withLock {
            val activeRange = _ui.value.range
            val since = TokenStats.rangeStart(activeRange, System.currentTimeMillis())
            statsCatching {
                locator.transactionRunner.run {
                    val doomed = TokenStats.archiveCandidates(
                        locator.tokenStatDao.since(since),
                        since,
                        dimension,
                        groupKey
                    )
                    val incoming = TokenStats.totalsOnly(TokenStats.accumulateArchive(doomed))
                    val archiveDao = locator.tokenStatArchiveDao
                    if (incoming.isNotEmpty()) {
                        archiveDao.upsert(TokenStats.mergeArchive(archiveDao.all(), incoming))
                    }
                    archiveDao.deleteGroup(dimension, groupKey, since)
                    deleteRows(since)
                }
            }
            val updatedArchive = readArchive(activeRange)
            _ui.update { it.copy(archive = updatedArchive) }
            refreshAfterGroupDelete(activeRange)
        }
    }

    /** 分组删除后重取 rows 并回填当前页（页号越界由 [loadPage] 收敛）。 */
    private suspend fun refreshAfterGroupDelete(range: StatsRange) {
        val rows = statsCatching {
            locator.tokenStatDao.since(TokenStats.rangeStart(range, System.currentTimeMillis()))
        }.getOrDefault(emptyList())
        _ui.update { it.copy(rows = rows) }
        loadPage(_ui.value.pageIndex)
    }

    private suspend fun readArchive(range: StatsRange): List<TokenStatArchiveEntity> =
        statsCatching {
            locator.tokenStatArchiveDao.since(TokenStats.rangeStart(range, System.currentTimeMillis()))
        }.getOrDefault(emptyList())

    /**
     * 把 [rows] 的贡献累加进历史累计存档，再按当前范围写回 UI。
     * 删除记录（单条/范围/清空）都走这里：记录列表被清掉，汇总/趋势/分组仍保留历史。
     */
    private suspend fun archiveStatsInTx(rows: List<TokenStatEntity>) {
        val incoming = TokenStats.accumulateArchive(rows)
        if (incoming.isNotEmpty()) {
            val dao = locator.tokenStatArchiveDao
            dao.upsert(TokenStats.mergeArchive(dao.all(), incoming))
        }
    }

    private suspend fun loadPage(index: Int) {
        // 与当前时间范围保持一致：直接使用已按 rangeStart 过滤的 rows 分页，避免混出范围外记录。
        val rangeRows = _ui.value.rows
        val total = rangeRows.size
        val clamped = TokenStats.clampPage(index, total, TokenStats.PAGE_SIZE)
        val from = (clamped * TokenStats.PAGE_SIZE).coerceAtMost(total)
        val to = (from + TokenStats.PAGE_SIZE).coerceAtMost(total)
        val records = rangeRows.subList(from, to)
        _ui.update { current ->
            current.afterRangeDeletion(
                rows = rangeRows,
                archive = current.archive,
                totalRecords = total,
                records = records
            ).copy(pageIndex = clamped)
        }
    }
}

/**
 * Token 统计读写专用：与 runCatching 相同，但遇到协程取消（CancellationException）会重新抛出，
 * 不把取消当成普通失败吞掉。
 */
internal inline fun <T> statsCatching(block: () -> T): Result<T> =
    runCatching(block).onFailure { if (it is CancellationException) throw it }
