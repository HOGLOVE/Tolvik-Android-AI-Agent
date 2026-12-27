package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.mobileagent.model.Verbosity

class BrevityTest {

    @Test
    fun allLevelsProduceNonEmptyInstruction() {
        Verbosity.entries.forEach { level ->
            val text = Brevity.buildBrevityInstruction(level)
            assertTrue("$level 为空", text.isNotBlank())
        }
    }

    @Test
    fun conciseAsksForAnswerFirst() {
        val text = Brevity.buildBrevityInstruction(Verbosity.CONCISE)
        assertTrue(text.contains("结论先行"))
    }

    /** 1.23.90：第 4 条从「禁止过程旁白」收窄为「禁止无信息量的过程旁白」——空话仍禁。 */
    @Test
    fun conciseStillBansEmptyNarration() {
        val text = Brevity.buildBrevityInstruction(Verbosity.CONCISE)
        assertTrue("必须保留对空话的禁止", text.contains("过程旁白"))
        assertTrue("只禁无信息量的旁白", text.contains("无信息量"))
        assertTrue("空话示例要留着当反例", text.contains("已确认"))
        assertTrue("「让我想想」也该留着当反例", text.contains("让我想想"))
    }

    /**
     * 1.23.90 任务进度条（聊天界面第三层）：模型每轮要有一句带具体对象的进展说明，
     * 否则界面上只剩步骤条在动、看不到它正在做什么。
     */
    @Test
    fun everyLevelAsksForProgressStatement() {
        Verbosity.entries.forEach { level ->
            val text = Brevity.buildBrevityInstruction(level)
            assertTrue(
                "$level 缺少进展说明要求（需含「进展」或「现在做什么」）",
                text.contains("进展") || text.contains("现在做什么")
            )
            assertTrue("$level 的进展说明必须要求「现在做什么」这句话", text.contains("现在做什么"))
            assertTrue(
                "$level 的进展说明必须要求带上具体对象，否则又退化成空话",
                text.contains("带具体对象") || text.contains("带上具体对象")
            )
        }
    }

    /** 复杂任务先规划：三档都要提到 task 工具的 plan。 */
    @Test
    fun everyLevelAsksForTaskPlan() {
        Verbosity.entries.forEach { level ->
            val text = Brevity.buildBrevityInstruction(level)
            assertTrue("$level 缺少 task 工具要求", text.contains("task 工具"))
            assertTrue("$level 缺少 plan 步骤规划要求", text.contains("plan"))
        }
    }

    /** 进度推进：每完成一步要标 done，下一步标 in_progress——界面步骤条读的就是它。 */
    @Test
    fun everyLevelAsksForStepProgressMarking() {
        Verbosity.entries.forEach { level ->
            val text = Brevity.buildBrevityInstruction(level)
            assertTrue("$level 缺少标 done 的要求", text.contains("done"))
            assertTrue("$level 缺少标 in_progress 的要求", text.contains("in_progress"))
            assertTrue("$level 要说明进度条依赖标记", text.contains("进度"))
        }
    }

    /** 新增两条必须插在「推理」与「思考段语言」之间，保持「正文 → 思考 → 语言」的分组。 */
    @Test
    fun progressRulesSitBetweenReasoningAndThinkingLanguage() {
        Verbosity.entries.forEach { level ->
            val text = Brevity.buildBrevityInstruction(level)
            val reasoning = text.indexOf("推理与演算只走思考段")
            val taskPlan = text.indexOf("task 工具")
            val thinkingLanguage = text.indexOf("思考段同样使用用户提问的语言")
            assertTrue("$level 缺少推理段约束", reasoning >= 0)
            assertTrue("$level 缺少 task 规划条目", taskPlan >= 0)
            assertTrue("$level 缺少思考段语言约束", thinkingLanguage >= 0)
            assertTrue("$level 的 task 条目应在推理段之后: $reasoning -> $taskPlan", reasoning < taskPlan)
            assertTrue(
                "$level 的 task 条目应在思考段语言之前: $taskPlan -> $thinkingLanguage",
                taskPlan < thinkingLanguage
            )
        }
    }

    /** 文案会拼进 String.format 链路，裸 % 必须避免。 */
    @Test
    fun noBarePercentInInstructions() {
        Verbosity.entries.forEach { level ->
            val text = Brevity.buildBrevityInstruction(level)
            assertFalse("$level 出现裸 %: $text", text.contains("%"))
        }
    }

    @Test
    fun everyLevelOverridesPersonaOnConflict() {
        Verbosity.entries.forEach { level ->
            val text = Brevity.buildBrevityInstruction(level)
            assertTrue("$level 缺少冲突优先级声明", text.contains("以本条为先"))
        }
    }

    @Test
    fun everyLevelAsksThinkingInUserLanguage() {
        // 思考段语言约束：只约束正文时模型会切用英文思考，用户看不懂折叠里的推理
        Verbosity.entries.forEach { level ->
            val text = Brevity.buildBrevityInstruction(level)
            assertTrue("$level 缺少思考段语言约束", text.contains("思考段同样使用用户提问的语言"))
        }
    }

    @Test
    fun everyLevelKeepsReasoningOutOfBody() {
        Verbosity.entries.forEach { level ->
            val text = Brevity.buildBrevityInstruction(level)
            assertTrue("$level 缺少思考段不外泄约束", text.contains("推理与演算只走思考段"))
        }
    }

    @Test
    fun detailedDoesNotCapLength() {
        val text = Brevity.buildBrevityInstruction(Verbosity.DETAILED)
        assertFalse(text.contains("300 字"))
    }

    @Test
    fun fromNameFallsBackToNormal() {
        assertEquals(Verbosity.NORMAL, Verbosity.fromName(null))
        assertEquals(Verbosity.NORMAL, Verbosity.fromName(""))
        assertEquals(Verbosity.NORMAL, Verbosity.fromName("not-a-level"))
    }

    @Test
    fun fromNameRoundTripsEveryLevel() {
        Verbosity.entries.forEach { level ->
            assertEquals(level, Verbosity.fromName(level.name))
        }
    }
}
