package com.mobileagent.model

import com.mobileagent.R

/**
 * 定时任务模板（B3）：预置几套常用任务配置，用户在新建任务时一键套用。
 *
 * 设计约束：
 * - **纯数据 + 纯函数**：不引用 Room、不引用 Android，可直接在 JVM 单测里验证。
 * - **不落库**：模板只是「填表草稿」，套用后仍需用户确认保存；表结构不动，
 *   因此不需要 Room migration，也不影响既有备份/导入。
 * - **文案不硬编码在这里**：标题与提示词走 [labelRes] / [payloadRes] 两个资源 id，
 *   由 UI 层用 `stringResource` 解析，保证中英文各一份（values / values-en 齐平）。
 * - **通用性**：模板内容只涉及「日程提醒 / 每日摘要 / 周期巡检」这类与具体插件无关
 *   的通用场景，不含任何插件名称或业务特判（遵守宿主红线）。
 *
 * 新增模板只需在 [TaskTemplates.ALL] 追加一项 + 补两个 string 资源，无需改 UI 代码。
 */
internal data class TaskTemplate(
    /** 稳定标识，用于测试与日志；不落库，改它不影响已保存的任务。 */
    val id: String,
    /** 模板标题的 string 资源 id。 */
    val labelRes: Int,
    /** 预填提示词（AI 任务）或命令（shell 任务）的 string 资源 id。 */
    val payloadRes: Int,
    /** 任务类型：`ai` 或 `shell`，取值与 [TASK_TYPE_AI] / [TASK_TYPE_SHELL] 一致。 */
    val type: String,
    /** 调度类型：`daily` / `weekly` / `interval`。 */
    val scheduleType: String,
    val hour: Int,
    val minute: Int,
    val weekday: Int = 1,
    val intervalMinutes: Int = 60
) {
    /**
     * 把模板套到既有任务草稿上，返回可直接交给编辑器的副本。
     *
     * 语义刻意做成「覆盖配置字段、保留身份字段」：
     * - 覆盖：标题、类型、载荷、调度参数 —— 这些就是模板要表达的东西
     * - 保留：`id`、`createdAt`（既有任务编辑时不能因套模板而丢身份）
     * - 重置：`lastRunAt` / `lastResult` 清空，避免旧执行结果挂在新配置上误导用户
     * - 归零：`personaId` / `skillId` 置 null —— 模板不知道用户装了哪个助手/技能，
     *   猜一个反而会让任务跑错地方，交给用户在编辑器里自己选
     *
     * @param title 已解析的模板标题文本（UI 层用 `stringResource(labelRes)` 传入）
     * @param payload 已解析的载荷文本（UI 层用 `stringResource(payloadRes)` 传入）
     * @param now 当前时间，用于 `updatedAt`
     */
    fun applyTo(
        base: ScheduledTaskEntity,
        title: String,
        payload: String,
        now: Long
    ): ScheduledTaskEntity = base.copy(
        title = title,
        type = type,
        payload = payload,
        personaId = null,
        skillId = null,
        scheduleType = scheduleType,
        hour = hour,
        minute = minute,
        weekday = weekday,
        intervalMinutes = intervalMinutes,
        enabled = true,
        lastRunAt = null,
        lastResult = null,
        createdAt = if (base.createdAt == 0L) now else base.createdAt,
        updatedAt = now
    )
}

/**
 * 内置模板清单。
 *
 * 选取标准：高频、与具体插件无关、提示词能一句话说清。刻意保持精简（5 条），
 * 列表太长反而让「一键套用」失去意义。
 */
internal object TaskTemplates {

    /** 每日固定时刻的日程提醒。 */
    val DAILY_REMINDER = TaskTemplate(
        id = "daily-reminder",
        labelRes = R.string.task_template_daily_reminder,
        payloadRes = R.string.task_template_daily_reminder_payload,
        type = TASK_TYPE_AI,
        scheduleType = SCHEDULE_DAILY,
        hour = 8,
        minute = 0
    )

    /** 每日定时汇总当天待办。 */
    val DAILY_DIGEST = TaskTemplate(
        id = "daily-digest",
        labelRes = R.string.task_template_daily_digest,
        payloadRes = R.string.task_template_daily_digest_payload,
        type = TASK_TYPE_AI,
        scheduleType = SCHEDULE_DAILY,
        hour = 21,
        minute = 0
    )

    /** 工作日早间的计划梳理。 */
    val WEEKDAY_PLAN = TaskTemplate(
        id = "weekday-plan",
        labelRes = R.string.task_template_weekday_plan,
        payloadRes = R.string.task_template_weekday_plan_payload,
        type = TASK_TYPE_AI,
        scheduleType = SCHEDULE_WEEKLY,
        hour = 9,
        minute = 0,
        weekday = 1
    )

    /** 按固定间隔巡检一次。 */
    val PERIODIC_CHECK = TaskTemplate(
        id = "periodic-check",
        labelRes = R.string.task_template_periodic_check,
        payloadRes = R.string.task_template_periodic_check_payload,
        type = TASK_TYPE_AI,
        scheduleType = SCHEDULE_INTERVAL,
        hour = 8,
        minute = 0,
        intervalMinutes = 180
    )

    /** 每周末的回顾整理。 */
    val WEEKLY_REVIEW = TaskTemplate(
        id = "weekly-review",
        labelRes = R.string.task_template_weekly_review,
        payloadRes = R.string.task_template_weekly_review_payload,
        type = TASK_TYPE_AI,
        scheduleType = SCHEDULE_WEEKLY,
        hour = 20,
        minute = 0,
        weekday = 7
    )

    /** 全部模板，顺序即 UI 展示顺序。 */
    val ALL: List<TaskTemplate> = listOf(
        DAILY_REMINDER,
        DAILY_DIGEST,
        WEEKDAY_PLAN,
        PERIODIC_CHECK,
        WEEKLY_REVIEW
    )

    /** 按 id 取模板；不存在返回 null（供测试与未来深链使用）。 */
    fun byId(id: String): TaskTemplate? = ALL.firstOrNull { it.id == id }
}
