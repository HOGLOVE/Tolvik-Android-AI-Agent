package com.mobileagent.data.backup

/**
 * 恢复流程的编排，与 Android / Room 解耦，便于整流程单测。
 *
 * 顺序契约（每一步都有回归理由，改动前先看 `RestorePipelineTest`）：
 * 1. [oldTaskIds] 先取旧定时任务 id——事务若失败，这些 WorkManager 请求原样保留，不会全部停摆。
 * 2. [applyData] 在单个事务里清表 + 回写；失败即整体回滚，3~5 步一个都不执行，
 *    不会留下「清了一半、扩展/偏好已覆盖」的半恢复状态。
 * 3. [cancelTasks] 只在事务提交成功后取消旧任务（提前取消会让失败的恢复变成数据全停）。
 * 4. [applyNonDb] 扩展配置与偏好（DB 已一致，这两项失败不影响数据本身）。
 * 5. [reschedule] 按恢复后的表重新排程，必须最后。
 */
internal class RestorePipeline(
    private val oldTaskIds: suspend () -> List<Long>,
    private val applyData: suspend (BackupPayload) -> Unit,
    private val cancelTasks: suspend (List<Long>) -> Unit,
    private val applyNonDb: suspend (BackupPayload) -> Unit,
    private val reschedule: suspend () -> Unit
) {
    suspend fun run(payload: BackupPayload) {
        val ids = oldTaskIds()
        applyData(payload)
        cancelTasks(ids)
        try {
            applyNonDb(payload)
        } finally {
            reschedule()
        }
    }
}
