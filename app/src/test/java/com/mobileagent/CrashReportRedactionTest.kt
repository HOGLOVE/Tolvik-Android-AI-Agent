package com.mobileagent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 崩溃报告脱敏回归（WP-1.4 步骤 5）。
 *
 * 计划书要求「崩溃文件脱敏有真实文件测试」：这里断言的是真正写进三处目标的那份文本
 * （[crashReportText] 就是写盘内容的唯一来源），而不是另造一个只测正则的夹具。
 */
class CrashReportRedactionTest {

    /** 造一个 message 里带凭据的异常，模拟真实上游报错把 Key 拼进消息的场景。 */
    private fun errorWith(message: String): Throwable =
        IllegalStateException(message).apply {
            stackTrace = arrayOf(StackTraceElement("com.mobileagent.net.HttpClients", "get", "HttpClients.kt", 42))
        }

    @Test
    fun masksBearerTokenInCrashText() {
        val text = crashReportText("main", errorWith("HTTP 401 Authorization: Bearer sk-live-abcdef123456"))

        assertFalse("Bearer 明文不得落盘", text.contains("sk-live-abcdef123456"))
        assertTrue(text.contains("Bearer ***"))
    }

    @Test
    fun masksApiKeyInCrashText() {
        val text = crashReportText("main", errorWith("""failed to parse {"api_key": "secret-value-123"}"""))

        assertFalse(text.contains("secret-value-123"))
    }

    @Test
    fun masksBasicAuthInCrashText() {
        val text = crashReportText("main", errorWith("Proxy-Authorization: Basic dXNlcjpwYXNzd29yZA=="))

        assertFalse("Basic 明文不得落盘", text.contains("dXNlcjpwYXNzd29yZA=="))
        assertTrue(text.contains("Basic ***"))
    }

    @Test
    fun masksGithubTokenInCrashText() {
        val text = crashReportText("worker", errorWith("clone failed with ghp_1234567890abcdefghijklmn"))

        assertFalse("GitHub token 不得落盘", text.contains("ghp_1234567890abcdefghijklmn"))
    }

    @Test
    fun masksTokenKeyValueInCrashText() {
        val text = crashReportText("main", errorWith("""{"access_token": "tok_live_987654321", "ok": false}"""))

        assertFalse(text.contains("tok_live_987654321"))
    }

    /** 脱敏不能把可排查的信息一起吃掉：线程名与堆栈帧必须保留。 */
    @Test
    fun keepsDiagnosableContent() {
        val text = crashReportText("worker-1", errorWith("plain failure"))

        assertTrue("线程名要保留", text.contains("thread=worker-1"))
        assertTrue("时间要保留", text.contains("time="))
        assertTrue("异常类型与消息要保留", text.contains("IllegalStateException: plain failure"))
        assertTrue("堆栈帧要保留", text.contains("com.mobileagent.net.HttpClients.get"))
    }
}
