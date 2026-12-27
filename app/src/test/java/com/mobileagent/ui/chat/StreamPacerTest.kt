package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamPacerTest {

    @Test
    fun `新开始的短内容从零显现`() {
        assertEquals(0, StreamPacer.initial(fullLength = 10, streaming = true).revealed)
    }

    @Test
    fun `已经很长的内容重新进入时直接全显而不回放`() {
        assertEquals(500, StreamPacer.initial(fullLength = 500, streaming = true).revealed)
    }

    @Test
    fun `非流式内容初始即全显`() {
        assertEquals(30, StreamPacer.initial(fullLength = 30, streaming = false).revealed)
    }

    @Test
    fun `没有积压时按平稳速度推进`() {
        // 积压很小：速度取基础速度；1 秒（拆成 10 帧）约推进 48 字
        var state = PacerState(0)
        repeat(10) { state = StreamPacer.step(state, target = 40, dtMs = 100, streaming = true) }
        assertTrue("1 秒应在 40 字内追平 40 字目标: ${state.revealed}", state.revealed == 40)
        var s2 = PacerState(0)
        repeat(5) { s2 = StreamPacer.step(s2, target = 1000, dtMs = 20, streaming = true) }
        // 积压 1000 → 速度被抬高，但仍受上限约束，0.1 秒内不会一口气全出
        assertTrue(s2.revealed in 1..200)
    }

    @Test
    fun `积压越多速度越快`() {
        val small = StreamPacer.step(PacerState(0), target = 60, dtMs = 100, streaming = true).revealed
        val large = StreamPacer.step(PacerState(0), target = 600, dtMs = 100, streaming = true).revealed
        assertTrue("积压大时应更快: $small vs $large", large > small)
    }

    @Test
    fun `流式期间速度有上限`() {
        val r = StreamPacer.step(PacerState(0), target = 1_000_000, dtMs = 100, streaming = true).revealed
        assertTrue("上限 600 字/秒，100ms 至多约 60 字: $r", r <= 61)
    }

    @Test
    fun `流结束后余量在很短时间内放完`() {
        var state = PacerState(0)
        var elapsed = 0L
        while (state.revealed < 2000 && elapsed < 2000) {
            state = StreamPacer.step(state, target = 2000, dtMs = 16, streaming = false)
            elapsed += 16
        }
        assertEquals(2000, state.revealed)
        assertTrue("余量应在 0.8 秒内放完，实际 ${elapsed}ms", elapsed <= 800)
    }

    @Test
    fun `不会超过目标长度`() {
        val s = StreamPacer.step(PacerState(98, 0.9f), target = 100, dtMs = 100, streaming = false)
        assertEquals(100, s.revealed)
    }

    @Test
    fun `目标缩短时贴齐目标`() {
        assertEquals(5, StreamPacer.step(PacerState(50), target = 5, dtMs = 16, streaming = true).revealed)
        assertEquals(0, StreamPacer.step(PacerState(50), target = 0, dtMs = 16, streaming = true).revealed)
    }

    @Test
    fun `单帧时间被限制避免卡顿后跳字`() {
        val a = StreamPacer.step(PacerState(0), target = 10_000, dtMs = 100, streaming = true)
        val b = StreamPacer.step(PacerState(0), target = 10_000, dtMs = 60_000, streaming = true)
        assertEquals(a.revealed, b.revealed)
    }

    @Test
    fun `小数进位累积后能推进整字`() {
        // 平稳速度 48 字/秒、每帧 10ms = 0.48 字：第 3 帧起累积出整字
        var state = PacerState(0)
        var steps = 0
        while (state.revealed == 0 && steps < 10) {
            state = StreamPacer.step(state, target = 5, dtMs = 10, streaming = true)
            steps++
        }
        assertEquals(1, state.revealed)
        assertTrue("应在几帧内累积出第一个字: $steps", steps in 2..4)
    }

    @Test
    fun `截取不会切开代理对`() {
        val text = "ab\uD83D\uDE00cd" // a b 😀 c d
        assertEquals("ab", StreamPacer.cut(text, 3)) // 第 3 个字符是代理对的前半，退一格
        assertEquals("ab\uD83D\uDE00", StreamPacer.cut(text, 4))
        assertEquals(text, StreamPacer.cut(text, 99))
        assertEquals("", StreamPacer.cut(text, -1))
    }
}
