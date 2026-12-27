package com.mobileagent.data.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class TaskSchedulerTest {

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    @Test
    fun delayLandsOnTargetWeekdayAndTime() {
        val now = 1_795_000_200_000L

        val delay = TaskScheduler.delayToNextWeekday(3, 9, 30, now, utc)

        val target = Calendar.getInstance(utc).apply { timeInMillis = now + delay }
        assertEquals(Calendar.WEDNESDAY, target.get(Calendar.DAY_OF_WEEK))
        assertEquals(9, target.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, target.get(Calendar.MINUTE))
        assertTrue(delay > 0)
    }

    @Test
    fun delayIsWithinAWeek() {
        val now = 1_795_000_200_000L
        val week = 7L * 24 * 60 * 60 * 1000

        for (weekday in 1..7) {
            val delay = TaskScheduler.delayToNextWeekday(weekday, 8, 0, now, utc)
            assertTrue("weekday=$weekday delay=$delay", delay in 1..week)
        }
    }

    @Test
    fun sameWeekdayAndTimeGoesToNextWeek() {
        val now = 1_795_000_200_000L
        val week = 7L * 24 * 60 * 60 * 1000
        val current = Calendar.getInstance(utc).apply { timeInMillis = now }
        // Calendar.DAY_OF_WEEK（周日=1）→ 我们的 weekday（周一=1）
        val weekday = if (current.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) {
            7
        } else {
            current.get(Calendar.DAY_OF_WEEK) - 1
        }

        val delay = TaskScheduler.delayToNextWeekday(
            weekday,
            current.get(Calendar.HOUR_OF_DAY),
            current.get(Calendar.MINUTE),
            now,
            utc
        )

        // 目标时刻已过（或正好是当前分钟），应排到下一周
        assertTrue(delay > week - 2 * 60 * 1000)
        assertTrue(delay <= week)
    }

    @Test
    fun invalidWeekdayFallsBackToMonday() {
        val now = 1_795_000_200_000L

        val delay = TaskScheduler.delayToNextWeekday(99, 8, 0, now, utc)

        val target = Calendar.getInstance(utc).apply { timeInMillis = now + delay }
        assertEquals(Calendar.MONDAY, target.get(Calendar.DAY_OF_WEEK))
    }

    @Test
    fun dailyDelayLandsOnRequestedTimeInGivenZone() {
        val now = 1_795_000_200_000L

        val delay = TaskScheduler.delayToNextDaily(8, 30, now, utc)

        val target = Calendar.getInstance(utc).apply { timeInMillis = now + delay }
        assertEquals(8, target.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, target.get(Calendar.MINUTE))
        assertEquals(0, target.get(Calendar.SECOND))
        assertTrue("delay=$delay", delay in 1..(25L * 60 * 60 * 1000))
    }

    @Test
    fun dailyDelayIsZoneSensitive() {
        val now = 1_795_000_200_000L
        val shanghai = TimeZone.getTimeZone("Asia/Shanghai")

        val utcDelay = TaskScheduler.delayToNextDaily(8, 30, now, utc)
        val cnDelay = TaskScheduler.delayToNextDaily(8, 30, now, shanghai)

        // 同一 UTC 瞬时下，两地「下一个 08:30」指向不同绝对时刻，差值应为 8 小时的整数倍偏差
        assertTrue("utc=$utcDelay cn=$cnDelay", utcDelay != cnDelay)
    }

    @Test
    fun dailyDelayAlreadyPastGoesToTomorrow() {
        val now = 1_795_000_200_000L
        val current = Calendar.getInstance(utc).apply { timeInMillis = now }
        val hour = current.get(Calendar.HOUR_OF_DAY)
        val minute = current.get(Calendar.MINUTE)

        val delay = TaskScheduler.delayToNextDaily(hour, minute, now, utc)

        // 同一时刻传回 → 已过（或正好是当前分钟）→ 顺延一天
        assertTrue("delay=$delay", delay >= 23L * 60 * 60 * 1000)
    }
}
