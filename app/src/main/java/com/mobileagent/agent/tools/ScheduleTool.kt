package com.mobileagent.agent.tools

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.currentRunPersonaIdOr
import com.mobileagent.agent.stringArg
import com.mobileagent.data.repo.ScheduledTaskRepository
import com.mobileagent.model.SCHEDULE_DAILY
import com.mobileagent.model.SCHEDULE_INTERVAL
import com.mobileagent.model.SCHEDULE_WEEKLY
import com.mobileagent.model.ScheduledTaskEntity
import com.mobileagent.model.TASK_TYPE_AI
import com.mobileagent.model.TASK_TYPE_SHELL
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 让 AI 管理定时任务（1.23.40）。
 *
 * 删除是硬删除（库行 + 系统闹钟一起取消），不可恢复，因此 [needsConfirmation] 对 delete
 * 返回 true，走确认浮层；其余动作（列出/新建/改时间/启停/立即跑）直接执行。
 */
class ScheduleTool(
    private val repository: ScheduledTaskRepository,
    private val activePersonaId: () -> Long? = { null },
    /** 确认卡文案；默认中文兜底，应用内装配传 [AndroidPreviewStrings]。 */
    private val strings: PreviewStrings = DefaultPreviewStrings
) : AgentTool {

    /**
     * 当前助手 id：run 内取启动快照，非 run 上下文（插件桥 / 单测直调）回退全局取值。
     *
     * 原先实时读全局：用户途中切助手，正在跑的任务把定时任务建到新助手名下
     * （也可能落全局池），事后按助手筛选就找不到了。
     */
    private suspend fun persona(): Long? =
        currentRunPersonaIdOr(activePersonaId())

    override val name = "schedule"
    override val description =
        "管理定时任务：list 列出、create 新建、update 修改、delete 删除（不可恢复，需确认）、" +
            "toggle 启用/停用、run_now 立即执行一次。任务类型 ai=到点让 AI 执行提示词。" +
            "shell 任务用系统 shell 直接跑命令，只能由用户在「设置 → 定时任务」里创建，本工具不代办。" +
            "时间模式 daily（每天 HH:mm）/ weekly（每周几 HH:mm）/ interval（每 N 分钟）"

    override val requiredArgs = listOf("action")

    override val confirmPerCall: Boolean get() = true

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "list / create / update / delete / toggle / run_now")
        }
        putJsonObject("id") {
            put("type", "integer")
            put("description", "update / delete / toggle / run_now：任务 id（list 中可见）")
        }
        putJsonObject("title") {
            put("type", "string")
            put("description", "create：任务标题；update：新标题")
        }
        putJsonObject("prompt") {
            put("type", "string")
            put("description", "create/update：任务内容。type=ai 时是给 AI 的提示词；type=shell 时是要执行的命令")
        }
        putJsonObject("type") {
            put("type", "string")
            put("description", "ai（shell 任务只能用户在设置页创建）")
        }
        putJsonObject("schedule_type") {
            put("type", "string")
            put("description", "daily / weekly / interval，默认 daily")
        }
        putJsonObject("hour") {
            put("type", "integer")
            put("description", "daily/weekly：小时 0..23，默认 8")
        }
        putJsonObject("minute") {
            put("type", "integer")
            put("description", "daily/weekly：分钟 0..59，默认 0")
        }
        putJsonObject("weekday") {
            put("type", "integer")
            put("description", "weekly：星期几 1=周一 … 7=周日，默认 1")
        }
        putJsonObject("interval_minutes") {
            put("type", "integer")
            put("description", "interval：间隔分钟数（≥15），默认 60")
        }
        putJsonObject("enabled") {
            put("type", "boolean")
            put("description", "create/update：是否启用，默认 true")
        }
    }

    override suspend fun needsConfirmation(args: JsonObject): Boolean {
        if (args.stringArg("action") != "delete") return false
        val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return false
        return repository.get(id) != null
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        when (val action = args.stringArg("action", "list")) {
            "list" -> listAll()
            "create" -> create(args)
            "update" -> update(args)
            "delete" -> delete(args)
            "toggle" -> toggle(args)
            "run_now" -> runNow(args)
            else -> ToolResult.error("未知 action: $action（可用 list / create / update / delete / toggle / run_now）")
        }
    }

    /** 确认卡片：把要删的任务原样展示，避免只看到 id。 */
    override suspend fun preview(args: JsonObject): String? {
        if (args.stringArg("action") != "delete") return null
        val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return null
        val task = repository.get(id) ?: return strings.scheduleDeleteNotFound(id)
        return strings.scheduleDeleteConfirm(task.title, task.id)
    }

    // ---------------------------------------------------------------- list

    private suspend fun listAll(): ToolResult {
        val tasks = repository.observeAll().first()
        if (tasks.isEmpty()) return ToolResult.ok("(暂无定时任务)")
        return ToolResult.ok(tasks.joinToString("\n") { task ->
            val whenText = when (task.scheduleType) {
                SCHEDULE_DAILY -> "每天 %02d:%02d".format(Locale.US, task.hour, task.minute)
                SCHEDULE_WEEKLY -> "每周%s %02d:%02d".format(Locale.US, weekdayLabel(task.weekday), task.hour, task.minute)
                SCHEDULE_INTERVAL -> "每 ${task.intervalMinutes} 分钟"
                else -> task.scheduleType
            }
            val state = if (task.enabled) "启用" else "停用"
            val last = task.lastRunAt?.let { "，上次 ${formatTime(it)}" } ?: ""
            "[${task.id}] ${task.title} | ${task.type} | $whenText | $state$last\n    ${task.payload.take(80)}"
        })
    }

    // ---------------------------------------------------------------- create

    private suspend fun create(args: JsonObject): ToolResult {
        val title = args.stringArg("title").trim()
        if (title.isEmpty()) return ToolResult.error("create 需要 title")
        val payload = args.stringArg("prompt").trim()
        if (payload.isEmpty()) return ToolResult.error("create 需要 prompt")

        val type = args.stringArg("type", TASK_TYPE_AI).trim().lowercase()
        if (type == TASK_TYPE_SHELL) return shellRefusal()
        if (type != TASK_TYPE_AI) {
            return ToolResult.error("type 只能是 ai：$type（shell 任务只能由用户在设置页创建）")
        }
        val scheduleType = args.stringArg("schedule_type", SCHEDULE_DAILY).trim().lowercase()
        if (scheduleType !in setOf(SCHEDULE_DAILY, SCHEDULE_WEEKLY, SCHEDULE_INTERVAL)) {
            return ToolResult.error("schedule_type 只能是 daily / weekly / interval：$scheduleType")
        }
        val hour = intArg(args, "hour", 8) ?: return ToolResult.error("hour 不是有效整数：${args.stringArg("hour")}")
        val minute = intArg(args, "minute", 0) ?: return ToolResult.error("minute 不是有效整数：${args.stringArg("minute")}")
        val weekday = intArg(args, "weekday", 1) ?: return ToolResult.error("weekday 不是有效整数：${args.stringArg("weekday")}")
        val interval = intArg(args, "interval_minutes", 60)
            ?: return ToolResult.error("interval_minutes 不是有效整数：${args.stringArg("interval_minutes")}")
        validateTime(hour, minute, weekday, interval, scheduleType)?.let { return ToolResult.error(it) }
        val enabled = parseBool(args.stringArg("enabled", "true"))
            ?: return ToolResult.error("enabled 不是有效开关：${args.stringArg("enabled")}")

        val now = System.currentTimeMillis()
        val task = ScheduledTaskEntity(
            title = title,
            type = type,
            payload = payload,
            personaId = persona(),
            scheduleType = scheduleType,
            hour = hour,
            minute = minute,
            intervalMinutes = interval,
            weekday = weekday,
            enabled = enabled,
            createdAt = now,
            updatedAt = now
        )
        val id = repository.add(task)
        return ToolResult.ok("已创建定时任务「$title」(id=$id)：${describe(scheduleType, hour, minute, weekday, interval)}")
    }

    // ---------------------------------------------------------------- update

    private suspend fun update(args: JsonObject): ToolResult {
        val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: return ToolResult.error("update 需要 id")
        val old = repository.get(id) ?: return ToolResult.error("未找到任务 id=$id")

        val title = args.stringArg("title").trim().ifEmpty { old.title }
        val payload = args.stringArg("prompt").trim().ifEmpty { old.payload }
        val type = args.stringArg("type").trim().lowercase().ifEmpty { old.type }
        // 用户建的 shell 任务同样不能由模型改写命令或执行
        if (old.type == TASK_TYPE_SHELL || type == TASK_TYPE_SHELL) return shellRefusal()
        if (type != TASK_TYPE_AI) {
            return ToolResult.error("type 只能是 ai：$type（shell 任务只能由用户在设置页创建）")
        }
        val scheduleType = args.stringArg("schedule_type").trim().lowercase().ifEmpty { old.scheduleType }
        if (scheduleType !in setOf(SCHEDULE_DAILY, SCHEDULE_WEEKLY, SCHEDULE_INTERVAL)) {
            return ToolResult.error("schedule_type 只能是 daily / weekly / interval：$scheduleType")
        }
        val hour = intArg(args, "hour", old.hour) ?: return ToolResult.error("hour 不是有效整数：${args.stringArg("hour")}")
        val minute = intArg(args, "minute", old.minute)
            ?: return ToolResult.error("minute 不是有效整数：${args.stringArg("minute")}")
        val weekday = intArg(args, "weekday", old.weekday)
            ?: return ToolResult.error("weekday 不是有效整数：${args.stringArg("weekday")}")
        val interval = intArg(args, "interval_minutes", old.intervalMinutes)
            ?: return ToolResult.error("interval_minutes 不是有效整数：${args.stringArg("interval_minutes")}")
        validateTime(hour, minute, weekday, interval, scheduleType)?.let { return ToolResult.error(it) }
        val enabled = parseBool(args.stringArg("enabled", old.enabled.toString()))
            ?: return ToolResult.error("enabled 不是有效开关：${args.stringArg("enabled")}")

        val updated = old.copy(
            title = title,
            type = type,
            payload = payload,
            scheduleType = scheduleType,
            hour = hour,
            minute = minute,
            weekday = weekday,
            intervalMinutes = interval,
            enabled = enabled,
            updatedAt = System.currentTimeMillis()
        )
        if (updated == old) return ToolResult.error("没有可应用的修改")
        repository.update(updated)
        return ToolResult.ok("已更新任务「${updated.title}」(id=$id)：${describe(scheduleType, hour, minute, weekday, interval)}")
    }

    // ---------------------------------------------------------------- delete / toggle / run

    private suspend fun delete(args: JsonObject): ToolResult {
        val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: return ToolResult.error("delete 需要 id")
        val task = repository.get(id) ?: return ToolResult.error("未找到任务 id=$id")
        repository.delete(id)
        return ToolResult.ok("已删除定时任务「${task.title}」(id=$id)")
    }

    private suspend fun toggle(args: JsonObject): ToolResult {
        val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: return ToolResult.error("toggle 需要 id")
        val task = repository.get(id) ?: return ToolResult.error("未找到任务 id=$id")
        val updated = task.copy(enabled = !task.enabled, updatedAt = System.currentTimeMillis())
        repository.update(updated)
        return ToolResult.ok("已${if (updated.enabled) "启用" else "停用"}任务「${task.title}」(id=$id)")
    }

    private suspend fun runNow(args: JsonObject): ToolResult {
        val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: return ToolResult.error("run_now 需要 id")
        val task = repository.get(id) ?: return ToolResult.error("未找到任务 id=$id")
        // 用户建 shell 任务是为了按自己的计划跑，不该让模型顺手触发
        if (task.type == TASK_TYPE_SHELL) return shellRefusal()
        repository.runNow(id)
        return ToolResult.ok("已提交立即执行「${task.title}」(id=$id)，结果会在任务记录里更新")
    }

    // ---------------------------------------------------------------- helpers

    /** shell 任务走 `/system/bin/sh -c`，不经过命令白名单与工具权限，开放给模型等于任意命令执行。 */
    private fun shellRefusal(): ToolResult = ToolResult.error(
        "shell 任务不开放对话创建/修改/触发：它用系统 shell 直接执行命令，" +
            "会绕过命令白名单与工具权限。请让用户在「设置 → 定时任务」里手动创建或运行；" +
            "对话内只支持 ai 类型任务。"
    )

    private fun parseBool(raw: String): Boolean? = when (raw.trim().lowercase()) {
        "true", "1", "on", "yes", "是", "开" -> true
        "false", "0", "off", "no", "否", "关" -> false
        else -> null
    }

    /** 显式传了非法值就报错：静默回退默认值会让模型以为改成功了。 */
    private fun intArg(args: JsonObject, key: String, fallback: Int): Int? {
        val raw = args.stringArg(key).trim()
        if (raw.isEmpty()) return fallback
        return raw.toIntOrNull()
    }

    private fun validateTime(hour: Int, minute: Int, weekday: Int, interval: Int, scheduleType: String): String? {
        if (hour !in 0..23) return "hour 必须在 0..23：$hour"
        if (minute !in 0..59) return "minute 必须在 0..59：$minute"
        if (weekday !in 1..7) return "weekday 必须在 1..7（1=周一）：$weekday"
        if (scheduleType == SCHEDULE_INTERVAL && interval < 15) return "interval_minutes 不能小于 15：$interval"
        return null
    }

    private fun describe(scheduleType: String, hour: Int, minute: Int, weekday: Int, interval: Int): String =
        when (scheduleType) {
            SCHEDULE_DAILY -> "每天 %02d:%02d".format(Locale.US, hour, minute)
            SCHEDULE_WEEKLY -> "每周%s %02d:%02d".format(Locale.US, weekdayLabel(weekday), hour, minute)
            else -> "每 $interval 分钟"
        }

    private fun weekdayLabel(day: Int): String =
        listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日").getOrElse(day - 1) { "周$day" }

    private fun formatTime(epochMs: Long): String =
        java.time.Instant.ofEpochMilli(epochMs)
            .atZone(java.time.ZoneId.systemDefault())
            .format(SCHEDULE_TIME_FMT)

    private companion object {
        val SCHEDULE_TIME_FMT: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
    }
}
