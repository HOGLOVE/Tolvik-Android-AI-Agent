package com.mobileagent.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import com.mobileagent.model.DeviceScriptEntity
import com.mobileagent.model.FavoriteEntity
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.ScheduledRunEntity
import com.mobileagent.model.ScheduledTaskEntity
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.TodoEntity
import com.mobileagent.model.TokenStatArchiveEntity
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.model.TaskStateEntity

@Database(
    entities = [
        SessionEntity::class,
        MessageEntity::class,
        ToolCallEntity::class,
        PersonaEntity::class,
        MemoryEntity::class,
        ScheduledTaskEntity::class,
        ScheduledRunEntity::class,
        TokenStatEntity::class,
        TokenStatArchiveEntity::class,
        FavoriteEntity::class,
        TodoEntity::class,
        DeviceScriptEntity::class,
        TaskStateEntity::class
    ],
    version = 42,
    exportSchema = true
)
abstract class AgentDatabase : RoomDatabase() {

    abstract fun sessionDao(): SessionDao
    abstract fun messageDao(): MessageDao
    abstract fun toolCallDao(): ToolCallDao
    abstract fun personaDao(): PersonaDao
    abstract fun memoryDao(): MemoryDao

    abstract fun scheduledTaskDao(): ScheduledTaskDao

    abstract fun scheduledRunDao(): ScheduledRunDao

    abstract fun tokenStatDao(): TokenStatDao

    /** 已删除调用记录的历史累计存档（删除不清汇总，见 TokenStatArchiveEntity）。 */
    abstract fun tokenStatArchiveDao(): TokenStatArchiveDao

    abstract fun favoriteDao(): FavoriteDao

    abstract fun todoDao(): TodoDao

    abstract fun deviceScriptDao(): DeviceScriptDao

    abstract fun taskStateDao(): TaskStateDao

    companion object {
        @Volatile
        private var instance: AgentDatabase? = null

        /**
         * 版本对 (from, to)，与 [MIGRATIONS] 一一对应。反射读 Migration 的私有字段不可靠
         * （字段名随 Room 版本变化），所以在这里显式声明一份供单测比对。
         */
        internal val MIGRATION_PAIRS: List<Pair<Int, Int>> = (1..41).map { it to it + 1 }

        /**
         * 全部迁移，顺序即 [AgentDatabase] 的版本链。抽成具名列表是为了能单测
         * 「链上有没有缺口」——漏一个的话老库升级会在运行时直接 IllegalStateException。
         */
        internal val MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
            MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
            MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16,
            MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21,
            MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26,
            MIGRATION_26_27, MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30,
            MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34,
            MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37, MIGRATION_37_38,
            MIGRATION_38_39, MIGRATION_39_40, MIGRATION_40_41, MIGRATION_41_42
        )

        fun get(context: Context): AgentDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AgentDatabase::class.java,
                    "tolvik.db"
                ).addMigrations(*MIGRATIONS).build().also { instance = it }
            }
    }
}

/** 数据库当前版本，供迁移链完整性检查（[migrationChainGaps]）比对。 */
internal const val AGENT_DATABASE_VERSION = 42

/**
 * 迁移链缺口检测（纯函数，便于单测）：返回从 1 到 [targetVersion] 之间「没有对应迁移」的
 * 起点版本号。缺口的后果是运行时 `IllegalStateException: A migration from N to N+1 was required`，
 * 直接崩在升级路径上，所以必须在 CI 里挡住。
 *
 * [pairs] 是 (from, to) 列表，通常由 [AgentDatabase.Companion.MIGRATIONS] 映射得到。
 */
internal fun migrationChainGaps(pairs: List<Pair<Int, Int>>, targetVersion: Int): List<Int> {
    val reachable = pairs.toSet()
    return (1 until targetVersion).filter { (it to it + 1) !in reachable }
}

