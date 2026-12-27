package com.mobileagent.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 设置首页四 Tab 的选中状态必须「活过」子页往返（1.23.70 修复回归）。
 *
 * 缺陷现象：从设置里进任何一个子页（外观 / 日志 / 关于 …），返回后都跳回「通用」。
 * 根因：`selectedTab` 用 `remember { mutableIntStateOf(0) }`——子页入栈时设置首页离开组合，
 * 它的 remember 槽随之丢弃；出栈回组合时按初值重建，于是永远回到 index 0。
 * 修法：换成 `rememberSaveable`，状态进 SavedStateRegistry，出栈恢复原值。
 *
 * 本测试是源码级守卫：Compose 状态恢复要靠 Compose 测试规则 / 仪器测试才能跑到，
 * 本仓库测试源集没有 compose-ui-test 依赖，故按既有惯例（见 ToolOutputGeneralityTest）
 * 直接读源码断言写法。写法被改回 remember 时这里会红。
 */
class SettingsTabStateTest {

    private val screen: File by lazy {
        // 测试工作目录是 :app 模块根
        File("src/main/java/com/mobileagent/ui/settings/SettingsScreen.kt").also {
            assertTrue("找不到设置页源码: ${it.absolutePath}", it.isFile)
        }
    }

    @Test
    fun `Tab 选中状态用 rememberSaveable 托住`() {
        val code = screen.readText()
        val decl = Regex("""var\s+selectedTab\s+by\s+([A-Za-z]+)\s*\{""").find(code)
        assertTrue("SettingsScreen 里找不到 selectedTab 的声明，正则失效了？", decl != null)
        assertEquals(
            "selectedTab 必须用 rememberSaveable，否则从子页返回会重置回「通用」",
            "rememberSaveable",
            decl!!.groupValues[1]
        )
    }
}
