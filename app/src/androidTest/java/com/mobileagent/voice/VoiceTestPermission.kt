package com.mobileagent.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader

/**
 * 设备侧录音测试的自授权助手。
 *
 * Gradle 安装/重装测试 APK 会重置运行时权限，外部 adb pm grant 不保证在测试执行时仍生效；
 * 这里通过 UiAutomation 以 shell 身份授权，并排空命令输出确保执行完毕后再断言。
 */
internal fun requireRecordAudioPermission(context: Context) {
    val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand("pm grant ${context.packageName} ${Manifest.permission.RECORD_AUDIO}")
    try {
        BufferedReader(InputStreamReader(FileInputStream(pfd.fileDescriptor))).use { reader ->
            while (reader.readLine() != null) { /* 等待 shell 命令执行完毕 */ }
        }
    } finally {
        pfd.close()
    }
    repeat(20) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        Thread.sleep(100)
    }
    assertEquals(
        "RECORD_AUDIO 授权失败",
        PackageManager.PERMISSION_GRANTED,
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
    )
    // 权限控制器更新 appops/AudioFlinger 需要短暂同步，避免紧接着启动 MediaRecorder 瞬时失败。
    Thread.sleep(800)
}
