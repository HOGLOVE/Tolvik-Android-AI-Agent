package com.mobileagent.device

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** 一次脚本回放的结果。 */
data class DeviceRunReport(
    val total: Int,
    val succeeded: Int,
    /** 失败的步骤序号（从 1 开始）。 */
    val failures: List<Int>
) {
    val ok: Boolean get() = failures.isEmpty()
}

/** 按顺序重放设备操作步骤；工具与设置页共用。 */
object DeviceScriptRunner {

    const val STEP_GAP_MS = 600L

    suspend fun run(controller: DeviceController, steps: List<DeviceStep>): DeviceRunReport {
        var succeeded = 0
        val failures = mutableListOf<Int>()
        steps.forEachIndexed { index, step ->
            // 不能用 runCatching：它会把协程取消也当成「本步失败」吞掉，用户取消后脚本仍继续跑后续步骤。
            val ok = try {
                runStep(controller, step)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                false
            }
            if (ok) succeeded++ else failures += index + 1
            if (index < steps.lastIndex) delay(STEP_GAP_MS)
        }
        return DeviceRunReport(total = steps.size, succeeded = succeeded, failures = failures)
    }

    suspend fun runStep(controller: DeviceController, step: DeviceStep): Boolean = when (step.action) {
        "tap" -> step.x != null && step.y != null && controller.tap(step.x, step.y)
        "long_press" -> step.x != null && step.y != null &&
            controller.longPress(step.x, step.y, step.durationMs ?: 800)

        "swipe" -> step.x != null && step.y != null && step.x2 != null && step.y2 != null &&
            controller.swipe(step.x, step.y, step.x2, step.y2, step.durationMs ?: 300)

        "input_text" -> step.text.orEmpty().isNotBlank() && controller.inputText(step.text.orEmpty())
        "key" -> step.key.orEmpty().isNotBlank() && controller.pressKey(step.key.orEmpty())
        "launch_app" -> step.packageName.orEmpty().isNotBlank() && controller.launchApp(step.packageName.orEmpty())
        else -> false
    }
}
