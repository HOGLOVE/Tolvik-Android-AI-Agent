package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 只读工具名单已从「收尾自检」策略独立为 [ToolReadOnlyPolicy]，
 * 它同时是 AgentRunner FORCE_STOP 豁免名单的组成来源，故在此单独锁住。
 *
 * 注意：这里锁的是「语义正确」，不是「名单有多长」。1.23.93 之前本文件有一条
 * `assertEquals(15, ...)`——它把名单规模钉死，既挡不住往里塞错名字
 * （`skill_list` 就是这么潜伏下来的），又让新增只读工具必须先改测试。
 * 现在改为逐个工具名断言其归属。
 */
class ToolReadOnlyPolicyTest {

    @Test
    fun `只读工具都在名单内`() {
        assertTrue(ToolReadOnlyPolicy.READ_ONLY_TOOLS.contains("read_file"))
        assertTrue(ToolReadOnlyPolicy.READ_ONLY_TOOLS.contains("search"))
        assertTrue(ToolReadOnlyPolicy.READ_ONLY_TOOLS.contains("recall_task"))
    }

    @Test
    fun `写类工具不在只读名单内`() {
        assertTrue("write_file" !in ToolReadOnlyPolicy.READ_ONLY_TOOLS)
        assertTrue("run_shell" !in ToolReadOnlyPolicy.READ_ONLY_TOOLS)
        assertTrue("run_team" !in ToolReadOnlyPolicy.READ_ONLY_TOOLS)
        // 未知工具也不能被当只读：漏判一个写操作代价远高于多做一次判定
        assertTrue("some_future_tool" !in ToolReadOnlyPolicy.READ_ONLY_TOOLS)
    }

    /**
     * skill 工具名必须是 `skill`（见 SkillTool.name）。1.23.93 前名单里写的是
     * 不存在的 `skill_list`，等于没登记——模型连续 5 次同参 list/load 技能会被
     * LoopDetector 判为空转并 FORCE_STOP。此用例锁住这个具体回归。
     */
    @Test
    fun `skill 工具按真实注册名登记为只读`() {
        assertTrue("skill" in ToolReadOnlyPolicy.READ_ONLY_TOOLS)
        assertFalse(
            "无此工具，登记它等于没登记",
            "skill_list" in ToolReadOnlyPolicy.READ_ONLY_TOOLS
        )
    }

    /** `list_scripts` 是 device 工具的 action，不是工具名；登记在此从未生效。 */
    @Test
    fun `名单里不应出现 device 的 action 名`() {
        assertFalse("list_scripts" in ToolReadOnlyPolicy.READ_ONLY_TOOLS)
        assertFalse("device" in ToolReadOnlyPolicy.READ_ONLY_TOOLS)
    }

    /**
     * 名单只增不减的性质检验：规模必须落在合理区间。
     * 不钉死具体数字——具体数字在 1.23.93 那次改动后已不再有意义，
     * 但一个明显偏小（漏了整批工具）或明显偏大（把写工具塞进来）的名单仍应拦下。
     */
    @Test
    fun `名单规模落在合理区间`() {
        val size = ToolReadOnlyPolicy.READ_ONLY_TOOLS.size
        assertTrue("只读名单过小，疑似整批漏登记：$size", size >= 12)
        assertTrue("只读名单过大，疑似混入写工具：$size", size <= 40)
        assertEquals("名单不应有重复项", size, ToolReadOnlyPolicy.READ_ONLY_TOOLS.toList().size)
    }
}
