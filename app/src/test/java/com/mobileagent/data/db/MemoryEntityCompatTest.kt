package com.mobileagent.data.db

import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_SOURCE_MANUAL
import com.mobileagent.data.repo.normalizeMemory
import com.mobileagent.model.MemoryEntity
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Room v23 记忆结构迁移的静态护栏。
 *
 * JVM 单测里没有 Android SQLite，跑不了真实 ALTER TABLE，但能挡住三类真会出事的错误：
 * 1. 新列在 Kotlin 侧漏了默认值 → 升级后的旧行读出来是 0/空串，检索与展示直接错；
 * 2. 旧备份 JSON（没有新字段）解码失败 → 用户回滚备份时丢记忆；
 * 3. 版本号声明与迁移终点不一致 → 新装与升级用户表结构分叉。
 */
class MemoryEntityCompatTest {
    private val compatJson = Json { ignoreUnknownKeys = true }

    /** 迁移里每条新列都带 `NOT NULL DEFAULT`，对应的 Kotlin 默认值必须一致。 */
    @Test
    fun `new memory columns have migrate-safe defaults`() {
        val memory = MemoryEntity(content = "内容", category = MEMORY_FACT, createdAt = 0L, updatedAt = 0L)

        assertEquals(MEMORY_SOURCE_MANUAL, memory.source)
        assertEquals(100, memory.confidence)
        assertEquals(0, memory.useCount)
        assertEquals(0L, memory.lastUsedAt)
        assertEquals("", memory.keywords)
        assertNull(memory.expiresAt)
        assertNull(memory.supersededBy)
        assertNull(memory.conflictWith)
    }

    /** 迁移加了列但实体忘了加字段，Room 的 schema 校验会在启动时直接崩。 */
    @Test
    fun `all v23 columns exist on the entity`() {
        val names = MemoryEntity::class.java.declaredFields.map { it.name }.toSet()

        listOf(
            "source", "confidence", "useCount", "lastUsedAt", "keywords", "supersededBy", "conflictWith"
        ).forEach { field ->
            assertEquals("实体缺字段 $field（迁移加列与实体字段必须同步）", true, field in names)
        }
    }

    /** 备份不 bump BACKUP_VERSION，靠 ignoreUnknownKeys + 默认值兼容旧包。 */
    @Test
    fun `legacy backup json without v23 fields still decodes`() {
        val legacy = """
            {"id":7,"content":"用户偏好深色主题","category":"pref","pinned":true,
             "enabled":true,"personaId":null,"createdAt":10,"updatedAt":20}
        """.trimIndent()

        val decoded = compatJson.decodeFromString<MemoryEntity>(legacy)

        assertEquals(7L, decoded.id)
        assertEquals("旧备份必须还能导入", "用户偏好深色主题", decoded.content)
        assertEquals("新字段应落到安全默认值", 100, decoded.confidence)
        assertEquals(MEMORY_SOURCE_MANUAL, decoded.source)
    }

    @Test
    fun `database version matches migration tail`() {
        // 不写死版本号：断「常量 == 迁移链尾」+「链尾这一对是连续递增」。
        // 原写法 assertEquals(33, ...) 在 P2① 升 34 时漏改，直到 P2② 跑全量回归才暴露。
        val lastPair = AgentDatabase.MIGRATION_PAIRS.last()
        assertEquals(lastPair.second, AGENT_DATABASE_VERSION)
        assertEquals(lastPair.first + 1, lastPair.second)
    }

    @Test
    fun `normalized shadow column defaults to empty for legacy rows`() {
        // v25 新列的 DEFAULT ''：反序列化/漏填路径拿到的都是空串，
        // 空串参与不了去重（不会误判重复），但也不会让插入失败。
        val decoded = Json.decodeFromString<MemoryEntity>(
            """{"content":"旧记忆","category":"fact","createdAt":1,"updatedAt":1}"""
        )
        assertEquals("", decoded.normalized)
    }

    @Test
    fun `normalizeMemory collapses every whitespace codepoint the old SQL missed`() {
        // P2-13 实测：下列码点在旧实现里「Kotlin 删、SQL 不删」，因此可绕过去重。
        // 改成影子列后只有 normalizeMemory 一个实现，逐一断言它们都被删干净。
        val cps = listOf(
            0x0B, 0x0C, 0x1C, 0x1D, 0x1E, 0x1F, 0x85,
            0x1680, 0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005,
            0x2006, 0x2007, 0x2008, 0x2009, 0x200A,
            0x2028, 0x2029, 0x202F, 0x205F, 0xA0, 0x3000,
        )
        cps.forEach { cp ->
            val ch = cp.toChar()
            // 注意参数顺序：三个 String 会匹配 assertEquals(message, expected, actual)
            assertEquals("码点 U+%04X 应被删除".format(cp), "ab", normalizeMemory("a${ch}b"))
        }
    }
}
