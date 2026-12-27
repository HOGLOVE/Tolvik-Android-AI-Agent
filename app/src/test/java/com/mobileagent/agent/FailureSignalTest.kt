package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_OK
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「像失败」判定收窄（1.23.9）。
 *
 * 旧判定对任意一行做子串匹配，读源码/文档几乎必中（对本仓库 >2.5k 的 276 个源码与文档文件抽样：
 * 旧规则 45% 判失败，新规则 0.4%），普通 cat/sed 输出被放宽到约 24k 字符，
 * 两三条就吃光 48k 历史预算、逼出裁头。
 */
class FailureSignalTest {

    private fun toolEntity(content: String, status: String) = MessageEntity(
        id = 1L,
        sessionId = 1L,
        role = ROLE_TOOL,
        content = content,
        toolCallsJson = null,
        toolCallId = "call-1",
        name = "run_shell",
        model = null,
        status = status,
        createdAt = 1L
    )

    @Test
    fun `源码里的Exception与error字样不是失败`() {
        val code = """
            class Foo {
                val error: String? = null
                fun f(fetchError: String?) {
                    throw IllegalStateException("boom")
                }
                // Exception handling, Failed to parse
            }
        """.trimIndent()
        assertFalse(OutputClipping.looksLikeFailure(code))
    }

    @Test
    fun `顶格的真实报错仍识别为失败`() {
        assertTrue(OutputClipping.looksLikeFailure("> Task :app:compileKotlin FAILED\nBUILD FAILED in 3s"))
        assertTrue(OutputClipping.looksLikeFailure("Traceback (most recent call last):\n  File \"x.py\""))
        assertTrue(OutputClipping.looksLikeFailure("java.lang.IllegalStateException: boom"))
        assertTrue(OutputClipping.looksLikeFailure("foo.c:12:5: error: expected ';'"))
        assertTrue(OutputClipping.looksLikeFailure("bash: foo: command not found"))
        assertTrue(OutputClipping.looksLikeFailure("AssertionError: expected 1 but was 2"))
        assertFalse(OutputClipping.looksLikeFailure("all good\n3 tests passed"))
        assertFalse(OutputClipping.looksLikeFailure(""))
    }

    @Test
    fun `shell退出码头非零即失败`() {
        assertTrue(OutputClipping.looksLikeFailure("exit=1\nsome plain output"))
        assertFalse(OutputClipping.looksLikeFailure("exit=0\nsome plain output"))
    }

    @Test
    fun `退出码为零但管道吞掉了失败时仍靠行首特征识别`() {
        assertTrue(OutputClipping.looksLikeFailure("exit=0\n3 tests completed\nBUILD FAILED in 3s"))
    }

    @Test
    fun `解析退出码头容忍note行并拒绝正文里的exit等号行`() {
        assertEquals(2, OutputClipping.shellExitCode("note=已按 BusyBox 兼容改写：ls\nexit=2\nls: x"))
        assertEquals(0, OutputClipping.shellExitCode("exit=0\nbody"))
        assertEquals(-1, OutputClipping.shellExitCode("exit=-1\n执行失败"))
        assertNull(OutputClipping.shellExitCode("a\nb\nc\nd\nexit=1\n"))
        assertNull(OutputClipping.shellExitCode("no header here"))
    }

    @Test
    fun `cat源码的大输出走保守截断`() {
        val body = (1..2000).joinToString("\n") { "    val failed$it: Exception? = null // error handling" }
        val clipped = clipToolOutputForModel("exit=0\n$body", isError = false)
        assertTrue("读源码不应被放宽到失败口径：${clipped.length}", clipped.length < 4000)
    }

    @Test
    fun `退出码非零的大输出放宽上限`() {
        val body = (1..3000).joinToString("\n") { "log line $it" }
        val clipped = clipToolOutputForModel("exit=1\n$body", isError = false)
        assertTrue("失败输出应保留更多：${clipped.length}", clipped.length > 10_000)
    }

    @Test
    fun `回灌历史与本轮口径一致_用落库status还原isError`() {
        val long = "y".repeat(20_000) // 无任何错误特征
        val ok = contentFor(toolEntity(long, STATUS_OK)) as JsonPrimitive
        val err = contentFor(toolEntity(long, STATUS_ERROR)) as JsonPrimitive

        // 本轮 toolItem 用 result.isError；回灌用 status 还原，两处必须逐字相同
        assertEquals(clipToolOutputForModel(long, isError = false), ok.content)
        assertEquals(clipToolOutputForModel(long, isError = true), err.content)
        assertTrue(err.content.length > ok.content.length)

        // 预算口径同样用 status：量的长度必须等于实际发出的长度
        assertEquals(err.content.length, wireCharCount(toolEntity(long, STATUS_ERROR)))
        assertEquals(ok.content.length, wireCharCount(toolEntity(long, STATUS_OK)))
    }
}
