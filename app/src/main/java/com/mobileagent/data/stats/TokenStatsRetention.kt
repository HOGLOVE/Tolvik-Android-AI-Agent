package com.mobileagent.data.stats

import com.mobileagent.data.db.TokenStatArchiveDao
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.data.repo.TransactionRunner
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException

/**
 * 统计明细的自动保留策略（1.23.42）。
 *
 * 背景：`token_stats` 每次模型调用一行，永不收敛；删除入口只有用户手动操作与备份导出时的
 * 90 天截断。量级不大（每天几十行），但长期使用会累积到几千上万行，拖慢统计页首屏。
 *
 * 策略：启动时把 **180 天前**的明细行归档（day/hour 维度累加进 `token_stats_archive`）
 * 后删除。汇总、趋势、按天分组都不丢——归档行参与这些视图，只是「逐条记录」列表里看不到了。
 *
 * 失败安全：归档失败就**不删除**（宁可留着，也不能让汇总凭空缩水）。整个过程静默，
 * 不阻塞启动，也不向用户弹任何提示——这是后台维护，不是用户操作。
 *
 * 依赖：只收两个 DAO，不认 ServiceLocator（WP-2.2）——data 层不该反向依赖宿主组合根，
 * 也让本策略能在 JVM 测试里用 Fake DAO 直接跑。
 */
object TokenStatsRetention {

    /** 明细保留天数。改这里即可调整策略，归档数据本身永久保留。 */
    const val RETENTION_DAYS = 180L

    private const val DAY_MS = 24L * 60 * 60 * 1000

    suspend fun prune(
        tokenStatDao: TokenStatDao,
        tokenStatArchiveDao: TokenStatArchiveDao,
        now: Long = System.currentTimeMillis(),
        transactionRunner: TransactionRunner = TransactionRunner.Direct
    ): Int {
        val cutoff = now - RETENTION_DAYS * DAY_MS
        return try {
            val deleted = transactionRunner.run {
                val doomed = tokenStatDao.before(cutoff)
                if (doomed.isEmpty()) return@run 0

                val incoming = TokenStats.accumulateArchive(doomed)
                tokenStatArchiveDao.upsert(TokenStats.mergeArchive(tokenStatArchiveDao.all(), incoming))

                // 同一事务内归档与删除，防止进程异常中止导致下次启动重复累计。
                tokenStatDao.deleteBefore(cutoff)
            }
            if (deleted > 0) {
                AppLog.info("stats", "统计明细自动保留：归档并删除 $deleted 条（早于 $cutoff）")
            }
            deleted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.error("stats", "统计保留策略失败，本轮不删除任何行：${e.message ?: e::class.simpleName}")
            0
        }
    }
}
