package com.mobileagent.data.backup

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 恢复整流程的编排测试：顺序、失败短路、旧任务保留语义。
 * 这些性质此前只能靠读代码保证（事务回滚、提前取消会停摆），现在有回归网。
 */
class RestorePipelineTest {

    private class Recorder {
        val steps = mutableListOf<String>()
    }

    private fun pipeline(
        rec: Recorder,
        oldIds: List<Long> = listOf(1L, 2L),
        failAtData: Boolean = false,
        failAtNonDb: Boolean = false,
        tasksAfterRestore: List<Pair<Long, Boolean>> = listOf(7L to true, 8L to false)
    ): RestorePipeline {
        var dataApplied = false
        return RestorePipeline(
            oldTaskIds = {
                rec.steps += "oldTaskIds"
                oldIds
            },
            applyData = {
                rec.steps += "applyData"
                if (failAtData) error("db boom") else dataApplied = true
            },
            cancelTasks = { ids ->
                rec.steps += "cancel:$ids"
            },
            applyNonDb = {
                rec.steps += "applyNonDb"
                assertTrue("非 DB 副作用必须在事务提交之后", dataApplied)
                if (failAtNonDb) error("ext boom")
            },
            reschedule = {
                rec.steps += "reschedule"
                tasksAfterRestore.filter { it.second }.forEach { rec.steps += "enqueue:${it.first}" }
            }
        )
    }

    @Test
    fun `正常恢复按固定顺序执行且只排程已启用的任务`() = runTest {
        val rec = Recorder()
        pipeline(rec).run(BackupPayload())

        assertEquals(
            listOf(
                "oldTaskIds",
                "applyData",
                "cancel:[1, 2]",
                "applyNonDb",
                "reschedule",
                "enqueue:7"
            ),
            rec.steps
        )
    }

    @Test
    fun `DB 事务失败时取消旧任务与非 DB 副作用都不执行`() = runTest {
        val rec = Recorder()
        val boom = runCatching { pipeline(rec, failAtData = true).run(BackupPayload()) }

        assertTrue(boom.isFailure)
        assertEquals(listOf("oldTaskIds", "applyData"), rec.steps)
        assertTrue("旧任务不能被提前取消，否则恢复失败即全场停摆", rec.steps.none { it.startsWith("cancel") })
    }

    @Test
    fun `非 DB 副作用失败时不影响已提交的数据与排程前的取消`() = runTest {
        val rec = Recorder()
        val boom = runCatching { pipeline(rec, failAtNonDb = true).run(BackupPayload()) }

        assertTrue(boom.isFailure)
        assertEquals(listOf("oldTaskIds", "applyData", "cancel:[1, 2]", "applyNonDb", "reschedule", "enqueue:7"), rec.steps)
    }

    @Test
    fun `没有旧任务时取消步骤拿到空列表且不炸`() = runTest {
        val rec = Recorder()
        pipeline(rec, oldIds = emptyList(), tasksAfterRestore = emptyList()).run(BackupPayload())

        assertEquals(listOf("oldTaskIds", "applyData", "cancel:[]", "applyNonDb", "reschedule"), rec.steps)
    }
}
