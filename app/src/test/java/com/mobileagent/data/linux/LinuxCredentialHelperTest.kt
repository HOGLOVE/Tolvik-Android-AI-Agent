package com.mobileagent.data.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 凭据助手脚本与 askpass 判定的纯逻辑测试。 */
class LinuxCredentialHelperTest {

    @Test
    fun scriptAnswersUsernameQuestion() {
        val out = runScript("Username for 'https://github.com'", token = "tok")
        assertEquals("x-access-token", out)
    }

    @Test
    fun scriptAnswersPasswordQuestion() {
        val out = runScript("Password for 'https://x-access-token@github.com'", token = "tok_abc")
        assertEquals("tok_abc", out)
    }

    @Test
    fun scriptAnswersEmptyWhenTokenMissing() {
        // 没有 token 时回空串：git 会退回自己的交互提问，不会把命令变成硬失败
        val out = runScript("Password for 'https://github.com'", token = null)
        assertEquals("", out)
    }

    @Test
    fun scriptAnswersEmptyForUnknownPrompt() {
        val out = runScript("Something else entirely", token = "tok")
        assertEquals("", out)
    }

    @Test
    fun scriptIsPosixShWithShebang() {
        // askpass 会被 git 直接 exec，缺 shebang 会 ENOEXEC
        assertTrue(LinuxCredentialHelper.SCRIPT.startsWith("#!/bin/sh"))
    }

    @Test
    fun scriptReadsTokenFromDedicatedEnvVar() {
        // 脚本必须只认专用变量名，不能误读宿主的其他变量
        assertTrue(LinuxCredentialHelper.SCRIPT.contains("\${${LinuxCredentialHelper.TOKEN_ENV}:-}"))
    }

    @Test
    fun askpassValueRequiresBothTokenAndScript() {
        assertNull(LinuxCredentialHelper.askpassValue(hasToken = false, scriptOk = true))
        assertNull(LinuxCredentialHelper.askpassValue(hasToken = true, scriptOk = false))
        assertNotNull(LinuxCredentialHelper.askpassValue(hasToken = true, scriptOk = true))
    }

    @Test
    fun askpassValueUsesContainerPath() {
        assertEquals(
            LinuxCredentialHelper.CONTAINER_PATH,
            LinuxCredentialHelper.askpassValue(hasToken = true, scriptOk = true)
        )
    }

    /** 用系统 sh 真跑一遍脚本正文，验证 case 分支（纯字符串断言测不出匹配行为）。 */
    private fun runScript(prompt: String, token: String?): String {
        val dir = java.nio.file.Files.createTempDirectory("askpass").toFile()
        return try {
            val script = java.io.File(dir, "askpass.sh")
            script.writeText(LinuxCredentialHelper.SCRIPT)
            script.setExecutable(true)
            val builder = ProcessBuilder("/bin/sh", script.absolutePath, prompt)
            builder.environment().apply {
                remove(LinuxCredentialHelper.TOKEN_ENV)
                if (token != null) put(LinuxCredentialHelper.TOKEN_ENV, token)
            }
            val process = builder.start()
            val out = process.inputStream.bufferedReader().readText().trim()
            process.waitFor()
            out
        } finally {
            dir.deleteRecursively()
        }
    }
}
