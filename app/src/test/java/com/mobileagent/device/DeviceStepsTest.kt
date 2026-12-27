package com.mobileagent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceStepsTest {

    private val labels = DeviceStepLabels(
        tap = "点击(%d, %d)",
        longPress = "长按(%d, %d)",
        swipe = "滑动(%d, %d → %d, %d)",
        inputText = "输入: %s",
        key = "按键: %s",
        launchApp = "打开: %s"
    )

    @Test
    fun encodesAndDecodesRoundTrip() {
        val steps = listOf(
            DeviceStep(action = "tap", x = 10, y = 20),
            DeviceStep(action = "swipe", x = 1, y = 2, x2 = 3, y2 = 4, durationMs = 300),
            DeviceStep(action = "input_text", text = "你好 \"world\""),
            DeviceStep(action = "launch_app", packageName = "com.x")
        )
        assertEquals(steps, DeviceSteps.decode(DeviceSteps.encode(steps)))
    }

    @Test
    fun decodeFallsBackToEmptyOnMissingOrBrokenJson() {
        assertTrue(DeviceSteps.decode(null).isEmpty())
        assertTrue(DeviceSteps.decode("").isEmpty())
        assertTrue(DeviceSteps.decode("   ").isEmpty())
        assertTrue(DeviceSteps.decode("not json").isEmpty())
        assertTrue(DeviceSteps.decode("{\"action\":\"tap\"}").isEmpty())
    }

    @Test
    fun decodeIgnoresUnknownKeys() {
        val raw = """[{"action":"tap","x":1,"y":2,"futureField":"x"}]"""
        assertEquals(listOf(DeviceStep(action = "tap", x = 1, y = 2)), DeviceSteps.decode(raw))
    }

    /** 历史 bug：字段缺失时 String.format 拿到 null 抛 IllegalFormatConversionException。 */
    @Test
    fun describeToleratesMissingFields() {
        assertEquals("点击(0, 0)", DeviceSteps.describe(DeviceStep(action = "tap"), labels))
        // 只缺 y：已有的 x 按原值显示，缺失字段归 0（不能抛异常）
        assertEquals("点击(5, 0)", DeviceSteps.describe(DeviceStep(action = "tap", x = 5), labels))
        assertEquals("长按(0, 0)", DeviceSteps.describe(DeviceStep(action = "long_press"), labels))
        assertEquals("滑动(0, 0 → 0, 0)", DeviceSteps.describe(DeviceStep(action = "swipe"), labels))
        assertEquals("输入: ", DeviceSteps.describe(DeviceStep(action = "input_text"), labels))
        assertEquals("按键: ", DeviceSteps.describe(DeviceStep(action = "key"), labels))
        assertEquals("打开: ", DeviceSteps.describe(DeviceStep(action = "launch_app"), labels))
    }

    @Test
    fun describeTruncatesLongText() {
        val step = DeviceStep(action = "input_text", text = "x".repeat(50))
        assertEquals("输入: " + "x".repeat(20), DeviceSteps.describe(step, labels))
    }

    @Test
    fun describeUnknownActionFallsBackToAction() {
        assertEquals("mystery", DeviceSteps.describe(DeviceStep(action = "mystery"), labels))
    }

    @Test
    fun recorderKeepsOnlyStepsDuringRecordingAndSnapshotsOnStop() {
        val recorder = DeviceRecorder()
        // 未开始录制时 record 无效
        recorder.record(DeviceStep(action = "tap", x = 1, y = 1))
        assertEquals(0, recorder.count)
        assertFalse(recorder.recording)

        recorder.start()
        assertTrue(recorder.recording)
        recorder.record(DeviceStep(action = "tap", x = 2, y = 2))
        recorder.record(DeviceStep(action = "key", key = "back"))
        assertEquals(2, recorder.count)

        val snapshot = recorder.stop()
        assertFalse(recorder.recording)
        assertEquals(2, snapshot.size)

        // 停止后继续 record 不影响已取走的快照
        recorder.record(DeviceStep(action = "tap", x = 3, y = 3))
        assertEquals(2, snapshot.size)
    }

    @Test
    fun recorderStartClearsPreviousAndCancelDiscards() {
        val recorder = DeviceRecorder()
        recorder.start()
        recorder.record(DeviceStep(action = "tap", x = 1, y = 1))
        recorder.start()
        assertEquals(0, recorder.count)

        recorder.record(DeviceStep(action = "tap", x = 9, y = 9))
        recorder.cancel()
        assertFalse(recorder.recording)
        assertEquals(0, recorder.count)
        assertTrue(recorder.stop().isEmpty())
    }

    /** 并发 record（AI 在 IO 线程）不得丢步骤：ArrayList 无同步会丢更新。 */
    @Test
    fun recorderDoesNotLoseConcurrentRecords() {
        val recorder = DeviceRecorder()
        recorder.start()
        val threads = (1..4).map { worker ->
            Thread {
                repeat(250) { index -> recorder.record(DeviceStep(action = "tap", x = worker, y = index)) }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1000, recorder.stop().size)
    }
}
