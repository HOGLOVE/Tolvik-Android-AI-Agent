package com.mobileagent.voice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 语音平台层的真机/模拟器异常路径测试：重复停止、未启动释放、无识别服务不崩溃。
 * 真实录音成功路径由 [VoiceRecorderSuccessInstrumentedTest] 做确定性断言。
 */
@RunWith(AndroidJUnit4::class)
class VoicePlatformInstrumentedTest {

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    @Test
    fun recorderStopWithoutStartIsNullAndIdempotent() {
        val recorder = VoiceRecorder(context())
        assertFalse(recorder.isRecording())
        assertNull(recorder.stop())
        assertNull(recorder.stop())
        recorder.release()
    }

    @Test
    fun recorderReleaseWithoutStartIsSafe() {
        val recorder = VoiceRecorder(context())
        recorder.release()
        recorder.release()
        assertFalse(recorder.isRecording())
    }

    @Test
    fun speechStopCancelDestroyBeforeStartAreSafe() {
        val input = SpeechInput(context())
        assertFalse(input.listening.value)
        assertNull(input.error.value)

        input.stop()
        assertFalse(input.listening.value)
        assertNull("未开始就停止不应产生错误状态", input.error.value)

        input.cancel()
        input.destroy()
        assertFalse(input.listening.value)
    }

    @Test
    fun speechStartWithoutEngineReportsErrorInsteadOfCrashing() {
        val input = SpeechInput(context())
        val available = input.isAvailable()
        input.start {}

        if (!available) {
            assertTrue("无系统识别服务时应给出可读错误", input.error.value != null)
            assertFalse(input.listening.value)
        }
        input.stop()
        input.cancel()
        input.destroy()
        assertFalse(input.listening.value)
    }
}
