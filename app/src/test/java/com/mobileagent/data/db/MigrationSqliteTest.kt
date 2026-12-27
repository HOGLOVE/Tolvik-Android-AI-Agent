package com.mobileagent.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MEMORY_PREF
import com.mobileagent.model.MEMORY_PROJECT
import com.mobileagent.model.MEMORY_SOURCE_AUTO
import com.mobileagent.model.MEMORY_SOURCE_MANUAL
import com.mobileagent.model.MEMORY_SOURCE_TOOL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * **真实 SQLite** 上的 Room 迁移实跑（计划书 WP-0.4A）。
 *
 * 为什么需要它：[MigrationChainTest] 只证明迁移链没有缺口、终点等于当前版本，
 * 那是**静态链检**，不证明任何一条迁移 SQL 能被数据库执行。SQL 写错（列名拼错、
 * `NOT NULL` 忘了 `DEFAULT`、索引建在不存在的列上）在静态检查里全部是绿的，
 * 到真机升级时才崩库。
 *
 * 做法：
 * - 从 `app/schemas/` 的导出 schema 读每个版本的 `createSql`，在内存 SQLite 里
 *   真实建出 N 版结构（不是手写 DDL，避免与 entity 声明漂移）；
 * - 灌最小种子（会话 / 消息 / 工具调用 / 助手 / 记忆 / 定时任务各一行）；
 * - 用动态代理把 `SupportSQLiteDatabase` 接到 sqlite-jdbc 上，执行真正的
 *   [Migration.migrate]（迁移代码本身零改动，测的就是生产那条路径）；
 * - 断言：不抛异常、表与列齐备、**迁移结果与 N+1 版 schema 逐列逐索引一致**。
 *
 * 最后那条是最有价值的断言——它能抓出「迁移加了列但 entity 没声明」和
 * 「entity 声明了列但迁移忘了加」两类真实分叉。
 *
 * **局限（必须写进报告）**：sqlite-jdbc 与 Android 内置 SQLite 是不同实现，
 * 索引语法、DEFAULT 行为、`ALTER TABLE` 支持度可能不同。本类绿**不等于**
 * WP-0.4B 可免，只能把「SQL 本身写错」这类问题提前拦掉。
 */
class MigrationSqliteTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 各版本导出的 schema，键为版本号。 */
    private val schemas: Map<Int, JsonObject> by lazy { loadSchemas() }

    // ---------------------------------------------------------------- 基础事实

    @Test
    fun schemaFilesCoverTheWholeMigrationRange() {
        // 迁移链从 1 开始，但 1～12 没有导出 schema。这不是缺陷，是历史事实：
        // 13 之前没有开启 schema 导出。此处把它固化成断言，避免有人误以为全覆盖。
        val versions = schemas.keys.sorted()
        assertTrue("schema 目录为空，路径解析失败", versions.isNotEmpty())
        assertEquals("schema 起始版本变了，需同步本测试的范围说明", 13, versions.first())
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

    @Test
    fun everySchemaVersionBuildsCleanly() {
        schemas.forEach { (version, db) ->
            withConnection { conn ->
                createSchema(conn, db)
                val actual = conn.tableNames()
                val expected = db.entities().map { it.tableName() }.toSet()
                assertEquals("schema v$version 建表后表集合不一致", expected, actual)
            }
        }
    }

    // ------------------------------------------------- 每一步迁移都能真跑

    @Test
    fun everyMigrationStepRunsOnRealSqlite() {
        val pairs = AgentDatabase.MIGRATION_PAIRS
            .filter { it.first >= schemas.keys.min() }
            .sortedBy { it.first }
        assertTrue("没有可跑的迁移步，过滤条件写错了", pairs.isNotEmpty())

        val failures = mutableListOf<String>()
        pairs.forEach { (from, to) ->
            val fromSchema = schemas[from] ?: return@forEach
            val toSchema = schemas[to] ?: run {
                failures += "$from->$to：缺 $to 版 schema，无法比对结果"
                return@forEach
            }
            try {
                withConnection { conn ->
                    createSchema(conn, fromSchema)
                    seed(conn, fromSchema)
                    migrationOf(from, to).migrate(proxyDatabase(conn))
                    assertSchemaMatches(conn, toSchema, "$from->$to")
                }
            } catch (e: Throwable) {
                failures += "$from->$to：${e.message ?: e::class.simpleName}"
            }
        }
        assertTrue(
            "以下迁移步在真实 SQLite 上失败：\n" + failures.joinToString("\n"),
            failures.isEmpty()
        )
    }

    @Test
    fun fullChainFromFirstSchemaToCurrentVersion() {
        val start = schemas.keys.min()
        withConnection { conn ->
            createSchema(conn, schemas.getValue(start))
            seed(conn, schemas.getValue(start))

            // 种子在整条链上必须一直活着：每一步之后都核对行数，
            // 这样「某步迁移把数据删了」会精确停在出错的那一步。
            val seededTables = listOf("sessions", "messages", "tool_calls", "personas", "memories", "scheduled_tasks")
            for (v in start until AGENT_DATABASE_VERSION) {
                migrationOf(v, v + 1).migrate(proxyDatabase(conn))
                seededTables.forEach { table ->
                    if (conn.tableNames().contains(table)) {
                        assertTrue(
                            "$v->${v + 1} 迁移后 $table 行数变成 0，数据被清空了",
                            conn.countOf(table) > 0
                        )
                    }
                }
            }
            assertSchemaMatches(conn, schemas.getValue(AGENT_DATABASE_VERSION), "$start->$AGENT_DATABASE_VERSION 全链")
        }
    }

    // ------------------------------------------------------- 最近两步专项

    @Test
    fun migration30To31GivesOldToolCallsAnEmptyToolCallId() {
        // 30→31 是本轮（1.23.46 前后）新增的两步之一。要点：老库里已有的工具调用
        // 行必须拿到 ''，而不是 NULL——列声明是 NOT NULL，若 DEFAULT 漏写，
        // 升级时会在有数据的表上直接失败。
        withConnection { conn ->
            createSchema(conn, schemas.getValue(30))
            seed(conn, schemas.getValue(30))
            val before = conn.countOf("tool_calls")
            assertTrue("种子没插进 tool_calls，本用例会假绿", before > 0)

            migrationOf(30, 31).migrate(proxyDatabase(conn))

            assertTrue("tool_calls 缺 toolCallId 列", conn.columnsOf("tool_calls").contains("toolCallId"))
            conn.query("SELECT toolCallId FROM tool_calls") { rs ->
                var rows = 0
                while (rs.next()) {
                    rows++
                    assertEquals("老行 toolCallId 应为空串，不能是 NULL", "", rs.getString(1))
                }
                assertEquals("迁移后行数变了", before, rows)
            }
        }
    }

    @Test
    fun migration31To32CreatesTheToolCallIdIndex() {
        // 31→32 只加索引、不动数据。索引缺失时功能仍然正确、只是慢，
        // 所以这类问题不会被功能测试发现，只能靠结构断言。
        withConnection { conn ->
            createSchema(conn, schemas.getValue(31))
            seed(conn, schemas.getValue(31))
            assertFalse(
                "31 版不应已有该索引，否则本用例证明不了任何事",
                conn.indexNamesOf("messages").contains("index_messages_toolCallId")
            )

            migrationOf(31, 32).migrate(proxyDatabase(conn))

            assertTrue(
                "缺 index_messages_toolCallId，长会话回填会退化成全表扫",
                conn.indexNamesOf("messages").contains("index_messages_toolCallId")
            )
            assertEquals("加索引不得改变数据", 1, conn.countOf("messages"))
        }
    }

    @Test
    fun migration33To34AddsNullImageModelOverrideAndKeepsRows() {
        // 33→34 只加一列可空 TEXT。两个要点：
        // 1. 老行必须原样保留，新列为 NULL（NULL = 继承全局图像模型，无需回填）；
        // 2. 若哪天有人把列写成 NOT NULL 又忘 DEFAULT，有数据的 sessions 升级会直接失败，
        //    真机表现是打开即崩库——通用逐列比对能抓到结构漂移，抓不到「值为 NOT NULL」的语义。
        withConnection { conn ->
            createSchema(conn, schemas.getValue(33))
            seed(conn, schemas.getValue(33))
            val before = conn.countOf("sessions")
            assertTrue("种子没插进 sessions，本用例会假绿", before > 0)
            assertFalse(
                "33 版不应已有 imageModelOverride，否则本用例证明不了任何事",
                conn.columnsOf("sessions").contains("imageModelOverride")
            )
            val modelsBefore = mutableListOf<String?>()
            conn.query("SELECT modelOverride FROM sessions ORDER BY id") { rs ->
                while (rs.next()) modelsBefore += rs.getString(1)
            }

            migrationOf(33, 34).migrate(proxyDatabase(conn))

            assertTrue("sessions 缺 imageModelOverride 列", conn.columnsOf("sessions").contains("imageModelOverride"))
            assertEquals("迁移后行数变了，老行不能丢", before, conn.countOf("sessions"))
            val after = mutableListOf<Pair<String?, String?>>()
            conn.query("SELECT imageModelOverride, modelOverride FROM sessions ORDER BY id") { rs ->
                while (rs.next()) after += (rs.getString(1) to rs.getString(2))
            }
            assertEquals("行数应与迁移前一致", before, after.size)
            after.forEach { (image, _) ->
                assertNull("老行的 imageModelOverride 必须是 NULL（= 继承全局），不能是空串或占位值", image)
            }
            assertEquals("既有覆盖列不得被这次迁移改写", modelsBefore, after.map { it.second })
        }
    }

    @Test
    fun migration35To36BackfillsExpiryOnlyForAutoProjectAndFact() {
        // 35→36 给历史 auto 记忆补 expiresAt（TTL 存量回填）。要点：
        // 1. 只碰 source='auto' 且 category 为 project/fact 的行；
        // 2. manual/tool/summary/import 与 pref/other 一律保持 NULL（永不过期）；
        // 3. 基准是 updatedAt 而非迁移时刻——陈年记忆回填后应落在过去，不该被续命；
        // 4. 只补数据不删行。
        withConnection { conn ->
            createSchema(conn, schemas.getValue(35))
            val day = 24L * 60L * 60L * 1000L
            val old = 1_600_000_000_000L

            // 覆盖矩阵：auto×{project,fact,pref,other} + 非 auto×{project,fact}
            val rows = listOf(
                // id, source, category, updatedAt
                Triple("auto-project", MEMORY_SOURCE_AUTO, MEMORY_PROJECT) to old,
                Triple("auto-fact", MEMORY_SOURCE_AUTO, MEMORY_FACT) to old,
                Triple("auto-pref", MEMORY_SOURCE_AUTO, MEMORY_PREF) to old,
                Triple("auto-other", MEMORY_SOURCE_AUTO, MEMORY_OTHER) to old,
                Triple("manual-project", MEMORY_SOURCE_MANUAL, MEMORY_PROJECT) to old,
                Triple("tool-fact", MEMORY_SOURCE_TOOL, MEMORY_FACT) to old,
            )
            rows.forEachIndexed { i, (key, updatedAt) ->
                val (label, source, category) = key
                // 用带序号且可逆的 content（形如 "k0:auto-project"），下面按 ":" 切分还原键，
                // 避免不同行的 content 前缀相同导致映射互相覆盖。
                conn.exec(
                    "INSERT INTO memories (content, normalized, category, pinned, enabled, personaId, " +
                        "createdAt, updatedAt, source, confidence, useCount, lastUsedAt, keywords, " +
                        "expiresAt, supersededBy, conflictWith, embedding, embeddingDim, embeddingModel) " +
                        "VALUES (?, ?, ?, 0, 1, NULL, ?, ?, ?, 100, 0, 0, '', NULL, NULL, NULL, '', 0, '')",
                    arrayOf("k$i:$label", "k$i:$label", category, updatedAt, updatedAt, source)
                )
            }
            val before = conn.countOf("memories")
            assertEquals("种子行数不符，本用例会假绿", rows.size, before)

            migrationOf(35, 36).migrate(proxyDatabase(conn))

            assertEquals("回填不得删行", before, conn.countOf("memories"))

            val got = mutableMapOf<String, Long?>()
            conn.query("SELECT content, expiresAt FROM memories") { rs ->
                while (rs.next()) {
                    // content 形如 "k0:auto-project"，按第一个 ':' 切开还原成矩阵键
                    val key = rs.getString(1).substringAfter(':')
                    val value = rs.getLong(2)
                    got[key] = if (rs.wasNull()) null else value
                }
            }

            assertEquals("auto+project 应回填 updatedAt+30天", old + 30 * day, got["auto-project"])
            assertEquals("auto+fact 应回填 updatedAt+90天", old + 90 * day, got["auto-fact"])
            assertNull("auto+pref 永不过期，必须保持 NULL", got["auto-pref"])
            assertNull("auto+other 永不过期，必须保持 NULL", got["auto-other"])
            assertNull("manual 来源不得被碰，必须保持 NULL", got["manual-project"])
            assertNull("tool 来源不得被碰，必须保持 NULL", got["tool-fact"])
        }
    }

    @Test
    fun migration35To36BackfillCanLandInThePast() {
        // 回填基准是 updatedAt，所以一条足够老的记忆回填后 expiresAt 会落在过去。
        // 这不是 bug，而是「它本来就该过期」的正确表达——若改成用迁移时刻做基准，
        // 所有陈年记忆会被统一续命，等于 TTL 对存量永远不生效。
        withConnection { conn ->
            createSchema(conn, schemas.getValue(35))
            val day = 24L * 60L * 60L * 1000L
            val ancient = 1_000_000_000_000L // 2001 年
            conn.exec(
                "INSERT INTO memories (content, normalized, category, pinned, enabled, personaId, " +
                    "createdAt, updatedAt, source, confidence, useCount, lastUsedAt, keywords, " +
                    "expiresAt, supersededBy, conflictWith, embedding, embeddingDim, embeddingModel) " +
                    "VALUES ('ancient', 'ancient', ?, 0, 1, NULL, ?, ?, ?, 100, 0, 0, '', NULL, NULL, NULL, '', 0, '')",
                arrayOf(MEMORY_PROJECT, ancient, ancient, MEMORY_SOURCE_AUTO)
            )

            migrationOf(35, 36).migrate(proxyDatabase(conn))

            conn.query("SELECT expiresAt FROM memories WHERE content = 'ancient'") { rs ->
                assertTrue("没查到种子行", rs.next())
                val expiresAt = rs.getLong(1)
                assertFalse("expiresAt 不该是 NULL", rs.wasNull())
                assertTrue(
                    "陈年记忆回填后应落在过去（$expiresAt），而不是被续命到未来",
                    expiresAt < System.currentTimeMillis()
                )
                assertEquals("基准必须是 updatedAt+30天，不是 now+30天", ancient + 30 * day, expiresAt)
            }
        }
    }

    @Test
    fun migration30To31IsIdempotentOnlyByDesignNotByAccident() {
        // 反向确认 30→31 的那条 SQL 确实依赖 DEFAULT：同样的 ALTER 去掉 DEFAULT
        // 在已有数据的表上必然失败。这条用例同时充当「本测试真的在执行 SQL」的证明。
        withConnection { conn ->
            createSchema(conn, schemas.getValue(30))
            seed(conn, schemas.getValue(30))
            try {
                conn.exec("ALTER TABLE tool_calls ADD COLUMN probe TEXT NOT NULL")
                fail("在有数据的表上加 NOT NULL 无默认值列竟然成功了，负向验证失效")
            } catch (e: Exception) {
                assertNotNull("负向验证抛了异常但没有信息，无法判断原因", e.message)
            }
        }
    }

    // ------------------------------------------------------------ schema 装载

    private fun loadSchemas(): Map<Int, JsonObject> {
        val dir = schemaDir()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .mapNotNull { file ->
                val version = file.nameWithoutExtension.toIntOrNull() ?: return@mapNotNull null
                val root = json.parseToJsonElement(file.readText()).jsonObject
                version to root["database"]!!.jsonObject
            }
            .toMap()
    }

    private fun schemaDir(): File {
        // Gradle 单测的工作目录是模块目录（app/），但 IDE / 其它 runner 未必如此，
        // 所以按「相对模块目录 → 相对仓库根」依次尝试，都找不到就明确报错。
        val candidates = listOf(
            File("schemas/com.mobileagent.data.db.AgentDatabase"),
            File("app/schemas/com.mobileagent.data.db.AgentDatabase")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: throw IllegalStateException(
                "找不到 schema 目录，尝试过：" + candidates.joinToString { it.absolutePath }
            )
    }

    // ----------------------------------------------------------- schema 应用

    private fun createSchema(conn: Connection, db: JsonObject) {
        db.entities().forEach { entity ->
            conn.exec(entity.createSql().replace("\${TABLE_NAME}", entity.tableName()))
            entity.indices().forEach { conn.exec(it.indexCreateSql().replace("\${TABLE_NAME}", entity.tableName())) }
        }
    }

    /** 迁移后的结构必须与目标版本的 schema 完全一致：表、列、索引三样都比。 */
    private fun assertSchemaMatches(conn: Connection, target: JsonObject, label: String) {
        val expectedTables = target.entities().map { it.tableName() }.toSet()
        val actualTables = conn.tableNames()
        assertEquals("$label：表集合不一致", expectedTables, actualTables)

        target.entities().forEach { entity ->
            val table = entity.tableName()
            val expectedCols = entity.columnNames().toSet()
            val actualCols = conn.columnsOf(table)
            assertEquals("$label：$table 列集合不一致", expectedCols, actualCols)

            val expectedIdx = entity.indexNames().toSet()
            val actualIdx = conn.indexNamesOf(table)
            assertEquals("$label：$table 索引集合不一致", expectedIdx, actualIdx)
        }
    }

    // -------------------------------------------------------------- 种子数据

    /**
     * 灌最小种子。按外键依赖顺序插，让外键打开时也成立。
     *
     * 只覆盖迁移真正触碰过的业务表（会话 / 消息 / 工具调用 / 助手 / 记忆 / 定时任务）：
     * 其余表（统计、收藏、待办等）没有任何迁移改动它们，插了也只是增加噪声。
     */
    private fun seed(conn: Connection, db: JsonObject) {
        listOf("sessions", "personas", "memories", "messages", "tool_calls", "scheduled_tasks").forEach { name ->
            val entity = db.entities().firstOrNull { it.tableName() == name } ?: return@forEach
            val autoPk = entity["primaryKey"]?.jsonObject
                ?.get("autoGenerate")?.jsonPrimitive?.booleanOrNull == true
            val pkCols = entity["primaryKey"]?.jsonObject
                ?.get("columnNames")?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

            val fields = entity["fields"]!!.jsonArray.map { it.jsonObject }
            val insertCols = fields.filterNot { autoPk && pkCols.contains(it.columnName()) }
            if (insertCols.isEmpty()) return@forEach

            val placeholders = insertCols.joinToString(", ") { "?" }
            val sql = "INSERT INTO $name (${insertCols.joinToString(", ") { it.columnName() }}) VALUES ($placeholders)"
            conn.prepareStatement(sql).use { ps ->
                insertCols.forEachIndexed { i, field -> ps.setSeedValue(i + 1, field) }
                ps.executeUpdate()
            }
        }
    }

    private fun PreparedStatement.setSeedValue(index: Int, field: JsonObject) {
        val affinity = field["affinity"]?.jsonPrimitive?.contentOrNull ?: "TEXT"
        val notNull = field["notNull"]?.jsonPrimitive?.booleanOrNull == true
        when (affinity) {
            "INTEGER" -> setLong(index, 1L)
            "REAL" -> setDouble(index, 1.0)
            "BLOB" -> setBytes(index, ByteArray(0))
            else -> setString(index, if (notNull) "seed" else null)
        }
    }

    // ------------------------------------------------------- SupportSQLiteDatabase 适配

    /**
     * 把 sqlite-jdbc 的 [Connection] 包成 Room 迁移代码认得的 [SupportSQLiteDatabase]。
     *
     * 只用动态代理，不引入 robolectric / mockito：迁移代码只调用 `execSQL` 与 `query`
     * 两个方法（见 `AgentDatabase.kt` 的 67 处 execSQL + 1 处 query），
     * 其余接口方法给安全的默认值即可，不需要真实现。
     */
    private fun proxyDatabase(conn: Connection): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            when (method.name) {
                "execSQL" -> {
                    val sql = args!![0] as String
                    @Suppress("UNCHECKED_CAST")
                    val bindArgs = args.getOrNull(1) as? Array<Any?>
                    if (bindArgs.isNullOrEmpty()) conn.exec(sql) else conn.exec(sql, bindArgs)
                    null
                }

                "query" -> {
                    val sql = args!![0] as String
                    @Suppress("UNCHECKED_CAST")
                    val bindArgs = args.getOrNull(1) as? Array<Any?>
                    proxyCursor(conn.rawQuery(sql, bindArgs))
                }

                "getVersion" -> conn.metaData.databaseMajorVersion
                "isOpen" -> !conn.isClosed
                "close" -> null // 连接由 withConnection 统一关闭，迁移不得关掉它
                "inTransaction" -> !conn.autoCommit
                "beginTransaction", "beginTransactionNonExclusive" -> conn.autoCommit = false
                "endTransaction" -> conn.autoCommit = true
                "setTransactionSuccessful" -> null
                "isReadOnly" -> false
                "toString" -> "MigrationSqliteTestProxy"
                "hashCode" -> System.identityHashCode(conn)
                "equals" -> false
                else -> defaultValue(method.returnType)
            }
        } as SupportSQLiteDatabase

    private fun proxyCursor(rs: ResultSet): android.database.Cursor =
        Proxy.newProxyInstance(
            android.database.Cursor::class.java.classLoader,
            arrayOf(android.database.Cursor::class.java)
        ) { _, method, args ->
            when (method.name) {
                "moveToNext" -> rs.next()
                "moveToFirst" -> rs.first()
                "moveToPosition" -> rs.absolute((args!![0] as Int) + 1)
                "getLong" -> rs.getLong((args!![0] as Int) + 1)
                "getInt" -> rs.getInt((args!![0] as Int) + 1)
                "getString" -> rs.getString((args!![0] as Int) + 1)
                "isNull" -> rs.getObject((args!![0] as Int) + 1) == null
                "getColumnCount" -> rs.metaData.columnCount
                "getColumnName" -> rs.metaData.getColumnName((args!![0] as Int) + 1)
                "getColumnIndex" -> (1..rs.metaData.columnCount)
                    .firstOrNull { rs.metaData.getColumnName(it) == args!![0] as String }
                    ?.minus(1) ?: -1

                "close" -> rs.close()
                "isClosed" -> rs.isClosed
                "getCount" -> 0 // 迁移代码不依赖总数；要总数请直接用 ResultSet
                "toString" -> "MigrationSqliteTestCursor"
                "hashCode" -> System.identityHashCode(rs)
                "equals" -> false
                else -> defaultValue(method.returnType)
            }
        } as android.database.Cursor

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Double.TYPE -> 0.0
        java.lang.Float.TYPE -> 0f
        java.lang.Character.TYPE -> ' '
        else -> null
    }

    // -------------------------------------------------------------- 连接与工具

    private fun <T> withConnection(block: (Connection) -> T): T {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
            return block(conn)
        }
    }

    private fun migrationOf(from: Int, to: Int): Migration {
        val found = AgentDatabase.MIGRATIONS.filterIsInstance<Migration>().firstOrNull {
            // Migration 的 startVersion / endVersion 是公开 API，比反射读私有字段稳
            it.startVersion == from && it.endVersion == to
        }
        return found ?: throw AssertionError("MIGRATIONS 里找不到 $from -> $to 的迁移")
    }

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.exec(sql: String, args: Array<Any?>) {
        prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v ->
                when (v) {
                    null -> ps.setObject(i + 1, null)
                    is Long -> ps.setLong(i + 1, v)
                    is Int -> ps.setInt(i + 1, v)
                    is Double -> ps.setDouble(i + 1, v)
                    is Float -> ps.setFloat(i + 1, v)
                    is Boolean -> ps.setBoolean(i + 1, v)
                    is ByteArray -> ps.setBytes(i + 1, v)
                    else -> ps.setString(i + 1, v.toString())
                }
            }
            ps.execute()
        }
    }

    private fun Connection.rawQuery(sql: String, args: Array<Any?>?): ResultSet {
        val ps = prepareStatement(sql)
        args?.forEachIndexed { i, v ->
            when (v) {
                null -> ps.setObject(i + 1, null)
                is Long -> ps.setLong(i + 1, v)
                is Int -> ps.setInt(i + 1, v)
                else -> ps.setString(i + 1, v.toString())
            }
        }
        return ps.executeQuery()
    }

    private fun Connection.query(sql: String, block: (ResultSet) -> Unit) {
        createStatement().use { st ->
            st.executeQuery(sql).use(block)
        }
    }

    private fun Connection.tableNames(): Set<String> {
        val out = mutableSetOf<String>()
        createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").use { rs ->
                while (rs.next()) out += rs.getString(1)
            }
        }
        return out
    }

    private fun Connection.columnsOf(table: String): Set<String> {
        val out = mutableSetOf<String>()
        createStatement().use { st ->
            st.executeQuery("PRAGMA table_info($table)").use { rs ->
                while (rs.next()) out += rs.getString("name")
            }
        }
        return out
    }

    private fun Connection.indexNamesOf(table: String): Set<String> {
        val out = mutableSetOf<String>()
        createStatement().use { st ->
            st.executeQuery("PRAGMA index_list($table)").use { rs ->
                while (rs.next()) {
                    val name = rs.getString("name")
                    // sqlite_autoindex_* 是 UNIQUE 约束自动建的，不属于 schema 导出里的显式索引
                    if (!name.startsWith("sqlite_autoindex_")) out += name
                }
            }
        }
        return out
    }

    private fun Connection.countOf(table: String): Int {
        createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM $table").use { rs ->
                return if (rs.next()) rs.getInt(1) else 0
            }
        }
    }

    // ---------------------------------------------------------- schema JSON 读法

    private fun JsonObject.entities(): List<JsonObject> =
        (this["entities"] as? kotlinx.serialization.json.JsonArray)
            ?.map { it.jsonObject }.orEmpty()

    private fun JsonObject.tableName(): String = this["tableName"]!!.jsonPrimitive.content
    private fun JsonObject.createSql(): String = this["createSql"]!!.jsonPrimitive.content

    private fun JsonObject.columnNames(): List<String> =
        (this["fields"] as? kotlinx.serialization.json.JsonArray)
            ?.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }.orEmpty()

    private fun JsonObject.columnName(): String = this["columnName"]!!.jsonPrimitive.content

    private fun JsonObject.indices(): List<JsonObject> =
        (this["indices"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonObject }.orEmpty()

    private fun JsonObject.indexNames(): List<String> =
        indices().mapNotNull { it["name"]?.jsonPrimitive?.contentOrNull }

    private fun JsonObject.indexCreateSql(): String = this["createSql"]!!.jsonPrimitive.content
}
