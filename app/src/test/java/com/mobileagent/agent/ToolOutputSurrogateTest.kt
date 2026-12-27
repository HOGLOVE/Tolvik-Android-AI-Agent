package com.mobileagent.agent

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R7 审查：头尾裁剪的代理对对齐。
 *
 * `clipToolOutputForModel` 的 HEAD_TAIL 分支（默认模式）走 [clipToolOutput]，
 * 旧实现直接 `take(head)` / `takeLast(tail)`：切点落在 emoji 中间会留下孤立代理，
 * 序列化给模型时变成 `�` 或直接被接口拒收。PREFIX 分支早已用 `safeHeadCut` 修过，
 * HEAD_TAIL 这一半被漏掉。
 */
class ToolOutputSurrogateTest {

    private fun assertNoLoneSurrogate(text: String, where: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue(
                    "$where: 位置 $i 出现孤立高位代理",
                    i + 1 < text.length && Character.isLowSurrogate(text[i + 1])
                )
                i += 2
                continue
            }
            assertTrue("$where: 位置 $i 出现孤立低位代理", !Character.isLowSurrogate(c))
            i++
        }
    }

    @Test
    fun `头部切点落在代理对中间时不得留下孤立高位`() {
        val emoji = "\uD83D\uDE00"
        // head 预算 2000：第 1999 个下标是 emoji 的高位，take(2000) 会把它单独切出来。
        val content = "a".repeat(1999) + emoji + "b".repeat(2000)
        val clipped = clipToolOutputForModel(content, isError = false)
        assertNoLoneSurrogate(clipped, "头部裁剪")
    }

    @Test
    fun `尾部切点落在代理对中间时不得留下孤立低位`() {
        val emoji = "\uD83D\uDE00"
        // tail 预算 500：让 length-500 正好落在 emoji 的低位上。
        val content = "a".repeat(3000) + emoji + "b".repeat(499)
        val clipped = clipToolOutputForModel(content, isError = false)
        assertNoLoneSurrogate(clipped, "尾部裁剪")
    }

    @Test
    fun `失败输出放宽裁剪同样不得留下孤立代理`() {
        val emoji = "\uD83D\uDE00"
        val content = "a".repeat(11_999) + emoji + "b".repeat(20_000) + "\nerror: boom"
        val clipped = clipToolOutputForModel(content, isError = true)
        assertNoLoneSurrogate(clipped, "失败输出裁剪")
    }
}
