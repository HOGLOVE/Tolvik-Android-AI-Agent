package com.mobileagent.voice

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * VoiceRecorder 的真实录音成功路径验收（设备或模拟器执行）。
 *
 * 旧测试用 if (error != null) ... else ... 双分支，在无 RECORD_AUDIO 权限的
 * 模拟器上只会走失败分支，从未真正验证 MediaRecorder 能录出可用 m4a。
 * 测试内通过 UiAutomation 自授权并断言，权限失败直接报红而非跳过或走 else 分支。
 */
@RunWith(AndroidJUnit4::class)
class VoiceRecorderSuccessInstrumentedTest {

    private fun context(): Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun grantRecordAudio() = requireRecordAudioPermission(context())

    @Test
    fun startRecordsValidM4aAndStopReleasesResources() {
        val recorder = VoiceRecorder(context())
        var startError = recorder.start()
        if (startError != null) {
            // ATD 软件模拟的音频 HAL 在权限刚同步时偶发瞬时 setAudioSource failed，允许重试一次。
            Thread.sleep(1000)
            startError = recorder.start()
        }
        assertNull("有 RECORD_AUDIO 权限时应能开始录音: $startError", startError)
        assertTrue("start 后应处于录音态", recorder.isRecording())
        assertNull("已在录音时重复 start 应返回 null", recorder.start())

        // 等待足够时长，使 AAC 编码器写出有效帧。
        Thread.sleep(700)

        val file: File? = recorder.stop()
        assertNotNull("stop 应返回可用录音文件", file)
        assertTrue("录音文件必须存在", file!!.isFile)
        assertTrue("录音文件不能为空", file.length() > 0)

        MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()
            assertNotNull("录音文件应能被系统解码器解析时长", durationMs)
            assertTrue("录音时长应大于 0ms，实测 $durationMs", durationMs!! > 0L)
        }

        assertFalse("stop 后不得处于录音态", recorder.isRecording())
        assertNull("重复 stop 应返回 null", recorder.stop())

        assertNull("停止后应可再次开始录音", recorder.start())
        assertTrue(recorder.isRecording())
        recorder.release()
        assertFalse("release 后不得处于录音态", recorder.isRecording())
        file.delete()
    }
}
