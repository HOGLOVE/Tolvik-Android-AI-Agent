package com.mobileagent.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Room 迁移链的静态检查。
 *
 * JVM 单测里没有 Android SQLite，跑不了真实升级，但能挡住真正会崩库的两类错误：
 * 1. 链上有缺口 → 老库升级时 Room 抛 "A migration from N to N+1 was required"；
 * 2. 声明的迁移版本与 [AgentDatabase] 的 `version` 不一致 → 新装与升级用户表结构分叉。
 */
class MigrationChainTest {

    private val pairs: List<Pair<Int, Int>> = AgentDatabase.MIGRATION_PAIRS

    @Test
    fun chainHasNoGaps() {
        val gaps = migrationChainGaps(pairs, AGENT_DATABASE_VERSION)
        assertTrue("迁移链缺口（缺 $gaps），老库升级会直接崩", gaps.isEmpty())
    }

    @Test
    fun chainEndsAtCurrentVersion() {
        assertEquals(
            "最后一个迁移的终点必须等于数据库 version，否则新装/升级用户表结构不一致",
            AGENT_DATABASE_VERSION,
            pairs.maxOf { it.second }
        )
    }

    @Test
    fun declaredPairCountMatchesMigrationCount() {
        // 版本对是手写清单，必须和真正注册的迁移数量一致，否则下面的检查会漏看
        assertEquals(
            "MIGRATION_PAIRS 与 MIGRATIONS 数量不一致：新增迁移时两处都要改",
            AgentDatabase.MIGRATIONS.size,
            pairs.size
        )
    }

    @Test
    fun everyMigrationIsForwardOnly() {
        // Room 不支持降级迁移；from >= to 的项会让升级路径原地打转
        pairs.forEach { (from, to) ->
            assertTrue("迁移 $from -> $to 不是向前迁移", to > from)
        }
    }

    @Test
    fun noDuplicateSourceVersion() {
        val duplicated = pairs.groupBy { it.first }.filterValues { it.size > 1 }.keys
        assertTrue("重复的迁移起点：$duplicated", duplicated.isEmpty())
    }

    @Test
    fun gapDetectorActuallyDetectsGaps() {
        // 反向验证检测器有效，否则上面几条 assertTrue(isEmpty) 可能是假绿
        assertEquals(listOf(2), migrationChainGaps(listOf(1 to 2, 3 to 4), targetVersion = 4))
    }
}
