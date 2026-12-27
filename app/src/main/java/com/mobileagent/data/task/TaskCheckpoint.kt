package com.mobileagent.data.task

import com.mobileagent.model.TASK_FAILED
import com.mobileagent.model.TASK_INTERRUPTED
import com.mobileagent.model.TASK_RUNNING
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 一个计划步骤的持久化形态（存 TaskStateEntity.planJson）。 */
@Serializable
data class TaskStep(
    val id: Int,
    val desc: String,
    /** pending / in_progress / done / failed / blocked */
    val status: String = STEP_PENDING,
    val note: String = ""
)

const val STEP_PENDING = "pending"
const val STEP_IN_PROGRESS = "in_progress"
const val STEP_DONE = "done"
const val STEP_FAILED = "failed"
const val STEP_BLOCKED = "blocked"

/**
 * 任务检查点（RC6：恢复粒度）。
 *
 * 使命：用户中断 / 进程被杀 / 轮次到顶 / 防空转强停之后，「接着做」所需的最小集——
 * 目标、步骤表、已完成动作、产物、最近失败。比旧的 TaskSnapshot（12 条 ×200 字符
 * 工具 digest）信息密度高一个量级，且不会随历史被裁剪而失真。
 *
 * 序列化进 TaskStateEntity.checkpointJson，原地覆盖（只保最新一份）。
 */
@Serializable
data class TaskCheckpoint(
    val goal: String,
    val steps: List<TaskStep> = emptyList(),
    /** 最近成功执行的动作 digest（"write_file app/build.gradle.kts"），时间正序，最多 [MAX_ACTIONS] 条。 */
    val completedActions: List<String> = emptyList(),
    /** 写类成功调用的产物路径/URL 去重，恢复时提示「不要重复执行」。 */
    val artifacts: List<String> = emptyList(),
    /** 最近失败的动作 digest，恢复时避免重蹈。 */
    val lastFailures: List<String> = emptyList(),
    val notes: String? = null,
    val round: Int = 0,
    val savedAt: Long = 0
) {
    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

        fun decode(raw: String?): TaskCheckpoint? = runCatching {
            raw?.takeIf { it.isNotBlank() }?.let { json.decodeFromString(serializer(), it) }
        }.getOrNull()

        /** completedActions 最多保留多少条（更早的丢掉——恢复关注的是最近进展）。 */
        const val MAX_ACTIONS = 20
        /** artifacts 最多保留多少条。 */
        const val MAX_ARTIFACTS = 15
        /** lastFailures 最多保留多少条。 */
        const val MAX_FAILURES = 3
        /** 渲染给模型时的字符硬上限（防止恢复注入挤占上下文预算）。 */
        const val MAX_RENDER_CHARS = 1500
    }
}

/** 检查点/渲染共用的轻量动作记录（AgentRunner 在工具执行后顺手累计）。 */
data class ActionRecord(val name: String, val argsDigest: String, val ok: Boolean) {
    fun describe(): String = "$name $argsDigest"
}

/**
 * 检查点累计器：AgentRunner 持有一个，工具执行后喂 [record]，触发时机到就 [snapshot]。
 * 纯内存类，可单测；落库由 AgentRunner 负责（写 TaskStateEntity.checkpointJson）。
 */
class TaskCheckpointCollector(private var goal: String) {

    private val actions = ArrayDeque<ActionRecord>()
    private val artifacts = LinkedHashSet<String>()
    private var stepSnapshot: List<TaskStep> = emptyList()
    private var notes: String? = null

    /** 写类工具名单：成功调用的参数里出现的路径/URL 记为产物。 */
    private val ARTIFACT_TOOLS = setOf(
        "write_file", "edit_file", "apply_patch", "create_dir", "delete_file",
        "run_shell", "http_fetch", "browser_act", "note_add", "todo_add"
    )

    /** 产物提取：从参数 JSON 里抓 path/url/query 之外的键（宽松，digest 用途）。 */
    private fun artifactOf(name: String, argsJson: String): String? {
        val path = ARTIFACT_KEY_REGEX
            .find(argsJson)?.groupValues?.get(1)
        return path?.takeIf { it.isNotBlank() }
    }

    fun record(name: String, argsJson: String, ok: Boolean, resultText: String) {
        val argsDigest = runCatching {
            // 只取首个参数键值做 digest，避免超长 JSON 撑爆记录
            val m = FIRST_ARG_KEY_REGEX.find(argsJson)
            val key = m?.groupValues?.get(1)
            if (key != null) "$key=${argsJson.take(80)}" else argsJson.take(80)
        }.getOrDefault(argsJson.take(80))
        actions.addLast(ActionRecord(name, argsDigest, ok))
        while (actions.size > TaskCheckpoint.MAX_ACTIONS) actions.removeFirst()
        if (ok && name in ARTIFACT_TOOLS) {
            artifactOf(name, argsJson)?.let { artifact ->
                artifacts += artifact
                while (artifacts.size > TaskCheckpoint.MAX_ARTIFACTS) artifacts.remove(artifacts.first())
            }
        }
        if (!ok) {
            // 失败记录单独瘦身：最多 MAX_FAILURES 条，重复失败同一命令只记一次
            val d = ActionRecord(name, argsDigest, false).describe()
            if (failureDigests.none { it.startsWith(name) && it == d }) failureDigests += d
            while (failureDigests.size > TaskCheckpoint.MAX_FAILURES) failureDigests.removeAt(0)
        }
    }

    private val failureDigests = mutableListOf<String>()

    fun syncSteps(steps: List<TaskStep>) { stepSnapshot = steps }

    /**
     * 目标同步（1.24.7）：模型用 `task(regoal)` 改了目标后，AgentRunner 轮间刷新的快照里
     * 才是新 goal；不同步的话 checkpoint / 恢复注入会一直带 run 开头的旧目标。
     */
    fun syncGoal(goal: String) { this.goal = goal }

    fun syncNotes(value: String?) { notes = value?.takeIf { it.isNotBlank() } }

    fun snapshot(round: Int, now: Long): TaskCheckpoint = TaskCheckpoint(
        goal = goal,
        steps = stepSnapshot,
        completedActions = actions.filter { it.ok }.map { it.describe() },
        artifacts = artifacts.toList(),
        lastFailures = failureDigests.toList(),
        notes = notes,
        round = round,
        savedAt = now
    )

    companion object {
        private val ARTIFACT_KEY_REGEX = Regex("\"(?:path|url|file|target)\"\\s*:\\s*\"([^\"]{1,200})\"")
        private val FIRST_ARG_KEY_REGEX = Regex("\"(\\w+)\"\\s*:")
    }
}

/**
 * 检查点 → 模型可读文本（恢复注入用）。
 *
 * 与 [TaskSnapshot.renderForModel] 的分工：那是「从消息流提炼」的旧路径（无 TaskState 的
 * 老会话回退用）；本函数是「从结构化状态渲染」的新路径，信息更全、更省。
 */
private fun safeTakeChars(text: String, maxChars: Int): String {
    if (maxChars <= 0 || text.isEmpty()) return ""
    if (text.length <= maxChars) return text
    val cut = if (Character.isHighSurrogate(text[maxChars - 1])) maxChars - 1 else maxChars
    return text.substring(0, cut)
}

fun renderCheckpointForModel(cp: TaskCheckpoint): String {
    val header = "以下是一次未完成任务的结构化检查点，请接着推进。\n" +
        "任务目标：" + safeTakeChars(cp.goal, 600) + "\n"
    val stepsPart = if (cp.steps.isNotEmpty()) {
        buildString {
            val done = cp.steps.count { it.status == STEP_DONE }
            append("计划步骤（已完成 ").append(done).append('/').append(cp.steps.size).append("）：\n")
            cp.steps.forEach { step ->
                val mark = when (step.status) {
                    STEP_DONE -> "✓"
                    STEP_IN_PROGRESS -> "→"
                    STEP_FAILED -> "✗"
                    STEP_BLOCKED -> "⊘"
                    else -> "·"
                }
                append(mark).append(' ').append(safeTakeChars(step.desc, 120))
                if (step.note.isNotBlank()) append("（").append(safeTakeChars(step.note, 80)).append('）')
                append('\n')
            }
        }
    } else ""
    val completedPart = if (cp.completedActions.isNotEmpty()) {
        buildString {
            append("已完成的操作（不要再重复执行）：")
            cp.completedActions.takeLast(10).forEach { append("\n- ").append(safeTakeChars(it, 120)) }
            append('\n')
        }
    } else ""
    val artifactsPart = if (cp.artifacts.isNotEmpty()) {
        "已产出的产物：" + cp.artifacts.take(8).joinToString("、") { safeTakeChars(it, 60) } + "\n"
    } else ""
    val failuresPart = if (cp.lastFailures.isNotEmpty()) {
        buildString {
            append("最近失败（避免重蹈）：")
            cp.lastFailures.forEach { append("\n- ").append(safeTakeChars(it, 120)) }
            append('\n')
        }
    } else ""
    val notesPart = cp.notes?.takeIf { it.isNotBlank() }?.let { "备注：${safeTakeChars(it, 200)}\n" }.orEmpty()

    // 按结构化分段优先级组装：超限时优先整段丢弃「已完成的操作」，避免字符串扫描误伤正文或吞掉最近失败/备注
    val full = header + stepsPart + completedPart + artifactsPart + failuresPart + notesPart
    val body = when {
        full.length <= TaskCheckpoint.MAX_RENDER_CHARS -> full
        else -> {
            val withoutCompleted = header + stepsPart + artifactsPart + failuresPart + notesPart
            if (withoutCompleted.length <= TaskCheckpoint.MAX_RENDER_CHARS) {
                withoutCompleted
            } else {
                safeTakeChars(withoutCompleted, TaskCheckpoint.MAX_RENDER_CHARS)
            }
        }
    }
    return body.let { text ->
    // 结尾统一行为指引（放在 .let 里避免上面的截断逻辑把它算进预算后又被裁掉）
    text + "请先对照检查点确认进度（必要时用 task 工具更新步骤），然后继续完成剩余部分；" +
        "用户本条消息若有新意图，以新意图为准。"
    }
}

/**
 * TaskStateEntity.status → 旧 TaskSnapshot 语义的「可恢复」判断。
 * COMPLETED 的任务不进恢复路径。
 */
fun isRecoverableStatus(status: String): Boolean =
    status in setOf(TASK_RUNNING, TASK_FAILED, TASK_INTERRUPTED)