package com.mobileagent.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** AgentDatabase 历史迁移（版本 1 -> 20），从 AgentDatabase.kt 原样拆出。 */
internal val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN model TEXT")
    }
}

internal val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS personas")
    }
}

internal val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN attachmentsJson TEXT")
    }
}

internal val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS scheduled_tasks (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "title TEXT NOT NULL, " +
                "type TEXT NOT NULL, " +
                "payload TEXT NOT NULL, " +
                "personaId INTEGER, " +
                "scheduleType TEXT NOT NULL, " +
                "hour INTEGER NOT NULL, " +
                "minute INTEGER NOT NULL, " +
                "intervalMinutes INTEGER NOT NULL, " +
                "enabled INTEGER NOT NULL, " +
                "lastRunAt INTEGER, " +
                "lastResult TEXT, " +
                "createdAt INTEGER NOT NULL, " +
                "updatedAt INTEGER NOT NULL)"
        )
    }
}

internal val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE personas ADD COLUMN subAgentModel TEXT")
        db.execSQL("ALTER TABLE personas ADD COLUMN subAgentToolsJson TEXT")
        db.execSQL("ALTER TABLE personas ADD COLUMN subAgentMaxRounds INTEGER")
    }
}

internal val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE memories ADD COLUMN personaId INTEGER")
    }
}

internal val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS memories (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "content TEXT NOT NULL, " +
                "category TEXT NOT NULL, " +
                "pinned INTEGER NOT NULL, " +
                "enabled INTEGER NOT NULL, " +
                "createdAt INTEGER NOT NULL, " +
                "updatedAt INTEGER NOT NULL)"
        )
    }
}

internal val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE personas ADD COLUMN avatarPath TEXT")
        db.execSQL("ALTER TABLE personas ADD COLUMN workspaceUri TEXT")
        db.execSQL("ALTER TABLE personas ADD COLUMN model TEXT")
        db.execSQL("ALTER TABLE personas ADD COLUMN temperature REAL")
        db.execSQL("ALTER TABLE personas ADD COLUMN streamEnabled INTEGER")
        db.execSQL("ALTER TABLE personas ADD COLUMN maxToolRounds INTEGER")
        db.execSQL("ALTER TABLE personas ADD COLUMN thinkingLevel TEXT")
        db.execSQL("ALTER TABLE personas ADD COLUMN enabledToolsJson TEXT")
    }
}

internal val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS personas (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "name TEXT NOT NULL, " +
                "systemPrompt TEXT NOT NULL, " +
                "createdAt INTEGER NOT NULL, " +
                "updatedAt INTEGER NOT NULL)"
        )
    }
}

internal val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `token_stats` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`createdAt` INTEGER NOT NULL, " +
                "`providerId` TEXT NOT NULL, " +
                "`providerName` TEXT NOT NULL, " +
                "`model` TEXT NOT NULL, " +
                "`promptTokens` INTEGER NOT NULL, " +
                "`completionTokens` INTEGER NOT NULL, " +
                "`cachedTokens` INTEGER NOT NULL, " +
                "`retries` INTEGER NOT NULL, " +
                "`ok` INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_token_stats_createdAt` ON `token_stats` (`createdAt`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_token_stats_model` ON `token_stats` (`model`)"
        )
    }
}

internal val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN reasoningContent TEXT")
        db.execSQL("ALTER TABLE messages ADD COLUMN promptTokens INTEGER")
        db.execSQL("ALTER TABLE messages ADD COLUMN completionTokens INTEGER")
        db.execSQL("ALTER TABLE messages ADD COLUMN durationMs INTEGER")
        db.execSQL("ALTER TABLE messages ADD COLUMN firstTokenMs INTEGER")
        db.execSQL("ALTER TABLE messages ADD COLUMN reasoningMs INTEGER")
    }
}

internal val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `favorites` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`content` TEXT NOT NULL, " +
                "`role` TEXT NOT NULL, " +
                "`model` TEXT, " +
                "`createdAt` INTEGER NOT NULL)"
        )
    }
}

internal val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `todos` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`text` TEXT NOT NULL, " +
                "`done` INTEGER NOT NULL, " +
                "`createdAt` INTEGER NOT NULL)"
        )
    }
}

internal val MIGRATION_14_15 = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE sessions ADD COLUMN contextSummary TEXT")
        db.execSQL("ALTER TABLE sessions ADD COLUMN summaryUpToId INTEGER")
        db.execSQL("ALTER TABLE sessions ADD COLUMN branchFromId INTEGER")
    }
}

internal val MIGRATION_15_16 = object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 非空列必须带 DEFAULT，否则已有行迁移失败
        db.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN weekday INTEGER NOT NULL DEFAULT 1")
    }
}

internal val MIGRATION_16_17 = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `device_scripts` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`name` TEXT NOT NULL, " +
                "`stepsJson` TEXT NOT NULL, " +
                "`createdAt` INTEGER NOT NULL)"
        )
    }
}

internal val MIGRATION_17_18 = object : Migration(17, 18) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 可空列无需 DEFAULT；缓存 token 已含在 promptTokens 内，仅作展示
        db.execSQL("ALTER TABLE messages ADD COLUMN cachedTokens INTEGER")
    }
}

/**
 * v19：新增「已删除调用记录的历史累计」存档表。
 * 删除记录只清列表、不清汇总，所以删除前把贡献累加进这张表；
 * 老库升上来时存档为空，汇总等于当时的实时值，行为与升级前一致。
 * 主键三列与 [com.mobileagent.model.TokenStatArchiveEntity] 的 primaryKeys 一一对应。
 */
internal val MIGRATION_18_19 = object : Migration(18, 19) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `token_stats_archive` (" +
                "`dimension` TEXT NOT NULL, " +
                "`timeBucket` TEXT NOT NULL, " +
                "`groupKey` TEXT NOT NULL, " +
                "`promptTokens` INTEGER NOT NULL, " +
                "`completionTokens` INTEGER NOT NULL, " +
                "`cachedTokens` INTEGER NOT NULL, " +
                "`calls` INTEGER NOT NULL, " +
                "`retries` INTEGER NOT NULL, " +
                "`okCount` INTEGER NOT NULL, " +
                "PRIMARY KEY(`dimension`, `timeBucket`, `groupKey`))"
        )
    }
}

/**
 * v20：定时任务可引用 Skill。
 * 新增列可空且无 DEFAULT（可空列的 SQLite 默认值就是 NULL），老库升上来
 * 既有的定时任务全部 skillId = NULL，行为与升级前一致。
 */
internal val MIGRATION_19_20 = object : Migration(19, 20) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN skillId TEXT")
    }
}

/**
 * v21：会话绑定 AI 助手（人设）。
 * 新增列非空且带 DEFAULT -1（SQLite 对 NOT NULL 列必须给默认值），老库升上来既有
 * 会话全部落到 -1 =「默认助手」桶，行为与升级前一致。
 * 刻意不在迁移里回填当前活跃助手：迁移执行时读不到正确时机的 prefs，回填放在
 * ServiceLocator 启动例程里做一次性幂等回填（见 backfillSessionPersona）。
 */
