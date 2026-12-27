package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [nextAttempt] / [requestModels] 的契约测试。
 *
 * 这段逻辑从 [AgentRunner.run] 的 390 行循环里抽出来就是为了能这样测：
 * 「重试几次后换备用模型」「总预算怎么算」原本只能靠读代码推断。
 */
class RetryDecisionTest {

    private fun decide(
        attempt: Int,
        modelIndex: Int = 0,
        modelCount: Int = 2,
        totalRequests: Int = 1,
        maxRetries: Int = 2,
        maxTotalRequests: Int = 4
    ) = nextAttempt(attempt, modelIndex, modelCount, totalRequests, maxRetries, maxTotalRequests)

    @Test
    fun belowRetryLimitStaysOnSameModel() {
        assertEquals(RetryDecision.Retry(1), decide(attempt = 0))
        assertEquals(RetryDecision.Retry(2), decide(attempt = 1))
    }

    @Test
    fun retryExhaustedSwitchesToFallbackModel() {
        // attempt 已达 maxRetries 且还有备用模型 → 切下一个、计数归零
        assertEquals(RetryDecision.SwitchModel(modelIndex = 1, attempt = 0), decide(attempt = 2))
    }

    @Test
    fun noFallbackLeftGivesUp() {
        assertEquals(RetryDecision.GiveUp, decide(attempt = 2, modelIndex = 1, modelCount = 2))
        // 只配了主模型时也一样
        assertEquals(RetryDecision.GiveUp, decide(attempt = 2, modelCount = 1))
    }

    @Test
    fun budgetExhaustedBeatsEverythingElse() {
        // 已发满总预算：即便还没用完当前模型的重试次数，也不再发请求
        assertEquals(
            RetryDecision.BudgetExhausted,
            decide(attempt = 0, totalRequests = 4, maxTotalRequests = 4)
        )
    }

    @Test
    fun budgetCountsAllRequestsAcrossModels() {
        // 主模型用掉 2 次重试 + 备用模型 2 次，第 5 次就该被拦
        assertEquals(RetryDecision.Retry(1), decide(attempt = 0, totalRequests = 3, maxTotalRequests = 4))
        assertEquals(
            RetryDecision.BudgetExhausted,
            decide(attempt = 1, modelIndex = 1, totalRequests = 4, maxTotalRequests = 4)
        )
    }

    @Test
    fun requestModelsDeduplicatesAndDropsBlanks() {
        assertEquals(listOf("a", "b"), requestModels("a", "b"))
        // 备用模型与主模型相同：只请求一次，否则重试预算会被同一模型吃掉
        assertEquals(listOf("a"), requestModels("a", "a"))
        assertEquals(listOf("a"), requestModels("a", ""))
        assertEquals(listOf("a"), requestModels("a", "   "))
        assertEquals(emptyList<String>(), requestModels("", ""))
    }
}
