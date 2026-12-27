package com.mobileagent.agent

import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 锚点正文里任务原文的硬上限：太长会挤占历史预算。 */
private const val MAX_ANCHOR_CHARS = 2_000

/** 短指令场景把上文 assistant 结论并入任务起点时，取开头这么多字符。 */
private const val PRIOR_ASSISTANT_CLIP = 1_200

/** 推进式短指令的长度上限：超过这个长度就认为消息本身已带任务，不再回溯上文。 */
private const val CONTINUATION_MAX_CHARS = 30

/** 推进式短指令的识别词：本身不含目标，语义完全依赖上一条 assistant 结论。 */
private val CONTINUATION_WORDS = listOf(
    "开工", "继续", "开始", "可以", "好的", "干吧", "执行", "开搞", "就这样", "按这个",
    "下一步", "往下", "做完", "发下一版", "go", "ok"
)

/** 用户这条消息是不是「推进式短指令」（零信息确认语）。 */
internal fun isContinuationPrompt(text: String): Boolean {
    val t = text.trim()
    if (t.isEmpty() || t.length > CONTINUATION_MAX_CHARS) return false
    return CONTINUATION_WORDS.any { t.contains(it, ignoreCase = true) }
}

/**
 * 任务起点（1.21.12）：锚定对象从「本轮这条消息」上提到「这次任务的目标」。
 *
 * 短指令场景把上文最近一条 assistant 结论一并带上——否则锚点等于把「好，开工」
 * 再重复一遍，模型读完仍不知道要做什么（实测会去 recall_task 翻旧会话，白烧一轮）。
 */
internal fun taskSeedOf(userText: String, priorAssistant: String?): String {
    val task = userText.trim()
    if (task.isEmpty()) return task
    if (!isContinuationPrompt(task) || priorAssistant.isNullOrBlank()) return task
    return "上文已确定的做法：\n" +
        priorAssistant.trim().take(PRIOR_ASSISTANT_CLIP) +
        "\n\n本轮指令：" + task
}

/**
 * 用户消息正文的文本视图：普通消息取 JsonPrimitive 原文；多模态消息（带图）取第一个文本段。
 * 带附件时正文是「userText + 附件渲染块」（见 contentFor），故调用方用前缀比较。
 */
internal fun userMessageText(content: JsonElement?): String? = when (content) {
    is JsonPrimitive -> content.contentOrNull
    is JsonArray -> content.asSequence()
        .mapNotNull { part ->
            (part as? JsonObject)?.get("text")?.let { (it as? JsonPrimitive)?.contentOrNull }
        }
        .firstOrNull { it.isNotBlank() }
    else -> null
}

/** 该条历史消息的正文是否就是 userText（带附件渲染块 / 多模态数组两种形态都认）。 */
internal fun matchesUserText(message: WireMessage, userText: String): Boolean {
    if (message.role != ROLE_USER) return false
    val task = userText.trim()
    if (task.isEmpty()) return false
    val text = userMessageText(message.content) ?: return false
    return text == task || text.startsWith("$task\n")
}

/** 本轮任务原文是否仍在回灌历史里：纯文本、带附件渲染块、多模态数组三种形态都认。 */
internal fun isUserTaskInHistory(userText: String, history: List<WireMessage>): Boolean {
    if (userText.trim().isEmpty()) return true
    return history.any { matchesUserText(it, userText) }
}

/**
 * 任务目标是否仍在回灌历史里（1.21.44）。
 *
 * 与 [isUserTaskInHistory] 只差判定对象，但这个差别就是 bug 本身：传进去的若是「本轮用户
 * 消息」，它此刻必然刚插进 wireHistory，判定恒为 true——「【任务目标】」行于是永远被省略。
 * 长任务几十轮后原文被 `trimHistoryByBudget` 按预算裁出窗口（`minRecentMessages` 只保护
 * 最近几条），模型视野里就只剩工具结果与记忆块，目标彻底消失，它会照着最后一段像指令的
 * 文字（记忆块）行事。改判 [goal] 才能让目标行在真正丢失时重新出现。
 *
 * 比对用「包含目标开头片段」而不是严格相等：历史里的用户消息可能带附件渲染块前缀，
 * 或被摘要/裁剪改写过头尾；严格相等会重新引入 1.21.12 修掉的那类误报。
 *
 * @param goal TaskStateEntity.goal；空目标返回 true（没东西可注入，别塞空行）。
 */
internal fun isTaskGoalInHistory(goal: String?, history: List<WireMessage>): Boolean {
    val probe = goal?.trim().orEmpty()
    if (probe.isEmpty()) return true
    val head = probe.take(GOAL_PROBE_CHARS)
    return history.any { message ->
        if (message.role != ROLE_USER) return@any false
        val text = userMessageText(message.content) ?: return@any false
        text.contains(head)
    }
}

/** [isTaskGoalInHistory] 的探针长度：取目标开头这段字符去历史里找，够长即不会误命中。 */
private const val GOAL_PROBE_CHARS = 120

/**
 * 任务锚点（1.21.7；1.21.12 重做判定、锚定对象与措辞）：
 * 本轮任务原文不在回灌历史里时返回一条 system 正文把它钉回上下文，仍在则返回 null。
 *
 * 与旧实现的三处差别：
 * 1. 判据不再是「content 与 userText 严格相等」。带图消息 content 是 JsonArray、带附件消息
 *    正文被拼了渲染块，严格相等必落空 → **每条带附件/带图的追问都会误报**（实测模型读到
 *    「因裁剪可能已不包含原始任务」后去 recall_task 翻旧会话，白烧一轮）。
 * 2. 锚定对象是 [taskSeed]（任务起点），不是本轮这条消息。
 * 3. 措辞不含「历史被裁剪」这类元信息：模型不该知道自己被裁，否则会先去找任务而不是干活。
 */
internal fun taskAnchorText(
    userText: String,
    history: List<WireMessage>,
    taskSeed: String = userText.trim()
): String? {
    if (userText.isBlank()) return null
    if (isUserTaskInHistory(userText, history)) return null
    val seed = taskSeed.ifBlank { userText.trim() }
    val clipped = seed.take(MAX_ANCHOR_CHARS)
    val ellipsis = if (seed.length > MAX_ANCHOR_CHARS) "\n…（原文更长，此处只截取开头）" else ""
    return "【任务锚点】本次任务的目标是：\n" + clipped + ellipsis +
        "\n\n请继续围绕这个目标推进；最近几轮工具结果是它的执行过程，不是新的任务。"
}
