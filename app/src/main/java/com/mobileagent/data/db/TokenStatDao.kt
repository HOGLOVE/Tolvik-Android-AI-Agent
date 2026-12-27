package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.mobileagent.model.TokenStatArchiveEntity
import com.mobileagent.model.TokenStatEntity
import androidx.room.OnConflictStrategy


    @Dao
interface TokenStatDao {

    /** 区间内的统计行（新→旧）；聚合放在纯函数里做，便于单测。 */
    @Query("SELECT * FROM token_stats WHERE createdAt >= :since ORDER BY createdAt DESC, id DESC")
    suspend fun since(since: Long): List<TokenStatEntity>

    /** 全表（备份导出用；统计行可能很多，只在备份路径调用）。 */
    @Query("SELECT * FROM token_stats ORDER BY createdAt DESC, id DESC")
    suspend fun all(): List<TokenStatEntity>

    /** 早于 [before] 的行（自动保留策略用，见 TokenStatsRetention）。 */
    @Query("SELECT * FROM token_stats WHERE createdAt < :before ORDER BY createdAt ASC")
    suspend fun before(before: Long): List<TokenStatEntity>

    /** 删除早于 [before] 的行；调用方必须先把它们归档，否则汇总会凭空缩水。 */
    @Query("DELETE FROM token_stats WHERE createdAt < :before")
    suspend fun deleteBefore(before: Long): Int

    /** 同毫秒写入时靠 id 兜底排序，否则翻页会重复/漏行。 */
    @Query("SELECT * FROM token_stats ORDER BY createdAt DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun page(limit: Int, offset: Int): List<TokenStatEntity>

    /** 批量回写（备份恢复用）：逐条 insert 在万级行时会把恢复拖到几十秒。 */
    @Insert
    suspend fun insertAll(items: List<TokenStatEntity>)

    @Query("SELECT COUNT(*) FROM token_stats")
    suspend fun count(): Int

    /** 删除单条调用记录；删完要重算聚合并回填当前页，见 [com.mobileagent.ui.settings.SettingsViewModel.deleteStat]。 */
    @Query("DELETE FROM token_stats WHERE id = :id")
    suspend fun deleteById(id: Long): Int

    /**
     * 删除 [since] 以来的全部调用记录（含 [since] 那一毫秒），返回删除行数。
     * [since] 由 [com.mobileagent.data.stats.TokenStats.rangeDeleteSince] 算，且 delete 与
     * 随后的 re-fetch 必须复用同一个值，否则边界上新写入的记录会出现「删了却还显示」的偏差。
     * 配合 [com.mobileagent.ui.settings.SettingsViewModel.deleteStatsInRange] 使用。
     */
    @Query("DELETE FROM token_stats WHERE createdAt >= :since")
    suspend fun deleteSince(since: Long): Int

    /**
     * 删除 [since] 以来某个模型的调用记录，返回删除行数。
     *
     * [model] 必须与 [com.mobileagent.data.stats.TokenStats.groupByModel] 用的键一致
     * （空模型名在分组侧显示为「未知模型」，但库里存的是空串，删除时要传空串）。
     *
     * 时间下界是必须的：界面上的分组行只统计**当前时间范围内**的行（读侧是
     * `createdAt >= since`），若这里不加同样的下界就会把该模型更早的记录一起删掉，
     * 而那些行既没进存档也不会被重取 —— 切到「全部」时发现旧记录凭空少了。见
     * [com.mobileagent.ui.settings.TokenStatsController.deleteModelGroup]。
     */
    @Query("DELETE FROM token_stats WHERE model = :model AND createdAt >= :since")
    suspend fun deleteByModel(model: String, since: Long): Int

    /**
     * 删除 [since] 以来某个供应商分组的调用记录，返回删除行数。
     *
     * 供应商分组键是 `providerName.ifBlank { providerId }`（见
     * [com.mobileagent.data.stats.TokenStats.providerKey]），所以这里按**两个字段分别匹配**：
     * 该分组既可能是「providerName 非空且等于 key」，也可能是「providerName 为空且 providerId 等于 key」。
     * 只按其中一个字段删会漏掉另一半，界面上表现为「删了但分组还在」。
     *
     * 时间下界同 [deleteByModel]：必须与界面上这一行所覆盖的记录范围一致，
     * 否则会把范围外同分组的旧记录一起删掉（不进存档 → 汇总凭空变少）。
     */
    @Query(
        "DELETE FROM token_stats WHERE ((providerName = :key AND providerName != '') " +
            "OR (providerName = '' AND providerId = :key)) AND createdAt >= :since"
    )
    suspend fun deleteByProviderKey(key: String, since: Long): Int

    @Insert
    suspend fun insert(stat: TokenStatEntity): Long

    @Query("DELETE FROM token_stats")
    suspend fun clear()
}

/**
 * 已删除调用记录的历史累计存档（见 [com.mobileagent.model.TokenStatArchiveEntity]）。
 *
 * 删除记录前先把贡献累加进来，删除后汇总/趋势/分组才有历史可算。
 * upsert 用 REPLACE：调用方先用
 * [com.mobileagent.data.stats.TokenStats.mergeArchive] 在内存里把旧值与新贡献相加，
 * 再整行写回，避免 INSERT 撞 (dimension, bucket) 主键。
 */
@Dao
interface TokenStatArchiveDao {

    /**
     * [since] 以来的存档行（含等于），按时间倒序。
     * 范围过滤在这里做：调用方传当前范围的 [com.mobileagent.data.stats.TokenStats.rangeStart]，
     * 与记录查询同源，删掉的记录只会留在它原本所属的范围内。
     */
    @Query("SELECT * FROM token_stats_archive WHERE CAST(timeBucket AS INTEGER) >= :since ORDER BY CAST(timeBucket AS INTEGER) DESC")
    suspend fun since(since: Long): List<TokenStatArchiveEntity>

    @Query("SELECT * FROM token_stats_archive")
    suspend fun all(): List<TokenStatArchiveEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rows: List<TokenStatArchiveEntity>)

    /**
     * 删除某个分组（provider / model 维度）在 [since] 以来的存档行（含等于）。
     * 分组存档按本地日起点分桶，与 [com.mobileagent.data.stats.TokenStats.rangeStart] 同源，
     * 所以按当前范围的 since 删不会多删或少删。day/hour 维度 groupKey 为空串，不受影响。
     */
    @Query("DELETE FROM token_stats_archive WHERE dimension = :dimension AND groupKey = :groupKey AND CAST(timeBucket AS INTEGER) >= :since")
    suspend fun deleteGroup(dimension: String, groupKey: String, since: Long): Int

    @Query("DELETE FROM token_stats_archive")
    suspend fun clear(): Int
}
