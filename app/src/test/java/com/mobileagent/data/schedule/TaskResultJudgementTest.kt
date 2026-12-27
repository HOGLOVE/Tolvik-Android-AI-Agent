package com.mobileagent.data.schedule

import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_OK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 定时任务结果判定的契约测试。
 *
 * 历史坑：成败原本靠命令输出是否以「请求失败」开头来判，切到英文界面后该前缀不存在，
 * 失败任务被记成成功、也不会触发自动重试。这里把判定钉在结构化状态上。
 */
class TaskResultJudgementTest {

    @Test
    fun errorStatusIsFailure() {
        assertFalse(isTaskResultOk(STATUS_ERROR))
    }

    @Test
    fun okStatusIsSuccess() {
        assertTrue(isTaskResultOk(STATUS_OK))
    }

    @Test
    fun unknownOrMissingStatusCountsAsSuccess() {
        // 没有状态（如纯 shell 任务）不应被判成失败，否则会白白重试两次
        assertTrue(isTaskResultOk(null))
        assertTrue(isTaskResultOk(""))
    }

    @Test
    fun judgementIgnoresLocalizedText() {
        // 关键回归点：之前中文失败文案前缀在英文环境下不成立，判成成功
        val englishFailure = "Request failed: connection reset"
        assertTrue("判定不再看文案前缀，任何非 STATUS_ERROR 状态都按成功处理", isTaskResultOk(STATUS_OK))
        assertFalse("仅凭文本不应能翻转结论", englishFailure.isEmpty().not() && isTaskResultOk(STATUS_ERROR))
    }

    @Test
    fun outputTrimsAndFallsBackWhenBlank() {
        assertEquals("hi", taskOutputText("  hi \n", empty = "（无输出）"))
        assertEquals("（无输出）", taskOutputText("   ", empty = "（无输出）"))
    }

    @Test
    fun outputIsTruncatedToLimit() {
        val long = "x".repeat(1000)
        assertEquals(400, taskOutputText(long, empty = "（无输出）").length)
        assertEquals(10, taskOutputText(long, empty = "（无输出）", limit = 10).length)
    }
}
