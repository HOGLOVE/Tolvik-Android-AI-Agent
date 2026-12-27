package com.mobileagent.ui.chat.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobileagent.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 输入栏麦克风主按钮的真实手势/语义测试（设备或模拟器执行）。
 *
 * 直接渲染 [VoicePressAction]，避开 Composer 整体复杂布局在无 KVM 软件模拟下的
 * 渲染超时，同时真实执行长按阈值、松手结束、禁用态守卫与无障碍兜底逻辑。
 */
@RunWith(AndroidJUnit4::class)
class VoicePressActionInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun string(id: Int): String =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private fun render(
        active: Boolean = false,
        enabled: Boolean = true,
        compact: Boolean = false,
        onPressStart: () -> Unit = {},
        onPressEnd: () -> Unit = {}
    ) {
        composeRule.setContent {
            MaterialTheme {
                VoicePressAction(
                    active = active,
                    enabled = enabled,
                    onPressStart = onPressStart,
                    onPressEnd = onPressEnd,
                    compact = compact
                )
            }
        }
    }

    @Test
    fun longPressStartsVoiceAndReleaseEndsIt() {
        var starts = 0
        var ends = 0
        render(onPressStart = { starts++ }, onPressEnd = { ends++ })

        composeRule.onNodeWithContentDescription(string(R.string.composer_cd_voice_hold))
            .assertIsDisplayed()
            .performTouchInput {
                down(center)
                advanceEventTime(650L)
                up()
            }

        composeRule.waitForIdle()
        assertEquals("长按应开始一次语音", 1, starts)
        assertEquals("松手应结束一次语音", 1, ends)
    }

    @Test
    fun shortTapDoesNotStartVoice() {
        var starts = 0
        var ends = 0
        render(onPressStart = { starts++ }, onPressEnd = { ends++ })

        composeRule.onNodeWithContentDescription(string(R.string.composer_cd_voice_hold))
            .performTouchInput {
                down(center)
                up()
            }

        composeRule.waitForIdle()
        assertEquals("短按不得触发语音", 0, starts)
        assertEquals("短按不得触发结束回调", 0, ends)
    }

    @Test
    fun disabledMicIgnoresLongPress() {
        var starts = 0
        var ends = 0
        render(enabled = false, onPressStart = { starts++ }, onPressEnd = { ends++ })

        composeRule.onNodeWithContentDescription(string(R.string.composer_cd_voice_hold))
            .performTouchInput {
                down(center)
                advanceEventTime(650L)
                up()
            }

        composeRule.waitForIdle()
        assertEquals("转写进行中不得并发启动录音", 0, starts)
        assertEquals("禁用态不得触发结束回调", 0, ends)
    }

    @Test
    fun activeVoicePressAndReleaseEndsWithoutRestart() {
        var starts = 0
        var ends = 0
        render(active = true, onPressStart = { starts++ }, onPressEnd = { ends++ })

        composeRule.onNodeWithContentDescription(string(R.string.composer_cd_voice_hold))
            .performTouchInput {
                down(center)
                up()
            }

        composeRule.waitForIdle()
        assertEquals("已在聆听时不应重复启动", 0, starts)
        assertEquals("已在聆听时松手应结束语音", 1, ends)
    }

    @Test
    fun semanticsClickStartsVoiceForTalkBack() {
        var starts = 0
        var ends = 0
        render(onPressStart = { starts++ }, onPressEnd = { ends++ })

        composeRule.onNodeWithContentDescription(string(R.string.composer_cd_voice_hold))
            .performSemanticsAction(SemanticsActions.OnClick)

        composeRule.waitForIdle()
        assertEquals("无障碍点击应开始语音", 1, starts)
        assertEquals("首次点击不应结束", 0, ends)
    }

    @Test
    fun semanticsClickEndsVoiceWhenActiveForTalkBack() {
        var starts = 0
        var ends = 0
        render(active = true, onPressStart = { starts++ }, onPressEnd = { ends++ })

        composeRule.onNodeWithContentDescription(string(R.string.composer_cd_voice_hold))
            .performSemanticsAction(SemanticsActions.OnClick)

        composeRule.waitForIdle()
        assertEquals("已在聆听时无障碍点击应结束语音", 1, ends)
        assertEquals("已在聆听时不应重复启动", 0, starts)
    }
}
