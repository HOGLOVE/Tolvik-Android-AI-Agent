package com.mobileagent.data.db

import com.mobileagent.data.stats.TokenStats
import com.mobileagent.model.TokenStatArchiveEntity
import com.mobileagent.model.TokenStatEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.coroutines.Continuation

/**
 * [TokenStatDao.deleteSince] 及分组删除（[TokenStatDao.deleteByModel] /
 * [TokenStatDao.deleteByProviderKey]）的契约测试。
 *
 * 容器里没有 room-testing / Robolectric（红线：不新增依赖），起不了真实 SQLite，
 * 所以这里测三件事：
 *   1. DAO 源码上声明的 SQL 与参数名必须与 ViewModel 的调用方式一致。
 *      注：Room 的 @Query retention 是 BINARY，运行期反射拿不到（getAnnotation 返回
 *      null，实测 room-common 2.6.1），所以改为读 Daos.kt 源码文本取证；
 *      KSP 编译期本来就会校验 :since 与方法参数对得上，这里再兜一层「谓词必须是 >=」。
 *   2. suspend 方法签名必须真的存在且首参是 long（防误删/重命名后悄悄失配）；
 *   3. `createdAt >= since` 这条边界规则的行为：等于 since 的那一毫秒要删，早于它的
 *      必须留下 —— 用同语义的假 DAO 跑一遍，覆盖 deleteSince 与 since() 共用同一谓词。
 */
class TokenStatDaoDeleteSinceTest {

    private fun row(at: Long, id: Long) = TokenStatEntity(
        id = id,
        createdAt = at,
        providerId = "p",
        providerName = "P",
        model = "m",
        promptTokens = 1,
        completionTokens = 1
    )

    /** 与 [TokenStatDao] 同语义的内存假实现，用来跑边界行为。 */
    private class FakeDao(rows: MutableList<TokenStatEntity>) {
        val rows: MutableList<TokenStatEntity> = rows

        fun since(since: Long): List<TokenStatEntity> =
            rows.filter { it.createdAt >= since }.sortedByDescending { it.createdAt }

        fun deleteSince(since: Long): Int {
            val doomed = rows.filter { it.createdAt >= since }
            rows.removeAll(doomed)
            return doomed.size
        }

        /** 与 [TokenStatDao.deleteByProviderKey] 同语义：显示名优先、空名回退 id，且只删 [since] 以来。 */
        fun deleteByProviderKey(key: String, since: Long = 0L): Int {
            val doomed = rows.filter {
                it.createdAt >= since && (
                    (it.providerName == key && it.providerName != "") ||
                        (it.providerName == "" && it.providerId == key)
                    )
            }
            rows.removeAll(doomed)
            return doomed.size
        }

        /** 与 [TokenStatDao.deleteByModel] 同语义：精确匹配模型名，且只删 [since] 以来。 */
        fun deleteByModel(model: String, since: Long = 0L): Int {
            val doomed = rows.filter { it.createdAt >= since && it.model == model }
            rows.removeAll(doomed)
            return doomed.size
        }
    }

    /**
     * 按名字定位 DAO 上的 suspend 查询方法，并校验参数类型（含尾参 Continuation）。
     *
     * Kotlin 的 suspend 方法在 JVM 上的签名会多出尾参 Continuation，所以
     * [Class.getMethod] 按原始参数找会抛 NoSuchMethodException —— 必须带上它。
     * 真实参数个数 = [Class.getMethod] 期望的 [rawParams].size + 1。
     *
     * 分组删除方法带两个原始参数（分组键 + since 下界），单参方法只有 since，
     * 因此参数个数不能写死，要由调用方按实际签名声明。
     */
    private fun suspendDaoMethodExists(
        name: String,
        vararg rawParams: Class<*>
    ) {
        val found = TokenStatDao::class.java.declaredMethods.filter { method ->
            method.name == name &&
                method.parameterTypes.size == rawParams.size + 1 &&
                rawParams.withIndex().all { (i, p) ->
                    method.parameterTypes[i] == p ||
                        // Long 可能是原始类型 long 也可能是装箱 Long，两者都算匹配
                        (p == Long::class.javaPrimitiveType &&
                            method.parameterTypes[i] == Long::class.javaObjectType)
                } &&
                Continuation::class.java.isAssignableFrom(method.parameterTypes[rawParams.size])
        }
        assertEquals("DAO 上应有且仅有一个 suspend $name", 1L, found.size.toLong())
    }

    /**
     * 定位 `interface TokenStatDao` 所在的源文件并返回全文。
     * 拆分后 DAO 分散在 `data/db/` 多个文件里，逐个候选文件找接口声明，
     * 找不到就断言失败——不能静默返回空串，否则下面的 SQL 断言会失去意义。
     */
    private fun tokenStatDaoSource(): String {
        val dir = File("src/main/java/com/mobileagent/data/db")
        val candidates = dir.listFiles { f -> f.isFile && f.name.endsWith(".kt") }.orEmpty()
        assertTrue("DAO 源码目录不存在或为空：${dir.absolutePath}", candidates.isNotEmpty())
        val hit = candidates.firstOrNull { f ->
            f.readLines().any { Regex("""^interface\s+TokenStatDao\b""").containsMatchIn(it.trim()) }
        }
        assertTrue("应能在 data/db/*.kt 中找到 interface TokenStatDao，实际候选 ${candidates.size} 个", hit != null)
        return hit!!.readText()
    }

    /**
     * 从 Dao 源码里抠出方法上方那行 @Query 的 SQL。
     * 测试工作目录是 :app 模块根，Dao 源码在 src/main 下，直接读文本取证。
     * 1.23.50 起 DAO 按域拆成 `data/db/` 下多个文件，不再读死 `Daos.kt`：
     * 扫目录按接口名定位，接口再搬家也不影响本测试。
     */
    private fun querySqlOf(methodName: String): String {
        val lines = tokenStatDaoSource().lines()
        val idx = lines.indexOfFirst { it.contains("suspend fun $methodName(") }
        assertTrue("TokenStatDao 中应声明 suspend fun $methodName", idx >= 0)
        // @Query 不一定紧贴方法声明：多行 SQL 的注解形如
        //   @Query(
        //       "SELECT ..." +
        //           "OR ..."
        //   )
        //   suspend fun xxx(...)
        // 所以从方法往上找最近的 @Query，并把括号内所有字符串字面量拼起来。
        val annoIdx = (idx - 1 downTo 0).firstOrNull { lines[it].contains("@Query(") }
        assertTrue("方法上方应有 @Query 注解", annoIdx != null)
        // 括号配对而不是「找第一个 )」：@Query("DELETE ...") 单行写法里，
        // 行内就有 ")"，会把注解结束位置误判到同一行。
        var depth = 0
        var end = annoIdx!!
        var done = false
        while (end <= idx && !done) {
            lines[end].forEach { ch ->
                when (ch) {
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) done = true
                    }
                }
            }
            if (!done) end++
        }
        val block = lines.subList(annoIdx, end + 1).joinToString(" ")
        val sql = Regex("\"([^\"]*)\"").findAll(block)
            .joinToString("") { it.groupValues[1] }
            .trim()
        assertTrue("@Query SQL 不能为空", sql.isNotBlank())
        return sql
    }

    @Test
    fun deleteSinceQueryUsesInclusiveLowerBound() {
        suspendDaoMethodExists("deleteSince", Long::class.javaPrimitiveType!!)
        val sql = querySqlOf("deleteSince")

        assertEquals("DELETE FROM token_stats WHERE createdAt >= :since", sql)
        // 占位符名必须与方法唯一参数对得上（KSP 编译期就会校验，这里再兜一层）
        assertTrue(sql.contains(":since"))
    }

    @Test
    fun sinceQueryUsesSameInclusiveLowerBound() {
        // delete 与 re-fetch 复用同一谓词，边界行为必须一致
        suspendDaoMethodExists("since", Long::class.javaPrimitiveType!!)
        val sql = querySqlOf("since")

        assertTrue("since 查询应为 createdAt >= :since: $sql", sql.contains("WHERE createdAt >= :since"))
    }

    @Test
    fun deleteSinceRemovesBoundaryAndLaterRowsOnly() {
        val since = 1_000L
        val dao = FakeDao(
            mutableListOf(
                row(500, id = 1),      // 早于 since：必须留下
                row(999, id = 2),      // 差 1ms：必须留下
                row(since, id = 3),    // 正好等于 since：要删
                row(since + 1, id = 4),
                row(9_999, id = 5)
            )
        )

        val deleted = dao.deleteSince(since)

        assertEquals(3, deleted)
        assertEquals(listOf(1L, 2L), dao.rows.map { it.id }.sorted())
        // 用同一个 since 重取：delete 与 select 是同一条谓词，删掉的行不能再被 select 带回
        assertTrue(dao.since(since).isEmpty())
        // 换一个更早的下界再取：留下的正是 createdAt < since 的那两条（since 查询按时间倒序）
        assertEquals(listOf(2L, 1L), dao.since(400L).map { it.id })
    }

    @Test
    fun deleteSinceWithZeroDeletesEverything() {
        // range == ALL 时 since 为 0，等价于删整表
        val dao = FakeDao(
            mutableListOf(row(0, id = 1), row(1, id = 2), row(Long.MAX_VALUE / 2, id = 3))
        )

        assertEquals(3, dao.deleteSince(0))
        assertTrue(dao.rows.isEmpty())
        assertTrue(dao.since(0).isEmpty())
    }

    @Test
    fun deleteSinceOnEmptyTableDeletesNothing() {
        val dao = FakeDao(mutableListOf())

        assertEquals(0, dao.deleteSince(1_000L))
    }

    // ---------- 按分组删除（deleteByModel / deleteByProviderKey） ----------

    @Test
    fun deleteByModelQueryMatchesExactModelWithinRange() {
        suspendDaoMethodExists("deleteByModel", String::class.java, Long::class.javaPrimitiveType!!)
        val sql = querySqlOf("deleteByModel")

        assertEquals("DELETE FROM token_stats WHERE model = :model AND createdAt >= :since", sql)
    }

    @Test
    fun deleteByProviderKeyCoversBothNameAndIdFallback() {
        suspendDaoMethodExists("deleteByProviderKey", String::class.java, Long::class.javaPrimitiveType!!)
        val sql = querySqlOf("deleteByProviderKey")

        // 分组键是 providerName.ifBlank { providerId }：两个字段都要匹配到，
        // 只按其中一个字段删会漏掉另一半，界面表现为「删了但分组还在」。
        assertTrue("应按 providerName 匹配: $sql", sql.contains("providerName = :key"))
        assertTrue("应回退匹配 providerId: $sql", sql.contains("providerId = :key"))
        // 时间下界：分组行只覆盖当前范围，删的条件必须与读一致，
        // 否则会把范围外同一分组的旧记录连带删掉（不进存档 → 汇总凭空回退）。
        assertTrue("分组删除必须带 createdAt >= :since 下界: $sql", sql.contains("createdAt >= :since"))
    }

    @Test
    fun fakeGroupDeleteRemovesOnlyTargetGroup() {
        val dao = FakeDao(
            mutableListOf(
                row(1_000, id = 1).copy(model = "gpt-4o", providerName = "OpenAI", providerId = "openai"),
                row(2_000, id = 2).copy(model = "gpt-4o", providerName = "OpenAI", providerId = "openai"),
                row(3_000, id = 3).copy(model = "deepseek-chat", providerName = "DeepSeek", providerId = "ds"),
                // 显示名为空 → 分组键回退 providerId
                row(4_000, id = 4).copy(model = "gpt-4o", providerName = "", providerId = "OpenAI")
            )
        )

        // gpt-4o 共三条：id=1/2（providerName=OpenAI）+ id=4（providerName 空）
        assertEquals(3, dao.deleteByModel("gpt-4o"))
        assertEquals(listOf("deepseek-chat"), dao.rows.map { it.model }.sorted())

        // 只剩 deepseek 一条：按 providerName 命中
        assertEquals(1, dao.deleteByProviderKey("DeepSeek"))
        assertTrue(dao.rows.isEmpty())
    }

    @Test
    fun providerKeyFallsBackToProviderIdWhenNameBlank() {
        // 分组键 = providerName.ifBlank { providerId }：显示名为空时必须按 id 也能删到，
        // 否则界面上「删了分组还在」——这正是本次要修的 bug 形态。
        val dao = FakeDao(
            mutableListOf(
                row(1_000, id = 1).copy(providerName = "", providerId = "openai"),
                row(2_000, id = 2).copy(providerName = "OpenAI", providerId = "openai")
            )
        )

        assertEquals(1, dao.deleteByProviderKey("openai"))
        assertEquals(listOf("OpenAI"), dao.rows.map { it.providerName })

        assertEquals(1, dao.deleteByProviderKey("OpenAI"))
        assertTrue(dao.rows.isEmpty())
    }

    @Test
    fun fakeGroupDeleteLeavesRowsOutsideRangeUntouched() {
        // 本次修的 bug 形态：界面只显示「今日」的分组行，删除却打到了更早的记录。
        // 加了 createdAt >= since 下界后，更早的同分组记录必须原样留下。
        val dao = FakeDao(
            mutableListOf(
                row(1_000, id = 1).copy(model = "gpt-4o", providerName = "OpenAI", providerId = "openai"),
                row(9_000, id = 2).copy(model = "gpt-4o", providerName = "OpenAI", providerId = "openai"),
                row(2_000, id = 3).copy(model = "deepseek-chat", providerName = "DeepSeek", providerId = "ds")
            )
        )

        val since = 5_000L
        assertEquals("只应删掉范围内那条 gpt-4o", 1, dao.deleteByModel("gpt-4o", since))
        assertEquals(listOf(1L, 3L), dao.rows.map { it.id }.sorted())

        assertEquals("范围内的 DeepSeek 早于 since，删不到", 0, dao.deleteByProviderKey("DeepSeek", since))
        assertEquals(listOf(1L, 3L), dao.rows.map { it.id }.sorted())
    }

    @Test
    fun archiveCandidatesMatchGroupDeletePredicate() {
        // doomed（存档用）与 DAO 的删除条件必须同源：同一批行，不多也不少。
        val rows = listOf(
            row(1_000, id = 1).copy(model = "gpt-4o", providerName = "OpenAI", providerId = "openai"),
            row(6_000, id = 2).copy(model = "gpt-4o", providerName = "OpenAI", providerId = "openai"),
            row(9_000, id = 3).copy(model = "gpt-4o", providerName = "", providerId = "OpenAI"),
            row(9_500, id = 4).copy(model = "deepseek-chat", providerName = "DeepSeek", providerId = "ds")
        )
        val since = 5_000L

        val candidates = TokenStats.archiveCandidates(
            rows, since, TokenStatArchiveEntity.DIM_PROVIDER, "OpenAI"
        )
        assertEquals("空名回退 id 的那条也要算进 OpenAI 分组", listOf(2L, 3L), candidates.map { it.id })

        // 与假 DAO 实际删掉的行完全一致 → 存档不会虚高也不会回退
        val dao = FakeDao(rows.toMutableList())
        dao.deleteByProviderKey("OpenAI", since)
        assertEquals(dao.rows.map { it.id }.sorted(), rows.map { it.id } - candidates.map { it.id }.toSet())
    }

    @Test
    fun archiveCandidatesMatchModelDeletePredicate() {
        val rows = listOf(
            row(1_000, id = 1).copy(model = "gpt-4o"),
            row(6_000, id = 2).copy(model = "gpt-4o"),
            row(9_000, id = 3).copy(model = "")
        )
        val since = 5_000L

        val candidates = TokenStats.archiveCandidates(
            rows, since, TokenStatArchiveEntity.DIM_MODEL, "gpt-4o"
        )
        assertEquals(listOf(2L), candidates.map { it.id })

        val dao = FakeDao(rows.toMutableList())
        dao.deleteByModel("gpt-4o", since)
        assertEquals(listOf(1L, 3L), dao.rows.map { it.id }.sorted())
    }

    @Test
    fun fakeGroupDeleteSkipsEmptyModelDistinctly() {
        // 空模型名是独立分组（界面显示「未知模型」），删 `gpt-4o` 不能把它带走
        val dao = FakeDao(
            mutableListOf(
                row(1_000, id = 1).copy(model = "gpt-4o"),
                row(2_000, id = 2).copy(model = "")
            )
        )

        assertEquals(1, dao.deleteByModel("gpt-4o"))
        assertEquals(listOf(""), dao.rows.map { it.model })
    }

    @Test
    fun groupDeleteKeepsSummaryAndTrendButDropsGroup() {
        // 模拟 TokenStatsController.deleteGroup：顶部汇总与趋势图不扣被删分组的数，分组列表里该分组消失
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val day = 86_400_000L
        val now = 20 * day + 12 * 3_600_000L
        val since = TokenStats.rangeStart(com.mobileagent.data.stats.StatsRange.ALL, now)
        val live = listOf(
            row(now - 2 * day, id = 1).copy(providerName = "OpenAI", providerId = "openai", model = "gpt-4o", promptTokens = 10, completionTokens = 5),
            row(now - day, id = 2).copy(providerName = "", providerId = "OpenAI", model = "gpt-4o", promptTokens = 20, completionTokens = 7),
            row(now - day, id = 3).copy(providerName = "DeepSeek", providerId = "ds", model = "deepseek-chat", promptTokens = 3, completionTokens = 1)
        )
        // 早先删单条记录留下的完整存档（含 OpenAI 分组贡献）
        val oldDeleted = row(now - 3 * day, id = 4)
            .copy(providerName = "OpenAI", providerId = "openai", model = "gpt-4o", promptTokens = 100, completionTokens = 50)
        val archiveBefore = TokenStats.accumulateArchive(listOf(oldDeleted), utc)

        val summaryBefore = TokenStats.mergeSummary(TokenStats.summarize(live), TokenStats.summarizeArchived(archiveBefore))
        val seriesBefore = TokenStats.seriesWithArchive(live, archiveBefore, com.mobileagent.data.stats.StatsRange.ALL, now, utc)

        // 1. 被删记录只进 day/hour 存档（upsert 按主键整行替换）
        val doomed = TokenStats.archiveCandidates(live, since, TokenStatArchiveEntity.DIM_PROVIDER, "OpenAI")
        val incoming = TokenStats.totalsOnly(TokenStats.accumulateArchive(doomed, utc))
        assertTrue("totalsOnly 不应带出分组维度", incoming.all {
            it.dimension == TokenStatArchiveEntity.DIM_DAY || it.dimension == TokenStatArchiveEntity.DIM_HOUR
        })
        val merged = TokenStats.mergeArchive(archiveBefore, incoming)
        fun key(a: TokenStatArchiveEntity) = Triple(a.dimension, a.timeBucket, a.groupKey)
        val mergedKeys = merged.map { key(it) }.toSet()
        // 2. 删掉该分组的存档行；3. 删掉实时记录
        val archiveAfter = (archiveBefore.filterNot { key(it) in mergedKeys } + merged).filterNot {
            it.dimension == TokenStatArchiveEntity.DIM_PROVIDER && it.groupKey == "OpenAI" &&
                (it.timeBucket.toLongOrNull() ?: 0L) >= since
        }
        val doomedIds = doomed.map { it.id }.toSet()
        val liveAfter = live.filterNot { it.id in doomedIds }

        assertEquals(
            "顶部汇总不扣被删分组",
            summaryBefore,
            TokenStats.mergeSummary(TokenStats.summarize(liveAfter), TokenStats.summarizeArchived(archiveAfter))
        )
        assertEquals(
            "趋势图不扣被删分组",
            seriesBefore,
            TokenStats.seriesWithArchive(liveAfter, archiveAfter, com.mobileagent.data.stats.StatsRange.ALL, now, utc)
        )
        assertEquals(
            "被删分组从供应商列表消失（含历史存档部分）",
            listOf("DeepSeek"),
            TokenStats.groupByProviderWithArchive(liveAfter, archiveAfter).map { it.key }
        )
    }
}
