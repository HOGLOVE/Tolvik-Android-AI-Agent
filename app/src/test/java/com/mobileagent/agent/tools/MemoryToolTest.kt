package com.mobileagent.agent.tools

import com.mobileagent.agent.RunScope
import com.mobileagent.agent.RunScopeElement
import com.mobileagent.data.db.MemoryDao
import com.mobileagent.data.repo.MemoryRepository
import com.mobileagent.data.repo.normalizeMemory
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.PERSONA_MEMORY_GLOBAL_ONLY
import com.mobileagent.model.PERSONA_MEMORY_OFF
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-9：MemoryTool 分池 / 越权 / 软删 / 链指针 四连。 */
class MemoryToolTest {

    private fun tool(repo: MemoryRepository, personaId: Long?) =
        MemoryTool(repo, activePersonaId = { personaId })

    private fun args(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        pairs.forEach { (k, v) -> put(k, v) }
    }

    @Test
    fun `add 写入当前助手池而不是全局池`() = runTest {
        val dao = FakeMemoryDao()
        val tool = tool(MemoryRepository(dao), 7L)

        tool.invoke(args("action" to "add", "content" to "项目用 Kotlin 编写"))

        assertEquals(7L, dao.snapshot().single().personaId)
    }

    @Test
    fun `默认助手 add 落全局池`() = runTest {
        val dao = FakeMemoryDao()
        // activePersonaId 的 -1 约定：默认助手没有实体，记忆落全局池。
        tool(MemoryRepository(dao), -1L)
            .invoke(args("action" to "add", "content" to "用户偏好深色主题"))

        assertNull(dao.snapshot().single().personaId)
    }

    @Test
    fun `list 不返回其它助手的记忆`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "全局：项目版本 1.21.36", personaId = null),
                entity(2, "助手7：我的偏好", personaId = 7L),
                entity(3, "助手9：别人的偏好", personaId = 9L),
            )
        )

        val out = tool(MemoryRepository(dao), 7L).invoke(args("action" to "list"))

        assertTrue(out.text.contains("全局：项目版本"))
        assertTrue(out.text.contains("助手7：我的偏好"))
        assertFalse(out.text.contains("助手9：别人的偏好"))
    }

    @Test
    fun `remove 软失效保留正文且不再出现在 list`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(5, "过时的版本号 1.20.0", personaId = 7L)))
        val tool = tool(MemoryRepository(dao), 7L)

        val removed = tool.invoke(args("action" to "remove", "id" to "5"))

        assertFalse(removed.isError)
        val row = dao.snapshot().single()
        assertFalse("应只置 enabled=false，行要留着供记忆页恢复", row.enabled)
        assertEquals("过时的版本号 1.20.0", row.content)
        assertTrue(tool.invoke(args("action" to "list")).text.contains("暂无记忆"))
    }

    @Test
    fun `remove 清理两端 supersededBy 指针`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                // 1 被 2 取代，2 自身已指向 3
                entity(1, "旧版本 1.20.0", personaId = 7L, supersededBy = 2L),
                entity(2, "中间版本 1.21.0", personaId = 7L, supersededBy = 3L),
                entity(3, "新版本 1.21.36", personaId = 7L),
            )
        )

        tool(MemoryRepository(dao), 7L).invoke(args("action" to "remove", "id" to "2"))

        val byId = dao.snapshot().associateBy { it.id }
        assertNull("自身指针要清", byId.getValue(2L).supersededBy)
        assertFalse(byId.getValue(2L).enabled)
        assertNull("指向它的旧条指针要清", byId.getValue(1L).supersededBy)
        assertEquals(3L, byId.getValue(3L).id)
    }

    // P2-11①：Kotlin 侧与 SQL 侧共用「删除全部空白再小写」的口径。
    @Test
    fun `normalizeMemory 删除全部空白后再比对`() {
        assertEquals(normalizeMemory("A  B"), normalizeMemory("AB"))
        assertEquals(normalizeMemory("a\tb"), normalizeMemory("ab"))
        assertEquals(normalizeMemory("a\nb"), normalizeMemory("a b"))
        assertEquals(normalizeMemory("  Hello   WORLD "), "helloworld")
    }

    @Test
    fun `add 挡住空白变体的重复写入`() = runTest {
        val dao = FakeMemoryDao()
        val tool = tool(MemoryRepository(dao), 7L)

        tool.invoke(args("action" to "add", "content" to "项目用 Kotlin 编写"))
        val second = tool.invoke(args("action" to "add", "content" to "项目用Kotlin 编写"))

        assertTrue(second.text.contains("已存在相同记忆"))
        assertEquals(1, dao.snapshot().size)
    }

    // ---------------------------------------------------------------- delete / prune hard

    @Test
    fun `delete 不给 ids 直接拒绝`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "项目用 Kotlin", personaId = 7L)))

        val out = tool(MemoryRepository(dao), 7L).invoke(args("action" to "delete"))

        assertTrue(out.isError)
        assertEquals(1, dao.snapshot().size)
    }

    @Test
    fun `delete 物理删除行`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "过时结论", personaId = 7L)))

        val out = tool(MemoryRepository(dao), 7L).invoke(args("action" to "delete", "ids" to "1"))

        assertFalse(out.isError)
        assertTrue("物理删除后库里不能留行", dao.snapshot().isEmpty())
        assertTrue(out.text.contains("不可恢复"))
    }

    @Test
    fun `delete 能删已停用条目`() = runTest {
        val dao = FakeMemoryDao(
            listOf(entity(1, "已停用的旧结论", personaId = 7L, enabled = false))
        )

        val out = tool(MemoryRepository(dao), 7L).invoke(args("action" to "delete", "ids" to "1"))

        assertFalse(out.isError)
        assertTrue(dao.snapshot().isEmpty())
    }

    @Test
    fun `delete 允许删置顶条目`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "置顶的偏好", personaId = 7L, pinned = true)))

        val out = tool(MemoryRepository(dao), 7L).invoke(args("action" to "delete", "ids" to "1"))

        assertFalse(out.isError)
        assertTrue("1.23.47 用户明确允许删置顶", dao.snapshot().isEmpty())
        assertTrue(out.text.contains("置顶 1 条"))
    }

    @Test
    fun `delete 不碰其它助手的记忆`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "助手9的偏好", personaId = 9L)))

        val out = tool(MemoryRepository(dao), 7L).invoke(args("action" to "delete", "ids" to "1"))

        assertTrue(out.isError)
        assertEquals(1, dao.snapshot().size)
    }

    @Test
    fun `delete 超过单次上限整次拒绝`() = runTest {
        val dao = FakeMemoryDao((1L..60L).map { entity(it, "记忆 $it", personaId = 7L) })
        val ids = (1L..51L).joinToString(",")

        val out = tool(MemoryRepository(dao), 7L).invoke(args("action" to "delete", "ids" to ids))

        assertTrue(out.isError)
        assertEquals("整次拒绝，一条都不能删", 60, dao.snapshot().size)
    }

    @Test
    fun `prune hard 物理删除并覆盖已停用与已过期`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "旧结论 A", personaId = 7L, enabled = false),
                entity(2, "旧结论 B", personaId = 7L, expiresAt = 1000L),
                entity(3, "仍在用 C", personaId = 7L),
            )
        )

        val out = tool(MemoryRepository(dao), 7L)
            .invoke(args("action" to "prune", "category" to MEMORY_OTHER, "hard" to "true"))

        assertFalse(out.isError)
        assertTrue("hard 要把停用/过期/在用的命中条目都真删", dao.snapshot().isEmpty())
        assertTrue(out.text.contains("不可恢复"))
    }

    @Test
    fun `prune 默认仍是软失效`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "低置信旧结论", personaId = 7L)))

        val out = tool(MemoryRepository(dao), 7L)
            .invoke(args("action" to "prune", "category" to MEMORY_OTHER))

        assertFalse(out.isError)
        val row = dao.snapshot().single()
        assertFalse("不传 hard 时只能停用", row.enabled)
        assertEquals("低置信旧结论", row.content)
    }

    @Test
    fun `needsConfirmation 只在物理删除时为 true`() = runTest {
        val memoryTool = tool(MemoryRepository(FakeMemoryDao()), 7L)

        assertTrue(memoryTool.needsConfirmation(args("action" to "delete", "ids" to "1")))
        assertTrue(memoryTool.needsConfirmation(args("action" to "prune", "hard" to "true")))
        assertFalse(memoryTool.needsConfirmation(args("action" to "prune")))
        assertFalse(memoryTool.needsConfirmation(args("action" to "remove", "id" to "1")))
        assertFalse(memoryTool.needsConfirmation(args("action" to "list")))
    }

    @Test
    fun `preview 列出将删除的正文`() = runTest {
        val dao = FakeMemoryDao(
            listOf(entity(1, "旧结论：版本 1.20.0", personaId = 7L, pinned = true))
        )

        val text = tool(MemoryRepository(dao), 7L)
            .preview(args("action" to "delete", "ids" to "1"))

        assertNotNull(text)
        assertTrue(text!!.contains("旧结论：版本 1.20.0"))
        assertTrue(text.contains("置顶"))
        assertTrue(text.contains("不可恢复"))
    }

    @Test
    fun `delete 只清冲突指针不连带停用对端`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "冲突项 A", personaId = 7L, conflictWith = 2L),
                entity(2, "冲突项 B", personaId = 7L),
            )
        )

        tool(MemoryRepository(dao), 7L).invoke(args("action" to "delete", "ids" to "2"))

        val remain = dao.snapshot().single()
        assertNull("冲突指针要清", remain.conflictWith)
        assertTrue("冲突对端本身仍有效，不该被连带停用", remain.enabled)
    }

    @Test
    fun `list all 不列出其它助手的记忆`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "全局记忆", personaId = null),
                entity(2, "助手7的停用记忆", personaId = 7L, enabled = false),
                entity(3, "助手9的记忆", personaId = 9L),
            )
        )

        val out = tool(MemoryRepository(dao), 7L).invoke(args("action" to "list", "all" to "true"))

        assertTrue(out.text.contains("全局记忆"))
        assertTrue(out.text.contains("助手7的停用记忆"))
        assertFalse("all 只表示含停用，不是跨助手", out.text.contains("助手9的记忆"))
    }

    @Test
    fun `delete 删掉新版本不会让旧版本复活`() = runTest {
        // A 被 B 取代（A.enabled 仍为 true，靠 supersededBy 挡住注入）。
        // 删掉 B 时若只清 A 的 supersededBy，A 会重新进入召回池——旧结论复活。
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "旧结论：版本 1.20.0", personaId = 7L, supersededBy = 2L),
                entity(2, "新结论：版本 1.23.47", personaId = 7L),
            )
        )
        val repo = MemoryRepository(dao)

        tool(repo, 7L).invoke(args("action" to "delete", "ids" to "2"))

        val old = dao.snapshot().single()
        assertNull("指针要清，不能留悬空引用", old.supersededBy)
        assertFalse("被推翻过的旧结论不能因删除新版本而复活", old.enabled)
        assertTrue("召回池里不能再出现旧结论", repo.enabledFor(7L).isEmpty())
    }

    @Test
    fun `remove 停用新版本不会让旧版本复活`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "旧结论：版本 1.20.0", personaId = 7L, supersededBy = 2L),
                entity(2, "新结论：版本 1.23.47", personaId = 7L),
            )
        )
        val repo = MemoryRepository(dao)

        tool(repo, 7L).invoke(args("action" to "remove", "id" to "2"))

        assertFalse("软停用同理：旧结论不能复活", dao.snapshot().first { it.id == 1L }.enabled)
        assertTrue(repo.enabledFor(7L).isEmpty())
    }

    @Test
    fun `ids 接受 JSON 数组而不是只认字符串`() = runTest {
        // 模型常按直觉传 [1,2]，而 schema 写的是 string；两种都必须能解析，
        // 否则确认弹窗放行后 invoke 才抛异常，白点一次「允许」。
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "旧结论 A", personaId = 7L),
                entity(2, "旧结论 B", personaId = 7L),
                entity(3, "保留 C", personaId = 7L, enabled = false),
            )
        )
        val body = buildJsonObject {
            put("action", "delete")
            put("ids", kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive(1))
                add(kotlinx.serialization.json.JsonPrimitive(2))
            })
        }

        val out = tool(MemoryRepository(dao), 7L).invoke(body)

        assertFalse(out.text, out.isError)
        assertEquals(listOf(3L), dao.snapshot().map { it.id })
    }

    // ---- P1：助手归属随 run 走（场景④：跑着的时候切助手） ----

    /**
     * run 跑着的时候用户切到另一个助手，正在跑的任务必须仍写自己的助手池。
     * 改前读的是全局闭包，会在切走之后把记忆写进新助手名下。
     */
    @Test
    fun `run 内 add 落启动助手池，不受全局切换影响`() = runTest {
        val dao = FakeMemoryDao()
        var globalActivePersona: Long? = 7L
        val tool = MemoryTool(MemoryRepository(dao), activePersonaId = { globalActivePersona })

        withContext(RunScopeElement(RunScope(1L, personaId = 7L))) {
            globalActivePersona = 9L // 用户在 run 期间切助手
            tool.invoke(args("action" to "add", "content" to "run 内写入的记忆"))
        }

        assertEquals(7L, dao.snapshot().single().personaId)
    }

    /** 非 run 上下文（插件桥 / 直调）行为不变：仍按全局助手写。 */
    @Test
    fun `run 之外的直调仍按全局助手写入`() = runTest {
        val dao = FakeMemoryDao()
        val tool = MemoryTool(MemoryRepository(dao), activePersonaId = { 9L })

        tool.invoke(args("action" to "add", "content" to "run 外写入的记忆"))

        assertEquals(9L, dao.snapshot().single().personaId)
    }

    // ------------------------------------------------------------ audit

    @Test
    fun `audit 只统计有效条目并分类列出 id`() = runTest {
        val now = System.currentTimeMillis()
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "已过期：旧版本 1.20.0", expiresAt = now - 1000L),
                entity(2, "从未使用：某结论"),
                entity(3, "低置信：猜的", confidence = 20),
                entity(4, "有冲突：两个口径", conflictWith = 9L),
                entity(5, "正常且常用", useCount = 5, confidence = 90),
                // 已停用/被取代的不计入：它们已不在召回池，算进「该清理」会虚增数字。
                entity(6, "已停用", enabled = false),
                entity(7, "被取代", supersededBy = 5L),
            )
        )

        val out = tool(MemoryRepository(dao), null).invoke(args("action" to "audit"))

        assertFalse(out.isError)
        assertTrue("有效条目应是 5 条（1-5）", out.text.contains("有效 5 条"))
        assertTrue("应提示已停用/被取代 2 条不计入", out.text.contains("另有已停用/被取代 2 条"))
        assertTrue(out.text.contains("已过期：1 条"))
        assertTrue(out.text.contains("低置信（<40）：1 条"))
        assertTrue(out.text.contains("待确认冲突：1 条"))
    }

    @Test
    fun `audit 的 days 只统计超过 N 天未更新的条目`() = runTest {
        val now = System.currentTimeMillis()
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "很久没更新", updatedAt = now - 100L * 86_400_000L),
                entity(2, "刚更新过", updatedAt = now - 1L * 86_400_000L),
            )
        )

        val out = tool(MemoryRepository(dao), null)
            .invoke(args("action" to "audit", "days" to "30"))

        assertFalse(out.isError)
        assertTrue("只有 id=1 超过 30 天", out.text.contains("超过 30 天未更新：1 条"))
    }

    @Test
    fun `audit 空库不报错`() = runTest {
        val out = tool(MemoryRepository(FakeMemoryDao()), null).invoke(args("action" to "audit"))
        assertFalse(out.isError)
        assertTrue(out.text.contains("暂无记忆"))
    }

    // ------------------------------------------------------------ expire

    @Test
    fun `expire 按 days 设置过期且不刷新 updatedAt`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "可能还有用但不该永久占位", updatedAt = 5000L)))
        val tool = tool(MemoryRepository(dao), null)

        val out = tool.invoke(args("action" to "expire", "ids" to "1", "days" to "7"))

        assertFalse(out.isError)
        val row = dao.snapshot().single()
        assertNotNull("应写入过期时间", row.expiresAt)
        assertTrue("过期时间应在 7 天后", row.expiresAt!! > System.currentTimeMillis())
        // 关键：治理动作不能改 updatedAt，否则条目会从「待清理」档消失。
        assertEquals("updatedAt 必须保持原值", 5000L, row.updatedAt)
    }

    @Test
    fun `expire clear 取消过期写 0`() = runTest {
        val dao = FakeMemoryDao(
            listOf(entity(1, "原本会过期", expiresAt = System.currentTimeMillis() + 86_400_000L))
        )
        val tool = tool(MemoryRepository(dao), null)

        val out = tool.invoke(args("action" to "expire", "ids" to "1", "clear" to "true"))

        assertFalse(out.isError)
        assertEquals("clear 应写 0（召回侧视 0 为永不过期）", 0L, dao.snapshot().single().expiresAt)
    }

    @Test
    fun `expire 缺少 days 与 clear 时报错`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "内容")))
        val out = tool(MemoryRepository(dao), null).invoke(args("action" to "expire", "ids" to "1"))

        assertTrue(out.isError)
        assertTrue(out.text.contains("days"))
        assertEquals("报错时不得改动数据", null, dao.snapshot().single().expiresAt)
    }

    @Test
    fun `expire 同时给 clear 与 days 时报错`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "内容")))
        val out = tool(MemoryRepository(dao), null)
            .invoke(args("action" to "expire", "ids" to "1", "clear" to "true", "days" to "3"))

        assertTrue(out.isError)
        assertTrue(out.text.contains("不能同时"))
    }

    @Test
    fun `expire 不动其它助手的记忆`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "我的", personaId = 7L),
                entity(2, "别人的", personaId = 9L),
            )
        )

        val out = tool(MemoryRepository(dao), 7L).invoke(args("action" to "expire", "ids" to "1,2", "days" to "5"))

        assertFalse(out.isError)
        val byId = dao.snapshot().associateBy { it.id }
        assertNotNull("本助手的要设置", byId.getValue(1L).expiresAt)
        assertNull("其它助手的不能被改动", byId.getValue(2L).expiresAt)
        assertTrue("返回里要说明未找到 2", out.text.contains("未找到"))
    }

    @Test
    fun `expire 超过单次上限时拒绝`() = runTest {
        val ids = (1L..MemoryTool.MAX_HARD_DELETE + 1L).joinToString(",")
        val out = tool(MemoryRepository(FakeMemoryDao()), null)
            .invoke(args("action" to "expire", "ids" to ids, "days" to "5"))

        assertTrue(out.isError)
        assertTrue(out.text.contains("单次最多"))
    }

    // ------------------------------------------------------------ dedupe

    @Test
    fun `dedupe 找出归一化相同与包含关系的重复`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "项目使用 Kotlin 编写"),
                entity(2, "项目使用  Kotlin   编写"),   // 空白差异，归一后相同
                entity(3, "完全无关的另一条记忆"),
            )
        )

        val out = tool(MemoryRepository(dao), null).invoke(args("action" to "dedupe"))

        assertFalse(out.isError)
        assertTrue(out.text.contains("1 组重复候选"))
        assertTrue(out.text.contains("[1]"))
        assertTrue(out.text.contains("[2]"))
        assertFalse("无关条目不该进重复组", out.text.contains("[3]"))
    }

    @Test
    fun `dedupe 只报告不删除`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "重复的内容在这里"),
                entity(2, "重复的内容在这里"),
            )
        )

        val before = dao.snapshot()
        tool(MemoryRepository(dao), null).invoke(args("action" to "dedupe"))

        assertEquals("dedupe 不得删除任何条目", before.size, dao.snapshot().size)
        assertEquals(before.map { it.content }, dao.snapshot().map { it.content })
    }

    @Test
    fun `dedupe 忽略已停用与被取代的条目`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "同一条内容"),
                entity(2, "同一条内容", enabled = false),
                entity(3, "同一条内容", supersededBy = 1L),
            )
        )

        val out = tool(MemoryRepository(dao), null).invoke(args("action" to "dedupe"))

        assertTrue("只剩 1 条有效，无需查重", out.text.contains("不足 2 条"))
    }

    @Test
    fun `dedupe 无重复时明确说明`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "第一条完全不同的记忆"),
                entity(2, "第二条也是完全不同的"),
            )
        )

        val out = tool(MemoryRepository(dao), null).invoke(args("action" to "dedupe"))

        assertFalse(out.isError)
        assertTrue(out.text.contains("未发现重复候选"))
    }
}

/** 1.23.102：export 全量导出与 list offset 分页。独立类，自带 helper，不依赖 MemoryToolTest 类内私有方法。 */
class MemoryToolExportPaginationTest {
    private fun tool(repo: MemoryRepository, personaId: Long?) =
        MemoryTool(repo, activePersonaId = { personaId })
    private fun args(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        pairs.forEach { (k, v) -> put(k, v) }
    }

    @Test
    fun `list offset 分页可遍历超过 300 条的记忆库`() = runTest {
        val seed = (1..350L).map { entity(it, "记忆 $it") }
        val tool = tool(MemoryRepository(FakeMemoryDao(seed)), null)

        val page1 = tool.invoke(args("action" to "list", "limit" to "300", "offset" to "0"))
        val page2 = tool.invoke(args("action" to "list", "limit" to "300", "offset" to "300"))

        assertFalse(page1.isError)
        assertTrue(page1.text.contains("共 350 条"))
        assertTrue(page2.text.contains("记忆 301"))
        assertTrue(page2.text.contains("记忆 350"))
        assertFalse("第二页不应再出现第一条", page2.text.contains("记忆 1 —"))
    }

    @Test
    fun `export 导出全字段含已停用并写入指定文件`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "有效记忆", personaId = 7L),
                entity(2, "已停用记忆", personaId = 7L, enabled = false),
            )
        )
        var writtenPath: String? = null
        var writtenContent: String? = null
        val tool = MemoryTool(
            MemoryRepository(dao),
            activePersonaId = { 7L },
            writeExport = { path, content ->
                writtenPath = path
                writtenContent = content
                Result.success(Unit)
            }
        )

        val out = tool.invoke(args("action" to "export", "path" to "backup.json"))

        assertFalse(out.isError)
        assertEquals("backup.json", writtenPath)
        val json = Json.parseToJsonElement(writtenContent!!) as JsonObject
        assertEquals(2, json["count"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, json["memories"]!!.jsonArray.size)
        // 已停用条目必须进备份，否则回滚后状态不一致
        val texts = json["memories"]!!.jsonArray.joinToString { it.toString() }
        assertTrue(texts.contains("已停用记忆"))
        assertTrue(texts.contains("\"enabled\":false"))
    }

    @Test
    fun `export 未注入写入器时明确报错而不崩溃`() = runTest {
        val tool = tool(MemoryRepository(FakeMemoryDao()), null)
        val out = tool.invoke(args("action" to "export"))
        assertTrue(out.isError)
        assertTrue(out.text.contains("未注入导出写入器"))
    }

    @Test
    fun `关闭记忆策略时 list 返回关闭提示且 add 拒绝写入`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1L, "全局记忆", personaId = null),
                entity(2L, "助手记忆", personaId = 7L)
            )
        )
        val repo = MemoryRepository(dao)
        val offTool = MemoryTool(repo, activePersonaId = { 7L }, personaMemoryMode = { PERSONA_MEMORY_OFF })

        val listRes = offTool.invoke(args("action" to "list"))
        assertFalse(listRes.isError)
        assertTrue(listRes.text.contains("已关闭记忆"))

        // 即使 all=true 或 stats 也不能绕过 off 策略读出记忆
        val listAllRes = offTool.invoke(args("action" to "list", "all" to "true"))
        assertTrue(listAllRes.text.contains("已关闭记忆"))
        val statsRes = offTool.invoke(args("action" to "stats"))
        assertFalse(statsRes.text.contains("全局记忆"))
        assertFalse(statsRes.text.contains("助手记忆"))

        val addRes = offTool.invoke(args("action" to "add", "content" to "尝试写入"))
        assertTrue(addRes.isError)
        assertEquals(2, dao.snapshot().size)

        // 仅全局模式：add 屏蔽专属写入，list(all=true) 不暴露专属记忆
        val globalTool = MemoryTool(repo, activePersonaId = { 7L }, personaMemoryMode = { PERSONA_MEMORY_GLOBAL_ONLY })
        assertTrue(globalTool.invoke(args("action" to "add", "content" to "尝试写专属")).isError)
        val globalList = globalTool.invoke(args("action" to "list", "all" to "true"))
        assertTrue(globalList.text.contains("全局记忆"))
        assertFalse(globalList.text.contains("助手记忆"))

        // update / remove 在 off 模式下必须拦截；在 global_only 模式下禁止改写/停用专属记忆
        assertTrue(offTool.invoke(args("action" to "update", "id" to "1", "content" to "改写")).isError)
        assertTrue(offTool.invoke(args("action" to "remove", "id" to "1")).isError)
        assertTrue(globalTool.invoke(args("action" to "update", "id" to "2", "content" to "改写专属")).isError)
        assertTrue(globalTool.invoke(args("action" to "remove", "id" to "2")).isError)
    }

    @Test
    fun `仅全局记忆策略只返回全局条目并屏蔽专属条目`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1L, "全局记忆", personaId = null),
                entity(2L, "助手专属记忆", personaId = 7L)
            )
        )
        val repo = MemoryRepository(dao)
        val items = repo.enabledFor(7L, PERSONA_MEMORY_GLOBAL_ONLY)
        assertEquals(listOf(1L), items.map { it.id })
        assertTrue(repo.enabledFor(7L, PERSONA_MEMORY_OFF).isEmpty())
    }

    @Test
    fun `update 与 remove 禁止跨助手修改或停用其它助手的专属记忆`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1L, "全局记忆", personaId = null),
                entity(2L, "助手7专属", personaId = 7L),
                entity(3L, "助手9专属", personaId = 9L)
            )
        )
        val repo = MemoryRepository(dao)
        val tool7 = MemoryTool(repo, activePersonaId = { 7L })

        val upd = tool7.invoke(args("action" to "update", "id" to "3", "content" to "越权篡改"))
        assertTrue(upd.isError)
        assertEquals("助手9专属", dao.snapshot().first { it.id == 3L }.content)

        val rem = tool7.invoke(args("action" to "remove", "id" to "3"))
        assertTrue(rem.isError)
        assertTrue(dao.snapshot().first { it.id == 3L }.enabled)
    }


    @Test
    fun `expire 拒绝超过上限的天数并保持原值不变`() = runTest {
        val dao = FakeMemoryDao(listOf(MemoryEntity(id = 1L, category = MEMORY_OTHER, content = "测试记忆", createdAt = 1_000L, updatedAt = 1_000L)))
        val t = tool(MemoryRepository(dao), null)

        val result = t.invoke(args("action" to "expire", "ids" to "1", "days" to (MemoryTool.MAX_EXPIRE_DAYS + 1).toString()))

        assertTrue(result.isError)
        assertNull(dao.findById(1L)?.expiresAt)
    }
}

private fun entity(
    id: Long,
    content: String,
    personaId: Long? = null,
    enabled: Boolean = true,
    supersededBy: Long? = null,
    conflictWith: Long? = null,
    pinned: Boolean = false,
    expiresAt: Long? = null,
    useCount: Int = 0,
    confidence: Int = 100,
    updatedAt: Long = 1000L,
) = MemoryEntity(
    id = id,
    content = content,
    normalized = normalizeMemory(content),
    category = MEMORY_OTHER,
    pinned = pinned,
    enabled = enabled,
    personaId = personaId,
    createdAt = 1000L,
    updatedAt = updatedAt,
    expiresAt = expiresAt,
    supersededBy = supersededBy,
    conflictWith = conflictWith,
    useCount = useCount,
    confidence = confidence,
)

private class FakeMemoryDao(seed: List<MemoryEntity> = emptyList()) : MemoryDao {
    private val rows = seed.toMutableList()
    private var nextId = (seed.maxOfOrNull { it.id } ?: 0L) + 1L

    fun snapshot(): List<MemoryEntity> = rows.toList()

    override fun observeAll(): Flow<List<MemoryEntity>> = flow { emit(rows.toList()) }

    override suspend fun all(): List<MemoryEntity> = rows.toList()

    override suspend fun countByNormalizedContent(key: String): Int =
        rows.count { it.normalized == key }

    override suspend fun countActiveByNormalizedContent(key: String, personaId: Long?): Int =
        rows.count { it.normalized == key && it.enabled && it.supersededBy == null && it.personaId == personaId }

    override suspend fun clear() = rows.clear()

    override suspend fun enabled(): List<MemoryEntity> = rows.filter { it.enabled }

    override suspend fun insert(memory: MemoryEntity): Long {
        val id = if (memory.id != 0L) memory.id else nextId++
        rows += memory.copy(id = id)
        return id
    }

    override suspend fun insertAll(memories: List<MemoryEntity>) {
        memories.forEach { insert(it) }
    }

    override suspend fun update(memory: MemoryEntity) {
        val i = rows.indexOfFirst { it.id == memory.id }
        if (i >= 0) rows[i] = memory
    }

    override suspend fun updateEmbeddingIfContentMatches(
        id: Long, content: String, embedding: String, embeddingDim: Int, embeddingModel: String, now: Long
    ): Int {
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) return 0
        val current = rows[index]
        if (current.content != content || !current.enabled || current.supersededBy != null ||
            (current.expiresAt != null && current.expiresAt > 0L && current.expiresAt <= now)
        ) return 0
        rows[index] = current.copy(
            embedding = embedding,
            embeddingDim = embeddingDim,
            embeddingModel = embeddingModel
        )
        return 1
    }

    override suspend fun mergeIfCurrent(
        id: Long, expectedContent: String, expectedUpdatedAt: Long, content: String, normalized: String,
        updatedAt: Long, confidence: Int, embedding: String, embeddingDim: Int, embeddingModel: String,
        expiresAt: Long?, now: Long, personaId: Long?
    ): Int {
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) return 0
        val current = rows[index]
        if (current.content != expectedContent || current.updatedAt != expectedUpdatedAt ||
            !current.enabled || current.supersededBy != null ||
            (current.expiresAt != null && current.expiresAt > 0L && current.expiresAt <= now) ||
            (current.personaId != personaId)
        ) return 0
        rows[index] = current.copy(
            content = content, normalized = normalized, updatedAt = updatedAt, confidence = confidence,
            embedding = embedding, embeddingDim = embeddingDim, embeddingModel = embeddingModel,
            expiresAt = expiresAt
        )
        return 1
    }

    override suspend fun supersedeIfCurrent(
        id: Long, expectedContent: String, expectedUpdatedAt: Long, newId: Long,
        updatedAt: Long, now: Long, personaId: Long?
    ): Int {
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) return 0
        val current = rows[index]
        if (current.content != expectedContent || current.updatedAt != expectedUpdatedAt ||
            !current.enabled || current.supersededBy != null ||
            (current.expiresAt != null && current.expiresAt > 0L && current.expiresAt <= now) ||
            (current.personaId != personaId)
        ) return 0
        rows[index] = current.copy(supersededBy = newId, updatedAt = updatedAt)
        return 1
    }

    override suspend fun findById(id: Long): MemoryEntity? = all().firstOrNull { it.id == id }

    override suspend fun delete(id: Long) {
        rows.removeAll { it.id == id }
    }

    override suspend fun bumpUsage(ids: List<Long>, now: Long) {
        ids.forEach { id ->
            val i = rows.indexOfFirst { it.id == id }
            if (i >= 0) rows[i] = rows[i].copy(useCount = rows[i].useCount + 1, lastUsedAt = now)
        }
    }

    override suspend fun promoteToGlobal(ids: List<Long>, now: Long) {
        ids.forEach { id ->
            val i = rows.indexOfFirst { it.id == id }
            if (i >= 0) rows[i] = rows[i].copy(personaId = null, updatedAt = now)
        }
    }

    // 与真实 DAO 对齐：只改 expiresAt，不碰 updatedAt（否则「待清理」判据会失真）。
    override suspend fun setExpiresAt(ids: List<Long>, expiresAt: Long) {
        ids.forEach { id ->
            val i = rows.indexOfFirst { it.id == id }
            if (i >= 0) rows[i] = rows[i].copy(expiresAt = expiresAt)
        }
    }
}
