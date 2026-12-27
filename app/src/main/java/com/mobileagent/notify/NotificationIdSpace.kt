package com.mobileagent.notify

/**
 * 两类通知的 id / tag / requestCode 空间（1.21.47 / D2）。
 *
 * 系统侧通知的唯一键是 `(tag, id)`，`PendingIntent` 的缓存键是 `(requestCode, Intent.filterEquals)`。
 * 原先聊天进度通知用写死的 `0x0C4A`、定时任务用自增的 `task.id` 当通知 id，两处都传 `tag = null`，
 * PendingIntent 的 requestCode 也共用同一数值空间，于是有两个独立缺陷：
 * - 任务表涨到 3146 时两条通知互相覆盖——channel 不同**不隔离**，唯一键里没有 channel；
 * - `FLAG_UPDATE_CURRENT` 让后建的 PendingIntent 顶掉前一个，表现为「通知归位了，点击仍然跳错」。
 *
 * 所以两类各用一个 tag，任务侧 requestCode 再 or 一个高位标志。
 *
 * **常量集中在这里的目的**：改通知 id 与改 requestCode 必须同时发生，
 * 只改通知会留下「通知不撞了但点击仍然跳错」的半个修复。放在一处就没有漏改的余地。
 */
object NotificationIdSpace {

    /** 聊天运行中进度通知。同一时刻只有一个会话在跑，故用固定 id 让后续更新就地覆盖。 */
    const val CHAT_ID = 0x0C4A

    /** 聊天通知的 tag；与 [TASK_TAG] 一起把两类通知分进各自的命名空间。 */
    const val CHAT_TAG = "chat_run"

    /** 定时任务结果通知的 tag；id 仍用自增的 `task.id`。 */
    const val TASK_TAG = "scheduled_task"

    /** 聊天通知的 PendingIntent requestCode（固定，与 [taskRequestCode] 的值域不相交）。 */
    const val CHAT_REQUEST_CODE = CHAT_ID

    /**
     * 任务通知 requestCode 的高位标志（bit30）。
     *
     * 只要 `task.id` 是正数，or 上它之后结果落在 `0x4000_0000..0x7FFFFFFF`，
     * 而聊天侧固定是 3146，两者不可能相等。这是「点击跳错」那条的根治点，别只改通知 id。
     */
    private const val TASK_REQUEST_CODE_FLAG = 0x4000_0000L

    /**
     * 把任务 id 映射成独立的 requestCode 空间。
     *
     * 注意 [Int] 截断：`task.id` 超过 2^32 时高低位相同会撞（自增 id 到不了，不做额外处理）。
     */
    fun taskRequestCode(taskId: Long): Int = (taskId or TASK_REQUEST_CODE_FLAG).toInt()
}
