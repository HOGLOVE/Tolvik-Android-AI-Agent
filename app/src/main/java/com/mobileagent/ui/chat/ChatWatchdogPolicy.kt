package com.mobileagent.ui.chat

/**
 * 僵死看门狗的会话空闲上限：运行中的会话超过这么久没收到任何 AgentEvent，
 * 就判定事件流已断（网络半开 / 上游卡死），自动复位运行态，避免永远卡在「执行中…」。
 */
// 略高于 OpenAiClient.defaultClient 的 300s readTimeout，避免推理模型首字长思考被误杀。
internal const val WATCHDOG_IDLE_TIMEOUT_MS = 330_000L

/** 看门狗巡检间隔：只做时间戳比较，15 秒一次足够在 2 分钟超时后及时发现。 */
internal const val WATCHDOG_CHECK_INTERVAL_MS = 15_000L

/**
 * 纯判定：距离上次事件是否已超过超时窗口（严格大于才算超时，正好等于边界不算）。
 * nowMs 早于 lastEventAtMs（时钟回退）时差值非正，同样不算超时。
 */
internal fun isStale(lastEventAtMs: Long, nowMs: Long, timeoutMs: Long): Boolean =
    nowMs - lastEventAtMs > timeoutMs

/** 单调毫秒时钟：不受系统 NTP / 手动校时跳变影响，且纯 JVM 单测安全。 */
internal fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

/** 单次巡检间隔超过该阈值，说明进程刚从系统冻结/深休眠恢复，给予一次宽限刷新不立即误杀。 */
internal const val WATCHDOG_FREEZE_GAP_MS = 60_000L

/** 判断两次巡检之间是否出现了明显的进程冻结/休眠空洞。 */
internal fun shouldGrantFreezeGrace(
    prevTickAtMs: Long,
    nowMs: Long,
    checkIntervalMs: Long = WATCHDOG_CHECK_INTERVAL_MS
): Boolean = prevTickAtMs > 0L && (nowMs - prevTickAtMs) > maxOf(checkIntervalMs * 4L, WATCHDOG_FREEZE_GAP_MS)
