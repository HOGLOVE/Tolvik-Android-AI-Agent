package com.mobileagent

import com.mobileagent.agent.extension.isPluginSensitiveFile
import com.mobileagent.agent.tools.buildSkillPackageFromBytesChecked
import com.mobileagent.agent.tools.installSkillResources
import com.mobileagent.data.backup.BackupPayload
import com.mobileagent.data.backup.BackupSecrets
import com.mobileagent.data.backup.RestorePipeline
import com.mobileagent.data.db.MemoryDao
import com.mobileagent.data.repo.IngestAction
import com.mobileagent.data.repo.IngestDecision
import com.mobileagent.data.repo.MemoryRepository
import com.mobileagent.data.repo.TransactionRunner
import com.mobileagent.data.repo.normalizeMemory
import com.mobileagent.data.workspace.InternalWorkspace
import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillResource
import com.mobileagent.util.CacheCleaner
import com.mobileagent.util.resolveInside
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class AuditRound7RegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `RestorePipeline still reschedules in finally when applyNonDb throws`() = runBlocking {
        var rescheduled = false
        val pipeline = RestorePipeline(
            oldTaskIds = { listOf(1L, 2L) },
            applyData = { },
            cancelTasks = { },
            applyNonDb = { throw IllegalStateException("prefs boom") },
            reschedule = { rescheduled = true }
        )
        val result = runCatching { pipeline.run(BackupPayload(exportedAt = 1L)) }
        assertTrue(result.isFailure)
        assertTrue("reschedule() must run in finally even when applyNonDb fails", rescheduled)
    }

    @Test
    fun `BackupSecrets unredactJsonArrayHeaders handles s-prefixed mcp_servers`() {
        val original = """s:[{"id":"m1","headers":"Authorization: Bearer secret-123"}]"""
        val redacted = BackupSecrets.redactExtensions(mapOf("mcp_servers" to original))
        val masked = redacted["mcp_servers"]
        assertNotNull(masked)
        assertTrue(masked!!.startsWith("s:"))
        assertFalse(masked.contains("secret-123"))

        val restored = BackupSecrets.unredactExtensions(redacted)["mcp_servers"]
        assertNotNull(restored)
        assertTrue(restored!!.startsWith("s:"))
        assertTrue(restored.contains("\"headers\":\"\""))
        assertFalse(restored.contains(BackupSecrets.MASK))
    }

    @Test
    fun `MemoryRepository add deduplicates only active rows within same persona scope`() = runBlocking {
        val dao = InMemoryDaoForRound7()
        val repo = MemoryRepository(dao)

        val disabledGlobal = dao.insert(
            MemoryEntity(
                content = "喜欢深色主题",
                normalized = normalizeMemory("喜欢深色主题"),
                category = MEMORY_FACT,
                enabled = false,
                personaId = null,
                createdAt = 1000L,
                updatedAt = 1000L
            )
        )
        assertTrue(disabledGlobal > 0L)

        // 停用记录不应阻止重新添加
        val activeGlobal = repo.add("喜欢深色主题", personaId = null)
        assertNotNull(activeGlobal)

        // 同作用域活跃重复应拦截
        assertNull(repo.add("喜欢深色主题", personaId = null))

        // 不同助手作用域互不拦截
        val persona1 = repo.add("喜欢深色主题", personaId = 10L)
        assertNotNull(persona1)
        assertNull(repo.add("喜欢深色主题", personaId = 10L))
    }

    @Test
    fun `MemoryRepository applyIngest does not allow persona MERGE or SUPERSEDE to mutate global memory`() = runBlocking {
        val dao = InMemoryDaoForRound7()
        val repo = MemoryRepository(dao)
        val globalId = dao.insert(
            MemoryEntity(
                content = "全局事实：公司名 A",
                normalized = normalizeMemory("全局事实：公司名 A"),
                category = MEMORY_FACT,
                personaId = null,
                createdAt = 1000L,
                updatedAt = 1000L
            )
        )

        val mergeDecision = IngestDecision(
            action = IngestAction.MERGE,
            targetId = globalId,
            content = "助手私密事实：公司名 B",
            category = MEMORY_FACT,
            confidence = 90
        )
        val createdId = repo.applyIngest(mergeDecision, personaId = 42L)
        assertNotNull(createdId)
        assertTrue(createdId != globalId)

        val globalAfter = dao.all().first { it.id == globalId }
        assertEquals("全局事实：公司名 A", globalAfter.content)
        assertNull(globalAfter.supersededBy)
    }

    @Test
    fun `CacheCleaner does not follow symlinks outside cache root`() {
        val cacheRoot = tmp.newFolder("cache")
        val externalDir = tmp.newFolder("outside")
        val externalFile = File(externalDir, "precious.txt").apply { writeText("do-not-delete") }
        val link = File(cacheRoot, "escape-link")
        Files.createSymbolicLink(link.toPath(), externalDir.toPath())

        assertEquals(0L, CacheCleaner.totalBytes(listOf(cacheRoot)))
        CacheCleaner.clear(listOf(cacheRoot))

        assertTrue("External file behind symlink must not be deleted", externalFile.exists())
        assertFalse("Symlink itself should be unlinked", Files.isSymbolicLink(link.toPath()))
    }

    @Test
    fun `InternalWorkspace atomic write writes content and leaves no temp files`() {
        val root = tmp.newFolder("ws")
        val ws = InternalWorkspace(root)
        assertTrue(ws.write("sub/hello.txt", "world-123").isSuccess)
        assertEquals("world-123", File(root, "sub/hello.txt").readText())
        val leftoverTmp = File(root, "sub").listFiles().orEmpty().filter { it.name.contains(".tmp.") }
        assertTrue("No temp files should remain: $leftoverTmp", leftoverTmp.isEmpty())
    }

    @Test
    fun `PluginTools re-importing resource-less skill cleans up old resource directory`() {
        val filesDir = tmp.newFolder("files")
        installSkillResources(
            filesDir,
            listOf(SkillResource("scripts/old.sh", "echo old")),
            "demo_skill"
        )
        val oldScript = File(filesDir, "skills/demo_skill/scripts/old.sh")
        assertTrue(oldScript.exists())

        val existing = listOf(
            SkillConfig(
                id = "s1",
                name = "Demo Skill",
                content = "old",
                resources = listOf(SkillResource("scripts/old.sh", "echo old")),
                resourceDirName = "demo_skill"
            )
        )
        val md = "---\nname: Demo Skill\ndescription: updated\n---\nNew body without resources\n"
        val res = buildSkillPackageFromBytesChecked(
            bytes = md.toByteArray(Charsets.UTF_8),
            fileName = "SKILL.md",
            filesDir = filesDir,
            existingSkills = existing
        )
        assertTrue(res.isSuccess)
        assertFalse("Old skill script should be removed when re-imported without resources", oldScript.exists())
    }

    @Test
    fun `canonicalized plugin path blocks kv secure dot traversal`() {
        val pluginDir = tmp.newFolder("plugin_dir")
        val secureFile = File(pluginDir, "kv.secure").apply { writeText("secret") }
        val resolved = resolveInside(pluginDir, "kv.secure/.")
        assertNotNull(resolved)
        val canonicalRel = resolved!!.canonicalFile.relativeTo(pluginDir.canonicalFile).path.replace(File.separatorChar, '/')
        assertEquals("kv.secure", canonicalRel)
        assertTrue(isPluginSensitiveFile(canonicalRel))
        assertTrue(secureFile.exists())
    }

    @Test
    fun `MemoryRepository disable and delete execute inside transactionRunner`() = runBlocking {
        val dao = InMemoryDaoForRound7()
        var txCount = 0
        val countingTx = object : TransactionRunner {
            override suspend fun <T> run(block: suspend () -> T): T {
                txCount++
                return block()
            }
        }
        val repo = MemoryRepository(dao, transactionRunner = countingTx)
        val id = dao.insert(
            MemoryEntity(
                content = "待停用记忆",
                normalized = normalizeMemory("待停用记忆"),
                category = MEMORY_FACT,
                createdAt = 1000L,
                updatedAt = 1000L
            )
        )
        assertTrue(repo.disable(id))
        repo.delete(id)
        assertEquals(2, txCount)
        assertTrue(dao.all().isEmpty())
    }

    private class InMemoryDaoForRound7 : MemoryDao {
        private val rows = mutableListOf<MemoryEntity>()
        private var nextId = 1L

        override fun observeAll(): Flow<List<MemoryEntity>> = flowOf(rows.toList())
        override suspend fun all(): List<MemoryEntity> = rows.toList()
        override suspend fun countByNormalizedContent(key: String): Int = rows.count { it.normalized == key }
        override suspend fun countActiveByNormalizedContent(key: String, personaId: Long?): Int =
            rows.count { it.normalized == key && it.enabled && it.supersededBy == null && it.personaId == personaId }
        override suspend fun clear() = rows.clear()
        override suspend fun enabled(): List<MemoryEntity> = rows.filter { it.enabled }
        override suspend fun insert(memory: MemoryEntity): Long {
            val id = if (memory.id > 0L) memory.id else nextId++
            rows += memory.copy(id = id)
            return id
        }
        override suspend fun insertAll(memories: List<MemoryEntity>) { memories.forEach { insert(it) } }
        override suspend fun update(memory: MemoryEntity) {
            val idx = rows.indexOfFirst { it.id == memory.id }
            if (idx >= 0) rows[idx] = memory
        }
        override suspend fun updateEmbeddingIfContentMatches(
            id: Long, content: String, embedding: String, embeddingDim: Int, embeddingModel: String, now: Long
        ): Int = 0
        override suspend fun mergeIfCurrent(
            id: Long, expectedContent: String, expectedUpdatedAt: Long, content: String, normalized: String,
            updatedAt: Long, confidence: Int, embedding: String, embeddingDim: Int, embeddingModel: String,
            expiresAt: Long?, now: Long, personaId: Long?
        ): Int {
            val idx = rows.indexOfFirst { it.id == id }
            if (idx < 0) return 0
            val cur = rows[idx]
            if (cur.content != expectedContent || cur.updatedAt != expectedUpdatedAt ||
                !cur.enabled || cur.supersededBy != null || cur.personaId != personaId
            ) return 0
            rows[idx] = cur.copy(content = content, normalized = normalized, updatedAt = updatedAt, confidence = confidence)
            return 1
        }
        override suspend fun supersedeIfCurrent(
            id: Long, expectedContent: String, expectedUpdatedAt: Long, newId: Long,
            updatedAt: Long, now: Long, personaId: Long?
        ): Int {
            val idx = rows.indexOfFirst { it.id == id }
            if (idx < 0) return 0
            val cur = rows[idx]
            if (cur.content != expectedContent || cur.updatedAt != expectedUpdatedAt ||
                !cur.enabled || cur.supersededBy != null || cur.personaId != personaId
            ) return 0
            rows[idx] = cur.copy(supersededBy = newId, updatedAt = updatedAt)
            return 1
        }
        override suspend fun findById(id: Long): MemoryEntity? = all().firstOrNull { it.id == id }

    override suspend fun delete(id: Long) { rows.removeAll { it.id == id } }
        override suspend fun bumpUsage(ids: List<Long>, now: Long) = Unit
        override suspend fun promoteToGlobal(ids: List<Long>, now: Long) = Unit
        override suspend fun setExpiresAt(ids: List<Long>, expiresAt: Long) = Unit
    }
}
