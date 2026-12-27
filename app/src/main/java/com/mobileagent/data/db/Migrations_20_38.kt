package com.mobileagent.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.mobileagent.data.repo.normalizeMemory
import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_PROJECT
import com.mobileagent.model.MEMORY_SOURCE_AUTO

/** AgentDatabase 历史迁移（版本 20 -> 38），从 AgentDatabase.kt 原样拆出。 */
internal val MIGRATION_20_21 = object : Migration(20, 21) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE sessions ADD COLUMN personaId INTEGER NOT NULL DEFAULT -1")
    }
}

/**
 * 21→22：把 messages 的单列 sessionId 索引换成 (sessionId, createdAt, id) 复合索引。
 * 22.json 导出的索引名即 index_messages_sessionId_createdAt_id，与 Entity 上 Room
 * 自动起的名字一致，否则升级后 openHelper 的 schema 校验会抛 IllegalStateException。
 */
internal val MIGRATION_21_22 = object : Migration(21, 22) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP INDEX IF EXISTS index_messages_sessionId")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_messages_sessionId_createdAt_id " +
                "ON messages (sessionId, createdAt, id)"
        )
    }
}

/**
 * 22→23：记忆结构化（1.21.18）。
 *
 * 新列一律 NOT NULL DEFAULT，老行原地补齐，不重建表、不丢数据。
 * 索引名必须与 Room 的自动命名一致（index_<table>_<col>_<col>），否则
 * 启动校验会报 "Migration didn't properly handle"，所以新增后必须真机覆盖安装验证一次。
 */
internal val MIGRATION_22_23 = object : Migration(22, 23) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE memories ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'")
        db.execSQL("ALTER TABLE memories ADD COLUMN confidence INTEGER NOT NULL DEFAULT 100")
        db.execSQL("ALTER TABLE memories ADD COLUMN useCount INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE memories ADD COLUMN lastUsedAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE memories ADD COLUMN keywords TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE memories ADD COLUMN expiresAt INTEGER")
        db.execSQL("ALTER TABLE memories ADD COLUMN supersededBy INTEGER")
        db.execSQL("ALTER TABLE memories ADD COLUMN conflictWith INTEGER")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_memories_personaId_enabled " +
                "ON memories (personaId, enabled)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_memories_enabled_supersededBy_expiresAt " +
                "ON memories (enabled, supersededBy, expiresAt)"
        )
        // 记忆自动整理的增量游标（1.21.19 启用）：0 = 该会话尚未整理过。
        db.execSQL("ALTER TABLE sessions ADD COLUMN memoryCursorId INTEGER NOT NULL DEFAULT 0")
    }
}

/**
 * 23→24：任务状态记忆（长任务稳定性改造 P0）。
 *
 * 新表，不碰既有表；老库升上来没有任何回填需求（任务状态从下一轮任务开始才有）。
 * 索引名与 Room 自动命名一致（index_task_states_sessionId_status）。
 */
internal val MIGRATION_23_24 = object : Migration(23, 24) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `task_states` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`sessionId` INTEGER NOT NULL, " +
                "`goal` TEXT NOT NULL, " +
                "`status` TEXT NOT NULL, " +
                "`planJson` TEXT, " +
                "`constraintsJson` TEXT, " +
                "`notes` TEXT, " +
                "`checkpointJson` TEXT, " +
                "`seedMessageId` INTEGER, " +
                "`createdAt` INTEGER NOT NULL, " +
                "`updatedAt` INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_task_states_sessionId_status " +
                "ON task_states (sessionId, status)"
        )
    }
}

/**
 * 24→25：记忆归一化影子列（P2-13②）。
 *
 * 新列 `memories.normalized TEXT NOT NULL DEFAULT ''` 存「归一化后的正文」，
 * 去重从「SQL 里 6 层 replace vs Kotlin isWhitespace」的双实现改为单实现。
 *
 * 回填**不写第二套 SQL 归一化**（那正是要消除的东西）：游标逐行读 id/content，
 * 用 Kotlin 的 `normalizeMemory` 算值再 UPDATE。老库行数 = 记忆条数，量级很小。
 * 迁移后新写入由仓储层负责填列；`DEFAULT ''` 保证任何漏填路径都不会插入失败
 * （代价是该行参与不了去重，比整个插入失败温和）。
 */
internal val MIGRATION_24_25 = object : Migration(24, 25) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE memories ADD COLUMN normalized TEXT NOT NULL DEFAULT ''")
        val cursor = db.query("SELECT id, content FROM memories")
        cursor.use {
            while (it.moveToNext()) {
                val id = it.getLong(0)
                val content = it.getString(1) ?: ""
                db.execSQL(
                    "UPDATE memories SET normalized = ? WHERE id = ?",
                    arrayOf<Any>(normalizeMemory(content), id)
                )
            }
        }
    }
}

/**
 * 25 → 26：给 `memories.normalized` 补单列索引。
 *
 * P2-13② 引入影子列后，去重查询变成 `WHERE normalized = ?`，但当时没建索引，
 * 每次 add/update/insertAuto 都全表扫。索引名必须与 [MemoryEntity] 里显式写的
 * `name = "index_memories_normalized"` 完全一致，否则 Room 校验 schema 时抛
 * `IllegalStateException`。
 */
internal val MIGRATION_25_26 = object : Migration(25, 26) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_memories_normalized` " +
                "ON `memories` (`normalized`)"
        )
    }
}

/**
 * 26 → 27：给 `memories` 加语义向量三列（P2-2 B 记忆向量通道）。
 *
 * 三列都带 `NOT NULL DEFAULT`：旧行升级后读到的是「空串 / 0 / 空串」，
 * 语义就是「这条没有向量」，检索侧据此退回纯词面（不参与 cosine），
 * 不会出现 NULL 导致的 Room 反序列化炸掉。
 */
internal val MIGRATION_26_27 = object : Migration(26, 27) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE `memories` ADD COLUMN `embedding` TEXT NOT NULL DEFAULT ''"
        )
        db.execSQL(
            "ALTER TABLE `memories` ADD COLUMN `embeddingDim` INTEGER NOT NULL DEFAULT 0"
        )
        db.execSQL(
            "ALTER TABLE `memories` ADD COLUMN `embeddingModel` TEXT NOT NULL DEFAULT ''"
        )
    }
}

/**
 * 27 → 28：工具调用记录补「决策来源」列。
 *
 * 非空列必须带 DEFAULT（SQLite 对 ADD COLUMN 的 NOT NULL 列强制要求），
 * 老行统一落到 `unknown`：v27 之前根本没有记录这次调用是被谁放行/拒绝的，
 * 与其按工具名猜一个值，不如显式标成「未记录」，界面文案也照此呈现。
 * DEFAULT 的写法必须与 [com.mobileagent.model.ToolCallEntity.decision] 上的
 * `@ColumnInfo(defaultValue = "'unknown'")` 完全一致，否则 Room 启动校验会报
 * "Migration didn't properly handle: tool_calls"。
 */
internal val MIGRATION_27_28 = object : Migration(27, 28) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE tool_calls ADD COLUMN decision TEXT NOT NULL DEFAULT 'unknown'")
    }
}

/** 28 → 29：保存供应商原生服务端工具轨迹与引用注释，供多轮原样回传。 */
internal val MIGRATION_28_29 = object : Migration(28, 29) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN serverToolCallsJson TEXT")
        db.execSQL("ALTER TABLE messages ADD COLUMN annotationsJson TEXT")
    }
}

/**
 * 29 → 30：会话级运行配置覆盖（1.23.42）。
 *
 * 四列全部可空、**不带 DEFAULT**：可空列的「未设置」就是 NULL，语义正好是「继承全局」。
 * 与实体声明保持一致，否则 Room 启动校验会报 "Migration didn't properly handle: sessions"。
 * 老会话升级后四列均为 NULL，行为与升级前完全相同。
 */
internal val MIGRATION_29_30 = object : Migration(29, 30) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE sessions ADD COLUMN providerOverride TEXT")
        db.execSQL("ALTER TABLE sessions ADD COLUMN modelOverride TEXT")
        db.execSQL("ALTER TABLE sessions ADD COLUMN thinkingOverride TEXT")
        db.execSQL("ALTER TABLE sessions ADD COLUMN perfOverride TEXT")
    }
}

/**
 * 30 → 31：工具调用结果去双写（1.23.45）。
 *
 * 只加一列存供应商调用 id，**不动 resultText**：旧行（toolCallId = ''）继续从
 * resultText 读正文，升级后历史记录一字不少；新行 resultText 写空串，
 * 正文只留在 messages.content，读取时按 toolCallId 回查（见 ToolCallDao）。
 * 纯 ADD COLUMN，旧版本代码忽略该列即可回滚。
 */
internal val MIGRATION_30_31 = object : Migration(30, 31) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE tool_calls ADD COLUMN toolCallId TEXT NOT NULL DEFAULT ''")
    }
}

/**
 * 31 → 32：给 messages.toolCallId 建索引（1.23.46）。
 *
 * tool_calls 的结果回填按 toolCallId 回查 messages，没有索引时每条工具记录都
 * 全表扫，长会话打开与「记录页/导出」会随行数平方级变慢。
 * 只加索引，不动数据；旧版本代码忽略它即可回滚。
 */
internal val MIGRATION_31_32 = object : Migration(31, 32) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_toolCallId ON messages (toolCallId)")
    }
}

/**
 * 32 → 33：定时任务执行历史表（WP-3.3）。
 *
 * 新建 scheduled_runs 表，不改动任何现有表，旧数据零影响；旧版本代码忽略该表即可回滚。
 * 列顺序与类型须与 [ScheduledRunEntity] 一致，非空列带默认值以满足 Room 校验。
 * taskId 刻意不加外键：任务删除后历史保留供追溯。
 */
internal val MIGRATION_32_33 = object : Migration(32, 33) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `scheduled_runs` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`taskId` INTEGER NOT NULL, " +
                "`taskTitle` TEXT NOT NULL, " +
                "`type` TEXT NOT NULL, " +
                "`startedAt` INTEGER NOT NULL, " +
                "`finishedAt` INTEGER NOT NULL, " +
                "`ok` INTEGER NOT NULL, " +
                "`result` TEXT NOT NULL, " +
                "`attempt` INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_scheduled_runs_taskId` ON `scheduled_runs` (`taskId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_scheduled_runs_startedAt` ON `scheduled_runs` (`startedAt`)")
    }
}

/**
 * 33 → 34：会话级图像模型覆盖。
 *
 * 只给 sessions 加一列可空 TEXT，不写 DEFAULT：null 即「继承全局图像模型」，
 * 老行天然落在该语义上，不需要回填。可空列无 DEFAULT 不触发 Room 的
 * 「非空新列必须带默认值」校验；旧版本代码忽略该列即可回滚。
 * 列顺序与 [SessionEntity] 一致（实体把它放在最后一个字段）。
 */
internal val MIGRATION_33_34 = object : Migration(33, 34) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `sessions` ADD COLUMN `imageModelOverride` TEXT")
    }
}

/**
 * 「sessions.title 是否是首条 user 消息的前缀」的判定表达式（1 / 0 / NULL）。
 *
 * 表名与列名取自 [com.mobileagent.model.MessageEntity]：`tableName = "messages"`，
 * 列 `id` / `sessionId` / `role` / `content`；`role = 'user'` 即
 * [com.mobileagent.model.ROLE_USER]（`const val ROLE_USER = "user"`）。
 * 「首条」按 id 升序取 1 条：id 是自增主键，插入顺序就是消息顺序，
 * 恢复备份时也是按原顺序插的，比 createdAt 更稳（同毫秒会并列）。
 *
 * v35 之前「首句兜底」标题就是 `userText.trim().take(20)`，天然是首条 user 消息的前缀；
 * 前缀比对因此成了区分「机器填的短标题」与「用户自己写的标题」的唯一可靠信号。
 */
private const val TITLE_IS_FIRST_USER_PREFIX =
    "(SELECT substr(m.`content`, 1, length(`sessions`.`title`)) = `sessions`.`title` " +
        "FROM `messages` m " +
        "WHERE m.`sessionId` = `sessions`.`id` AND m.`role` = 'user' " +
        "ORDER BY m.`id` ASC LIMIT 1)"

/**
 * v35 之前「会话自动命名」只能靠 `WHERE title = :expectedTitle` 猜意图：
 * 一旦标题被首句兜底文案占住，就再也分不清「机器填的、允许纠正」和「用户改的、不许覆盖」。
 * 这一版补三列状态机（pending 才允许自动命名），并把存量会话按意图回填一次。
 *
 * 三列全部非空，ADD COLUMN 必须带 DEFAULT（SQLite 硬要求）。DEFAULT 写法必须与
 * [com.mobileagent.model.SessionEntity] 上的 `@ColumnInfo(defaultValue = …)` 逐字一致，
 * 否则启动校验报 "Migration didn't properly handle: sessions"。
 * 注意 String 列的 @ColumnInfo 要写 `"'pending'"`（内含单引号）——那是 SQL 字面量。
 *
 * 回填分三类，与实体默认值对齐：
 * ① 默认文案（'新对话' / '新会话' / 'New chat'）→ 保持 pending/default（ADD COLUMN 的默认值即是），
 *    它们本来就该由自动命名接管，不需要额外 UPDATE；
 * ② 标题等于首条 user 消息前 N 字（兜底文案）→ pending/fallback，下次对话允许自动纠正；
 * ③ 其余（既不是默认文案，也不是首条 user 消息前缀）→ user/user，永不覆盖。
 *
 * ②③ 用同一个后缀判定表达式，靠 `= 1` / `= 0` 互补，保证「除①②外一切行」都被覆盖。
 * 缺口语义：一条 user 消息都没有的会话，没有可比对的前缀，标题只能是人工写的 → 走 ③。
 */
internal val MIGRATION_34_35 = object : Migration(34, 35) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE `sessions` ADD COLUMN `titleState` TEXT NOT NULL DEFAULT 'pending'"
        )
        db.execSQL(
            "ALTER TABLE `sessions` ADD COLUMN `titleSource` TEXT NOT NULL DEFAULT 'default'"
        )
        db.execSQL(
            "ALTER TABLE `sessions` ADD COLUMN `titleAttempts` INTEGER NOT NULL DEFAULT 0"
        )

        // ③ 人工命名：COALESCE(…, 0) 把「无 user 消息」并入这一类，
        //    否则 NOT (NULL) 仍是 NULL，这些行会漏更新、停在 pending 被自动改名盖掉。
        db.execSQL(
            "UPDATE `sessions` SET `titleState` = 'user', `titleSource` = 'user' " +
                "WHERE `title` NOT IN ('新对话', '新会话', 'New chat') " +
                "AND COALESCE($TITLE_IS_FIRST_USER_PREFIX, 0) = 0"
        )
        // ② 首句兜底：允许下次对话自动纠正（pending/fallback）。
        db.execSQL(
            "UPDATE `sessions` SET `titleState` = 'pending', `titleSource` = 'fallback' " +
                "WHERE `title` NOT IN ('新对话', '新会话', 'New chat') " +
                "AND COALESCE($TITLE_IS_FIRST_USER_PREFIX, 0) = 1"
        )
    }
}

/**
 * 36：给历史 auto 记忆补 `expiresAt`（L1 TTL 的存量回填）。
 *
 * 背景：TTL 是在 1.23.102 才加进写入/合并路径的，此前落库的 auto 记忆
 * `expiresAt` 全是 NULL，于是「永不过期」——TTL 设计对存量数据完全没生效。
 *
 * 基准取 `updatedAt` 而非迁移时刻：一条 2024 年的 project 记忆，它的 30 天
 * 存活期应当从**最后一次被更新**起算。若用 `now` 做基准，等于把所有陈年记忆
 * 统一续命到今天，反而让早该淘汰的条目重新获得 30/90 天寿命。
 *
 * 因此回填后 `expiresAt` 可能落在过去——这是预期结果：它们本来就该过期，
 * 由调用方的清理逻辑（记忆页「待清理」/ `memory prune`）处理。
 *
 * 只补数据、不删行：迁移里做破坏性删除一旦判断失误就无法回滚，
 * 删除权留给用户在记忆页显式确认。
 *
 * 类别口径与 [com.mobileagent.data.repo.autoMemoryExpiresAt] 严格一致：
 * project 30 天、fact 90 天、pref/other 永不过期（保持 NULL）。
 */
internal val MIGRATION_35_36 = object : Migration(35, 36) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val day = 24L * 60L * 60L * 1000L
        // 只碰 auto：manual/tool/summary/import 来源一律保持 NULL（永不过期）。
        db.execSQL(
            "UPDATE `memories` SET `expiresAt` = `updatedAt` + ? " +
                "WHERE `source` = ? AND `category` = ? AND `expiresAt` IS NULL",
            arrayOf(30L * day, MEMORY_SOURCE_AUTO, MEMORY_PROJECT)
        )
        db.execSQL(
            "UPDATE `memories` SET `expiresAt` = `updatedAt` + ? " +
                "WHERE `source` = ? AND `category` = ? AND `expiresAt` IS NULL",
            arrayOf(90L * day, MEMORY_SOURCE_AUTO, MEMORY_FACT)
        )
    }
}

/**
 * v37（1.23.108）：给 sessions 加 `kind`，区分用户主会话与子代理运行会话。
 *
 * 非空列必须带 DEFAULT：既有行全部补成 'user'，升级后抽屉内容不变。
 * 单引号不能省——见 [com.mobileagent.model.SessionEntity.kind] 的注释。
 */
internal val MIGRATION_36_37 = object : Migration(36, 37) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `sessions` ADD COLUMN `kind` TEXT NOT NULL DEFAULT 'user'")
    }
}

/**
 * v38（1.23.108）：给 sessions 加 `parentSessionId`，记录子代理会话的父会话归属。
 *
 * 可空列 ALTER TABLE **不带 DEFAULT**：既有行补成 NULL，正是「用户主会话」
 * 的语义。若写成 `DEFAULT 0`，所有老会话都会看起来归属于 id=0 的会话，
 * 删会话 0 时会连带删掉它们。
 *
 * 这一列是「父会话删除时连带清子会话」的唯一依据（见
 * [com.mobileagent.data.repo.ChatRepository.deleteSession]）——`kind` 只能
 * 说明是子代理会话，说不出属于哪次对话。
 */
internal val MIGRATION_37_38 = object : Migration(37, 38) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `sessions` ADD COLUMN `parentSessionId` INTEGER")
    }
}

/**
 * 38 → 39：Token 统计与存档增加 `cacheCreationTokens` 与冷/热轮缓存拆分字段。
 * 所有新列均带 NOT NULL DEFAULT 0，老数据与旧备份零损兼容。
 */
internal val MIGRATION_38_39 = object : Migration(38, 39) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `token_stats` ADD COLUMN `cacheCreationTokens` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `token_stats` ADD COLUMN `isWarmRound` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `token_stats_archive` ADD COLUMN `cacheCreationTokens` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `token_stats_archive` ADD COLUMN `warmPromptTokens` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `token_stats_archive` ADD COLUMN `warmCachedTokens` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `token_stats_archive` ADD COLUMN `coldPromptTokens` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `token_stats_archive` ADD COLUMN `coldCachedTokens` INTEGER NOT NULL DEFAULT 0")
    }
}

/** 39 → 40：sessions 表新增视频模型会话级覆盖列 `videoModelOverride`。 */
internal val MIGRATION_39_40 = object : Migration(39, 40) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `sessions` ADD COLUMN `videoModelOverride` TEXT")
    }
}

/** 40 → 41：personas 表新增记忆策略列 `memoryMode` 与自动提炼开关 `autoMemoryEnabled`。 */
internal val MIGRATION_40_41 = object : Migration(40, 41) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `personas` ADD COLUMN `memoryMode` TEXT NOT NULL DEFAULT 'all'")
        db.execSQL("ALTER TABLE `personas` ADD COLUMN `autoMemoryEnabled` INTEGER NOT NULL DEFAULT 1")
    }
}

/** 为 sessions 表的高频筛选与排序列补齐索引，消除全表扫描与临时 B-Tree 排序。 */
internal val MIGRATION_41_42 = object : Migration(41, 42) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sessions_personaId_kind_updatedAt` ON `sessions` (`personaId`, `kind`, `updatedAt`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sessions_kind_updatedAt` ON `sessions` (`kind`, `updatedAt`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sessions_parentSessionId` ON `sessions` (`parentSessionId`)")
    }
}
