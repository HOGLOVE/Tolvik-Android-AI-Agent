package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 错误与异常输出处理（任务书测试类别：超时 / 取消 / 失败 / 异常输出）。
 *
 * 注册表层的超时/取消语义由 ToolExecutionGuardTest 覆盖，
 * 并行预算下的失败/取消记账由 ToolOutputParallelBudgetTest 覆盖；
 * 这里补齐**交付层**：异常文本不崩溃、失败信号保留、记账守恒、
 * 预算耗尽时失败提示仍非空且不超额。
 */
class ToolOutputErrorHandlingTest {

    private fun ledger(chars: Int, tokens: Int, protocol: Int = 4096) =
        ToolOutputBudgetLedger(chars, tokens, protocol)

    @Test
    fun `空结果保持基线语义原样返回不附加元数据`() {
        val rendered = renderToolResultEnvelope("", isError = false)
        assertEquals("", rendered.text)
        assertEquals(ToolOutputStrategy.FULL, rendered.strategy)
    }

    @Test
    fun `空白与控制字符输出不崩溃且不超预算`() {
        val payload = buildString {
            append("头部\u0000\u001b[31m\n")
            repeat(3000) { append("乱码\u0007\t\r行$it\n") }
        }
        val initial = 6000
        val l = ledger(initial, 2000)
        val rendered = renderToolResultEnvelope(
            payload, isError = false, fullResultRef = "msg#1", windowTokens = 128_000, ledger = l
        )
        assertTrue(rendered.text.isNotEmpty())
        assertTrue("交付 ${rendered.text.length} 超出初始预算 $initial", rendered.text.length <= initial)
    }

    @Test
    fun `超长单行失败输出保留错误信号且不超预算`() {
        val payload = "Error: connection refused\n" + "x".repeat(60_000)
        val initial = 8000
        val l = ledger(initial, 3000)
        val rendered = renderToolResultEnvelope(
            payload, isError = true, fullResultRef = "msg#9", windowTokens = 128_000, ledger = l
        )
        assertTrue("失败信号丢失: ${rendered.text.take(120)}", rendered.text.contains("connection refused"))
        assertTrue(rendered.text.length <= initial)
        assertTrue(rendered.strategy != ToolOutputStrategy.SUMMARY)
    }

    @Test
    fun `预算耗尽时失败提示仍非空且不超过协议池`() {
        val l = ledger(0, 0, protocol = 128)
        val rendered = renderToolResultEnvelope(
            "Error: boom", isError = true, fullResultRef = "msg#3", windowTokens = 128_000, ledger = l
        )
        assertTrue(rendered.text.isNotEmpty())
        assertTrue("交付 ${rendered.text.length} 超出协议池 128", rendered.text.length <= 128)
    }

    @Test
    fun `成功与失败混合交付后记账守恒`() {
        val initialChars = 20_000
        val pool = 4096
        val l = ledger(initialChars, 7000, protocol = pool)
        var delivered = 0
        val payloads = listOf(
            "ok".repeat(5000) to false,
            "Error: timeout after 120000ms\n" + "detail".repeat(3000) to true,
            "数据行\n".repeat(4000) to false,
            "失败: 权限不足" to true,
            "tail".repeat(6000) to false
        )
        for ((text, err) in payloads) {
            val r = renderToolResultEnvelope(
                text, isError = err, fullResultRef = "msg#11", windowTokens = 128_000, ledger = l
            )
            assertTrue(r.text.isNotEmpty())
            delivered += r.text.length
        }
        assertTrue("总交付 $delivered 超出 ${initialChars + pool}", delivered <= initialChars + pool)
        assertEquals(
            "记账不守恒：剩余 + 已交付 + 未用协议池 必须等于 初始 + 协议池",
            initialChars + pool, l.snapshot().remainingChars + delivered + l.protocolRemaining()
        )
    }

    @Test
    fun `超时错误文本按错误口径交付且记账守恒`() {
        val timeoutText = "工具执行超时（120000ms），已中止；请缩小任务范围后重试"
        val l = ledger(10_000, 4000)
        val before = l.snapshot().remainingChars
        val protocolBefore = l.protocolRemaining()
        val rendered = renderToolResultEnvelope(
            timeoutText, isError = true, fullResultRef = "msg#5", windowTokens = 128_000, ledger = l
        )
        assertTrue(rendered.text.contains("超时"))
        assertTrue(l.snapshot().remainingChars <= before)
        assertEquals(
            before + protocolBefore,
            l.snapshot().remainingChars + l.protocolRemaining() + rendered.text.length
        )
    }

    @Test
    fun `异常输出的渲染是确定性的`() {
        val payload = "\u0000\u001b异常\n" + "z".repeat(40_000)
        fun render() = renderToolResultEnvelope(
            payload, isError = false, fullResultRef = "msg#2", windowTokens = 128_000,
            ledger = ledger(5000, 2000)
        ).text
        assertEquals(render(), render())
    }
}