package com.mobileagent.data.db

import androidx.room.Room
import androidx.room.migration.AutoMigrationSpec
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 真机 SQLite 上的 Room 迁移端到端验证。
 *
 * 与 JVM 层 [MigrationSqliteTest]（sqlite-jdbc）互补：这里跑的是**设备内置 SQLite**，
 * 覆盖 sqlite-jdbc 与 Android 实现差异。schemas 从 13 起导出，故从 v13 建库，
 * 用生产同一份 [AgentDatabase.MIGRATIONS] 链升到当前版本 [AGENT_DATABASE_VERSION]。
 * v1→12 的迁移逻辑由 JVM 层 MigrationSqliteTest 覆盖（它有专门的 first-schema 处理），
 * 两者合起来覆盖整条链。
 *
 * 版本号不写死：起点取 [FIRST_EXPORTED_SCHEMA]，终点取 [AGENT_DATABASE_VERSION]，
 * 数据库再加一版时本文件无需改动（schema 缺失会由
 * [schemaAssetsCoverTheWholeMigrationRange] 报出来）。
 *
 * 本测试需真机/模拟器运行：`./gradlew :app:connectedDebugAndroidTest`。
 */
@RunWith(AndroidJUnit4::class)
class AgentDatabaseMigrationInstrumentedTest {

    private val dbName = "migration-instrumented-test.db"

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AgentDatabase::class.java,
        emptyList<AutoMigrationSpec>(),
        FrameworkSQLiteOpenHelperFactory()
    )

    private companion object {
        /** 最早有导出 schema 的版本：v13 之前未开启 schema 导出（与 JVM 侧 MigrationSqliteTest 同口径）。 */
        const val FIRST_EXPORTED_SCHEMA = 13

        /** `app/schemas` 挂进 androidTest assets 后的目录名（Room schema 的全限定名）。 */
        const val SCHEMA_ASSET_DIR = "com.mobileagent.data.db.AgentDatabase"

        /**
         * 种子行：只用 v13 就有、且后续迁移只增列不改名的列。
         * 迁移允许加列/回填，但不允许把这两行弄丢——逐步迁移里每步都查一遍。
         */
        const val SEED_SESSION =
            "INSERT INTO sessions (id, title, createdAt, updatedAt) VALUES (1, '老会话', 1000, 1000)"

        /** v21 起 sessions.personaId 为 NOT NULL 且无列默认值，建库种子行必须显式给出。 */
        const val SEED_SESSION_FROM_21 =
            "INSERT INTO sessions (id, title, createdAt, updatedAt, personaId) " +
                "VALUES (1, '老会话', 1000, 1000, -1)"
        const val SEED_MESSAGE =
            "INSERT INTO messages (sessionId, role, content, status, createdAt) " +
                "VALUES (1, 'user', '升级前的内容', 'ok', 1000)"
    }

    /** 测试 APK 的 assets 里必须带齐 v13→当前的每一版导出 schema（断档会让逐步迁移无结构可比对）。 */
    @Test
    fun schemaAssetsCoverTheWholeMigrationRange() {
        val files = instrumentation.context.assets.list(SCHEMA_ASSET_DIR).orEmpty().toList()
        val versions = files.mapNotNull { it.removeSuffix(".json").toIntOrNull() }.sorted()
        assertTrue(
            "androidTest assets 里读不到导出的 schema（检查 build.gradle.kts 的 androidTest assets.srcDir）",
            versions.isNotEmpty()
        )
        assertEquals(
            "schema 起始版本变了，需同步 FIRST_EXPORTED_SCHEMA",
            FIRST_EXPORTED_SCHEMA,
            versions.first()
        )
        assertEquals(
            "schema 末版必须等于数据库当前版本，否则最后一次迁移没有目标结构可比对",
            AGENT_DATABASE_VERSION,
            versions.last()
        )
        assertEquals(
            "schema 版本必须连续，断档会让「逐步迁移」跳过真实的一步",
            (versions.first()..versions.last()).toList(),
            versions
        )
    }

    /** v13→当前版本全链迁移不抛异常，且历史数据完整保留。 */
    @Test
    fun migrateFirstExportedSchemaToCurrentVersionPreservesData() {
        // 用 v13 的导出 schema 建库（createDatabase 读 assets 里的 13.json）。
        helper.createDatabase(dbName, FIRST_EXPORTED_SCHEMA).use { db ->
            db.execSQL(SEED_SESSION)
            db.execSQL(SEED_MESSAGE)
        }

        // 用生产同一份迁移链升级到当前版本。
        val migrated = helper.runMigrationsAndValidate(
            dbName, AGENT_DATABASE_VERSION, true, *AgentDatabase.MIGRATIONS
        )
        migrated.use { db ->
            val cursor = db.query("SELECT content FROM messages WHERE id = 1")
            assertTrue("迁移后应有 message 行", cursor.moveToFirst())
            assertEquals("升级前的内容", cursor.getString(0))
            cursor.close()

            val session = db.query("SELECT title FROM sessions WHERE id = 1")
            assertTrue("迁移后应有 session 行", session.moveToFirst())
            assertEquals("老会话", session.getString(0))
            session.close()

            // 当前版本的关键表都应存在（不存在时 query 会抛异常）。
            listOf("scheduled_runs", "token_stats_archive", "todos", "device_scripts", "task_states")
                .forEach { table ->
                    val c = db.query("SELECT count(*) FROM `$table`")
                    assertTrue("$table 应存在", c.moveToFirst())
                    c.close()
                }
        }
    }

    /** 迁移链在真机 SQLite 上无缺口（每步都能单独 open 通过，且种子行不丢）。 */
    @Test
    fun everyMigrationStepRunsOnDeviceSqlite() {
        val context = instrumentation.targetContext
        val failures = mutableListOf<String>()
        for ((from, to) in AgentDatabase.MIGRATION_PAIRS) {
            // 只验证 13 及以后（更老版本无导出 schema，无法 createDatabase）。
            if (from < FIRST_EXPORTED_SCHEMA) continue
            val name = "step_${from}_${to}.db"
            try {
                helper.createDatabase(name, from).use { db ->
                    db.execSQL(if (from >= 21) SEED_SESSION_FROM_21 else SEED_SESSION)
                    db.execSQL(SEED_MESSAGE)
                }
                val migration = AgentDatabase.MIGRATIONS.firstOrNull { it.startVersion == from }
                    ?: error("缺少 $from→$to 的迁移对象（MIGRATIONS 与 MIGRATION_PAIRS 不同步）")
                helper.runMigrationsAndValidate(name, to, true, migration).use { db ->
                    val c = db.query("SELECT count(*) FROM messages WHERE sessionId = 1")
                    assertTrue("查询 messages 行数失败", c.moveToFirst())
                    val rows = c.getInt(0)
                    c.close()
                    assertTrue("$from→$to 迁移后种子 message 行丢失（rows=$rows）", rows > 0)
                }
            } catch (t: Throwable) {
                failures += "$from→$to: ${t.message ?: t::class.simpleName}"
            } finally {
                // 逐步迁移会生成 25 个临时库文件，跑完即删，别留在真机数据目录。
                context.deleteDatabase(name)
            }
        }
        assertTrue("以下步骤在真机 SQLite 上失败：\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    /** 迁移完成后用生产 DAO 从 afterId=0 导出首页，回归「首页游标为空」生产缺陷。 */
    @Test
    fun migratedDatabaseExportsFirstPageFromZeroCursor() {
        val name = "migration-export-test.db"
        helper.createDatabase(name, FIRST_EXPORTED_SCHEMA).use { db ->
            db.execSQL(SEED_SESSION)
            db.execSQL(SEED_MESSAGE)
        }
        helper.runMigrationsAndValidate(
            name, AGENT_DATABASE_VERSION, true, *AgentDatabase.MIGRATIONS
        ).close()

        val room = Room.databaseBuilder(
            instrumentation.targetContext, AgentDatabase::class.java, name
        ).allowMainThreadQueries().build()
        try {
            val page = runBlocking { room.messageDao().bySessionPage(1L, 0L, 50) }
            assertEquals("迁移后 afterId=0 的首页必须含历史消息", 1, page.size)
            assertEquals("升级前的内容", page.first().content)
        } finally {
            room.close()
            instrumentation.targetContext.deleteDatabase(name)
        }
    }
}
