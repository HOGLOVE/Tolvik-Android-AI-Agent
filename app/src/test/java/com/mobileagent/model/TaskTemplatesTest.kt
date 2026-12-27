package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B3 定时任务模板的纯函数测试。
 *
 * 覆盖三层：
 * 1. 模板清单自身的完整性（id 唯一、类型/调度取值合法、参数落在系统允许范围内）
 * 2. [TaskTemplate.applyTo] 的「覆盖配置 / 保留身份 / 重置执行痕迹」语义
 * 3. 与既有新建流程的兼容性（套用到空草稿 == 一条可直接保存的任务）
 */
class TaskTemplatesTest {

    private val now = 1_700_000_000_000L

    /** 空草稿：与 UI 里 newTask() 产出的形状一致。 */
    private fun blankTask() = ScheduledTaskEntity(
        title = "",
        type = TASK_TYPE_AI,
        payload = "",
        personaId = null,
        scheduleType = SCHEDULE_DAILY,
        hour = 8,
        minute = 0,
        intervalMinutes = 60,
        enabled = true,
        createdAt = now,
        updatedAt = now
    )

    @Test
    fun `template ids are unique and stable`() {
        val ids = TaskTemplates.ALL.map { it.id }
        assertEquals("模板 id 不能重复，否则 byId 取到哪个不确定", ids.size, ids.toSet().size)
        // 顺序即 UI 顺序，顺带钉住「列表不为空」
        assertTrue(TaskTemplates.ALL.isNotEmpty())
        assertEquals(TaskTemplates.DAILY_REMINDER, TaskTemplates.ALL.first())
    }

    @Test
    fun `byId finds every registered template and rejects unknown`() {
        TaskTemplates.ALL.forEach { template ->
            assertEquals(template, TaskTemplates.byId(template.id))
        }
        assertNull(TaskTemplates.byId("no-such-template"))
    }

    @Test
    fun `template schedule types are all supported by the scheduler`() {
        val supported = setOf(SCHEDULE_DAILY, SCHEDULE_WEEKLY, SCHEDULE_INTERVAL)
        TaskTemplates.ALL.forEach { template ->
            assertTrue(
                "模板 ${template.id} 的 scheduleType=${template.scheduleType} 不被调度器支持",
                template.scheduleType in supported
            )
        }
    }

    @Test
    fun `template task types are only ai or shell`() {
        val supported = setOf(TASK_TYPE_AI, TASK_TYPE_SHELL)
        TaskTemplates.ALL.forEach { template ->
            assertTrue(
                "模板 ${template.id} 的 type=${template.type} 不合法",
                template.type in supported
            )
        }
    }

    @Test
    fun `template time fields are within valid ranges`() {
        TaskTemplates.ALL.forEach { template ->
            assertTrue("${template.id} hour 越界", template.hour in 0..23)
            assertTrue("${template.id} minute 越界", template.minute in 0..59)
            assertTrue("${template.id} weekday 越界", template.weekday in 1..7)
            // 系统限制最短 15 分钟，模板不能给出比它更小的值
            assertTrue("${template.id} intervalMinutes 低于系统下限", template.intervalMinutes >= 15)
        }
    }

    @Test
    fun `interval template carries a non default interval`() {
        val intervalTemplates = TaskTemplates.ALL.filter { it.scheduleType == SCHEDULE_INTERVAL }
        assertTrue("至少应有一个按间隔执行的模板", intervalTemplates.isNotEmpty())
        intervalTemplates.forEach {
            assertTrue("${it.id} 走 interval 却没给 intervalMinutes", it.intervalMinutes != 60)
        }
    }

    @Test
    fun `applyTo overwrites configuration fields`() {
        val template = TaskTemplates.WEEKLY_REVIEW
        val applied = template.applyTo(blankTask(), "标题", "载荷", now)

        assertEquals("标题", applied.title)
        assertEquals(template.type, applied.type)
        assertEquals("载荷", applied.payload)
        assertEquals(template.scheduleType, applied.scheduleType)
        assertEquals(template.hour, applied.hour)
        assertEquals(template.minute, applied.minute)
        assertEquals(template.weekday, applied.weekday)
        assertEquals(template.intervalMinutes, applied.intervalMinutes)
        assertTrue("套用模板后应默认启用", applied.enabled)
    }

    @Test
    fun `applyTo keeps identity and clears run traces`() {
        val existing = blankTask().copy(
            id = 42L,
            createdAt = 1_000L,
            lastRunAt = 2_000L,
            lastResult = "旧结果",
            personaId = 7L,
            skillId = "old-skill",
            enabled = false
        )

        val applied = TaskTemplates.DAILY_DIGEST.applyTo(existing, "t", "p", now)

        assertEquals("套模板不能把已保存任务的 id 改掉", 42L, applied.id)
        assertEquals("createdAt 应保留原值", 1_000L, applied.createdAt)
        assertEquals("updatedAt 应刷新", now, applied.updatedAt)
        assertNull("旧执行时间必须清空，否则会显示成新配置的结果", applied.lastRunAt)
        assertNull("旧执行结果必须清空", applied.lastResult)
        assertNull("模板不猜助手，交给用户自己选", applied.personaId)
        assertNull("模板不猜技能，交给用户自己选", applied.skillId)
        assertTrue("套模板视为重新启用", applied.enabled)
    }

    @Test
    fun `applyTo fills createdAt when draft has none`() {
        val fresh = blankTask().copy(createdAt = 0L)
        val applied = TaskTemplates.DAILY_REMINDER.applyTo(fresh, "t", "p", now)
        assertEquals("空草稿套模板应补上创建时间", now, applied.createdAt)
    }

    @Test
    fun `every template produces a savable task`() {
        TaskTemplates.ALL.forEach { template ->
            val applied = template.applyTo(blankTask(), "标题-${template.id}", "载荷", now)
            assertTrue("${template.id} 套用后标题不能为空", applied.title.isNotBlank())
            assertTrue("${template.id} 套用后载荷不能为空", applied.payload.isNotBlank())
            assertTrue("${template.id} 套用后应可保存（createdAt 有值）", applied.createdAt > 0L)
            assertTrue("${template.id} 套用后 updatedAt 不能早于 createdAt", applied.updatedAt >= applied.createdAt)
        }
    }

    @Test
    fun `template resource ids are all distinct`() {
        val labelIds = TaskTemplates.ALL.map { it.labelRes }
        val payloadIds = TaskTemplates.ALL.map { it.payloadRes }
        assertEquals("标题资源 id 不能重复", labelIds.size, labelIds.toSet().size)
        assertEquals("载荷资源 id 不能重复", payloadIds.size, payloadIds.toSet().size)
        // 标题与载荷必须是不同的资源，否则界面上会把提示词当标题显示
        assertTrue("标题与载荷资源不应共用同一 id", labelIds.intersect(payloadIds.toSet()).isEmpty())
    }

    @Test
    fun `applyTo does not mutate the source task`() {
        val base = blankTask().copy(id = 5L, title = "原样")
        val applied = TaskTemplates.PERIODIC_CHECK.applyTo(base, "新标题", "新载荷", now)
        assertEquals("原对象必须保持不变（data class copy 语义）", "原样", base.title)
        assertEquals(5L, base.id)
        assertNotNull(applied)
        assertEquals("新标题", applied.title)
    }
}
