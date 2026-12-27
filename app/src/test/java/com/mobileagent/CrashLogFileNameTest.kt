package com.mobileagent

import org.junit.Assert.assertEquals
import org.junit.Test

/** 崩溃日志文件名：共享存储与内部目录分开，避免与其它应用串台。 */
class CrashLogFileNameTest {

    @Test
    fun `共享存储用带包名标识的文件名`() {
        assertEquals("crash-mobileagent.txt", crashLogFileName("/sdcard/Download"))
    }

    @Test
    fun `内部目录沿用旧名`() {
        assertEquals("crash.txt", crashLogFileName("/data/user/0/com.mobileagent/files/workspace"))
        assertEquals("crash.txt", crashLogFileName("/storage/emulated/0/Android/data/com.mobileagent/files"))
    }
}
