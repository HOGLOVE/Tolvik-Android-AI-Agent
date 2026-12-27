package com.mobileagent.data.task

import com.mobileagent.model.TaskStateEntity
import com.mobileagent.util.WireJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/**
 * 任务状态块的渲染与维护（RC1：任务状态显式化）。
 *
 * 职能：把 TaskStateEntity 渲染成每轮注入的系统提示（第 0 层常驻块，任何裁剪都碰不到），
 * 并吸收原 [taskAnchorText] 的职能——任务原文仍在历史里时省略「目标」行，避免重复。
 *
 * 纯逻辑实现，便于单测。
 */
object TaskStateBlock {

    private val json = WireJson.parsing

    /** 状态块字符硬上限（超限从 notes/目标尾部裁，不牺牲步骤表）。 */
    const val MAX_CHARS = 1_200

    /** 目标展示上限（与旧 taskAnchorText 的 MAX_ANCHOR_CHARS 对齐）。 */
    private const val MAX_GOAL_CHARS = 2_000

    /** 待办步骤最多展示几条（防止巨型计划吃满块预算）。 */
    private const val MAX_PENDING_SHOWN = 5

    /** 解析 planJson；坏数据一律当无计划处理，不抛。 */
    fun parseSteps(planJson: String?): List<TaskStep> = runCatching {
        planJson?.takeIf { it.isNotBlank() }
            ?.let { json.decodeFromString(ListSerializer(TaskStep.serializer()), it) }
    }.getOrNull().orEmpty()

    fun encodeSteps(steps: List<TaskStep>): String =
        json.encodeToString(ListSerializer(TaskStep.serializer()), steps)

    /** 解析 constraintsJson（字符串数组）；坏数据当无约束。 */
    fun parseConstraints(constraintsJson: String?): List<String> = runCatching {
        constraintsJson?.takeIf { it.isNotBlank() }
            ?.let { json.decodeFromString(ListSerializer(String.serializer()), it) }
    }.getOrNull().orEmpty()

    /** pin 上限：约束最多几条（超过提示模型先解 pin）。 */
    const val MAX_CONSTRAINTS = 5

    /**
     * regoal 写进 goal 的固定前缀（1.21.40，P2-5）。
     *
     * 两个作用：① 防漂移——模型不能悄悄改目标，必须显式声明这是「应用户要求」的修改；
     * ② 作标记——`isRegoaledGoal()` 靠它判定「目标已不是本轮用户消息原文」，
     * 从而在渲染时强制补回目标行（见 [render] 的 `taskStillInHistory` 说明）。
     */
    const val REGOAL_PREFIX = "（应用户要求修改目标）"

    /** 目标是否被 regoal 改写过（纯函数，便于单测）。 */
    fun isRegoaledGoal(goal: String?): Boolean =
        goal?.trimStart()?.startsWith(REGOAL_PREFIX) == true

    /**
     * 渲染状态块正文。
     *
     * @param taskStillInHistory 任务原文是否仍在回灌历史里（是则省略「目标」行，
     *   沿用旧 taskAnchorText 的「不重复注入原文」语义）
     */
    fun render(
        state: TaskStateEntity,
        taskStillInHistory: Boolean,
        round: Int? = null,
        currentUserText: String? = null
    ): String {
        val steps = parseSteps(state.planJson)
        val constraints = parseConstraints(state.constraintsJson)
        val showGoal = !taskStillInHistory || isRegoaledGoal(state.goal)
        val latestUser = currentUserText?.trim()?.takeIf { it.isNotEmpty() }

        fun buildBody(goalBudget: Int, includeNotes: Boolean): String = buildString {
            // 显式钉住本轮真实最新用户输入，避免状态块与工具回灌后模型把旧目标误判成最新用户消息。
            if (latestUser != null) {
                append("【本轮最新用户输入】\n").append(latestUser.take(200))
                if (latestUser.length > 200) append("…")
                append('\n')
            }
            // regoal 后「原文仍在历史里」这个前提不再成立：历史里留的是**旧**目标，
            // 新目标只存在于 TaskStateEntity。若继续按 taskStillInHistory 省略目标行，
            // 模型看到的历史与新目标互相矛盾，改目标这件事等于没发生。故强制补渲染。
            if (showGoal && goalBudget > 0) {
                append("【任务目标】\n").append(state.goal.take(goalBudget))
                if (state.goal.length > goalBudget) append("\n…（原文更长，此处只截取开头）")
                append('\n')
            }
            if (steps.isNotEmpty()) {
                val done = steps.filter { it.status == STEP_DONE }
                val inProgress = steps.filter { it.status == STEP_IN_PROGRESS }
                val pending = steps.filter {
                    it.status == STEP_PENDING || it.status == STEP_BLOCKED
                }
                append("【任务进度】\n")
                // 保留 round 参数签名以兼容现有调用方，但不拼入提示正文：
                // 每轮变化会直接撕裂相邻工具轮的前缀缓存。
                if (done.isNotEmpty()) {
                    append("已完成：").append(done.joinToString("；") { "[#${it.id}] ${it.desc.take(60)}" }).append('\n')
                }
                if (inProgress.isNotEmpty()) {
                    append("进行中：").append(inProgress.joinToString("；") { "[#${it.id}] ${it.desc.take(60)}" }).append('\n')
                }
                if (pending.isNotEmpty()) {
                    append("待办：")
                    pending.take(MAX_PENDING_SHOWN).forEach { append("\n- [#${it.id}] ").append(it.desc.take(80)) }
                    if (pending.size > MAX_PENDING_SHOWN) {
                        append("\n…（还有 ").append(pending.size - MAX_PENDING_SHOWN).append(" 项）")
                    }
                    append('\n')
                }
            } else {
                // 无计划也要给一句进度语义，否则模型无从对账。
                // 1.21.40（P2-7①）：措辞从「请先 plan」升级为显式的一次性动作要求——
                // 实测模型读「复杂任务请先 plan」当成背景说明直接跳过，长任务 plan 覆盖率低。
                // 这里刻意不新增独立消息注入：往 wireHistory 插 ROLE_USER 会打乱本轮用户消息
                // 定位（buildMessages 靠正文匹配找 userIndex），也会破坏前缀缓存，收益不值。
                append("【任务进度】模型未提交步骤清单。\n")
                append("若本任务需要 3 次以上工具调用才能完成，第一轮就必须先调用 ")
                append("task(action=plan, steps=[...]) 列出步骤再动手；闲聊或单步任务可忽略本条。\n")
            }
            if (constraints.isNotEmpty()) {
                append("【关键约束】\n")
                constraints.forEach { append("- ").append(it.take(200)).append('\n') }
            }
            if (includeNotes) {
                state.notes?.takeIf { it.isNotBlank() }?.let {
                    append("【备注】").append(it.take(200)).append('\n')
                }
            }
            append("以上为系统维护的任务状态快照，不是用户新发的消息；进度仅通过 task 工具静默更新，不要在回复正文里反复播报「第几步 / 继续第几步 / 已完成」。")
        }

        val full = buildBody(goalBudget = MAX_GOAL_CHARS, includeNotes = true)
        if (full.length <= MAX_CHARS) return full

        // 超限：先砍 notes（保留末尾提示语），再按剩余预算收缩目标尾部，保住步骤表、约束与末尾指令
        val withoutNotes = buildBody(goalBudget = MAX_GOAL_CHARS, includeNotes = false)
        if (withoutNotes.length <= MAX_CHARS) return withoutNotes

        if (showGoal) {
            val baseWithoutGoal = buildBody(goalBudget = 0, includeNotes = false)
            val goalOverhead = "【任务目标】\n\n…（原文更长，此处只截取开头）\n".length
            val remainingForGoal = MAX_CHARS - baseWithoutGoal.length - goalOverhead
            if (remainingForGoal >= 20) {
                val shrunk = buildBody(goalBudget = remainingForGoal, includeNotes = false)
                if (shrunk.length <= MAX_CHARS) return shrunk
            } else if (baseWithoutGoal.length <= MAX_CHARS) {
                return baseWithoutGoal
            }
        }
        return withoutNotes.take(MAX_CHARS) + "\n…（状态块超限已截断）"
    }

    /**
     * 本次 run 是否值得建 TaskState：闲聊（极短、无任务动词、无附件）不建。
     * 兜底判断，允许误建（无害，只是多一行状态块），不允许漏建复杂任务。
     */
    fun shouldCreateTask(userText: String): Boolean {
        val t = userText.trim()
        if (t.isEmpty()) return false
        if (t.length >= 50) return true
        // 简短疑问句（如「技能提交干嘛」「技能提交干嘛？」）属于解释/澄清，不应误建任务并污染 goal。
        val strongQuestionWords = listOf("干嘛", "干什么", "什么意思", "怎么回事")
        val softQuestionWords = listOf("为什么", "吗")
        val hasQuestionMark = t.endsWith("?") || t.endsWith("？")
        val isShortQuestion = (t.length < 20 && strongQuestionWords.any { t.contains(it) }) ||
            (t.length < 24 && hasQuestionMark && (strongQuestionWords + softQuestionWords).any { t.contains(it) })
        if (isShortQuestion) return false
        val taskVerbs = listOf(
            "帮我", "实现", "修复", "编译", "构建", "运行", "测试", "部署", "分析", "调研",
            "总结", "生成", "修改", "重构", "检查", "抓取", "搜索", "下载", "上传", "写一",
            "做一", "继续", "完成", "整理", "对比", "安装", "配置", "打包",
            "提交", "git commit", "翻译"
        )
        return taskVerbs.any { t.contains(it, ignoreCase = true) }
    }

    /** 自动记忆抽取/其他路径的约束句式启发：用户消息里像是在给硬约束的句子。 */
    fun looksLikeConstraint(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 60) return false
        val markers = listOf("不要", "必须", "只能", "不能", "禁止", "务必", "一定")
        return markers.any { t.contains(it) }
    }

    // 供 TaskTool 复用的编码入口（避免直接暴露 json 实例）
    fun encodeConstraints(items: List<String>): String =
        json.encodeToString(ListSerializer(String.serializer()), items.take(MAX_CONSTRAINTS))
}
