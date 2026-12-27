package com.mobileagent.ui.chat

import com.mobileagent.data.task.STEP_BLOCKED
import com.mobileagent.data.task.STEP_DONE
import com.mobileagent.data.task.STEP_FAILED
import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.data.task.TaskStep

/**
 * 「任务进度」步骤条的展示规则（纯逻辑，无 Compose / Android 依赖，可 JVM 单测）。
 *
 * 为什么单独抽出来：步骤条的难点不是画，而是「长计划怎么收」。一次 plan 常有 8~15 步，
 * 全列出来会把气泡撑长；只列当前一步又让用户失去上下文。这里的取舍是：已完成折成计数，
 * 未开始折成计数，中间保留一个窗口（当前步 ± 少量邻步）。
 */
internal object TaskProgress {

    /** 窗口内最多保留多少个尚未开始/正在进行的步骤（已完成一律折成计数）。 */
    const val VISIBLE_WINDOW = 4

    /**
     * 第一处需要显示的步骤在列表中的下标；没有 in_progress 时返回首个未完成步骤的下标。
     *
     * 全部完成时返回 [List.size]（＝没有需要显示的步骤，[window] 随之返回空）：
     * 调用方此时本就不会渲染（[isFinished] 为 true），返回一个「合法但越界前一位」的下标
     * 比返回 0 更不容易被误用成「从头再来一遍」。
     */
    fun focusIndex(steps: List<TaskStep>): Int {
        if (steps.isEmpty()) return 0
        val inProgress = steps.indexOfFirst { it.status == STEP_IN_PROGRESS }
        if (inProgress >= 0) return inProgress
        val firstUnfinished = steps.indexOfFirst { it.status != STEP_DONE }
        return if (firstUnfinished >= 0) firstUnfinished else steps.size
    }

    /**
     * 窗口：[focusIndex, focusIndex+VISIBLE_WINDOW) 这一段里**未完成**的步骤。
     *
     * 两点取舍：
     * - 不往回取（focus 之前要么已完成、要么是不该再强调的旧断点），否则「当前步」会被推离视觉中心；
     * - 段内再滤掉 done：正常推进下 focus 之后很少夹 done，但 plan 被局部回写时会出现，
     *   滤掉后同一行不会既被计数代表、又被逐行列出。
     *
     * 不越界：上界取 `min(focus + VISIBLE_WINDOW, size)`，故结果长度恒 ≤ VISIBLE_WINDOW 且 ≤ size。
     */
    fun window(steps: List<TaskStep>): List<TaskStep> {
        if (steps.isEmpty()) return emptyList()
        val focus = focusIndex(steps).coerceIn(0, steps.size)
        val end = minOf(focus + VISIBLE_WINDOW, steps.size)
        if (focus >= end) return emptyList()
        return steps.subList(focus, end).filter { it.status != STEP_DONE }
    }

    /**
     * 当前进行到第几步（1 基，给「第 x/y 步」文案用）。
     *
     * 口径必须与 [focusIndex] 完全同源——标题里的序号与窗口首行是同一件事，
     * 两者各算一套就是「标题说第 2 步、下面列的却是第 1 步」的成因（1.23.93）：
     * 旧实现无 in_progress 时用「已完成数 + 1」，一旦计划里有 failed/blocked（不是 done），
     * 算出来的序号会比 [focusIndex] 偏后，标题与列表对不上。
     */
    fun currentOrdinal(steps: List<TaskStep>): Int {
        if (steps.isEmpty()) return 0
        // focusIndex 全部完成时返回 size（越界前一位），故这里用 coerceIn 夹回 [1, size]，
        // 文案不会冒出「第 9/8 步」。
        return (focusIndex(steps) + 1).coerceIn(1, steps.size)
    }

    /** 已完成数（含 failed/blocked 吗？—— 不含：失败与阻塞不算完成）。 */
    fun doneCount(steps: List<TaskStep>): Int = steps.count { it.status == STEP_DONE }

    /** 失败 / 受阻的步骤数（独立于 done 计数，UI 要单独提示，不能与「未开始」同形）。 */
    fun issueCount(steps: List<TaskStep>): Int =
        steps.count { it.status == STEP_FAILED || it.status == STEP_BLOCKED }

    /**
     * [window] 之前被折叠掉的步骤数——UI 用它补一行「前面还有 N 步」。
     *
     * 为什么必须有这行：窗口从当前步往后只开 [VISIBLE_WINDOW] 行，第 1~7 步在长计划里
     * 一行都不显示；用户看到「第 8/12 步」下面却只有 4 行，会判定「进度没显示全」。
     * 折叠本身是对的（否则气泡被撑长），错的是**不告知**——这里把被折叠的数量交回给 UI。
     *
     * 参数 [visible] 允许调用方复用已算好的窗口，避免重复计算。
     * 窗口为空（全部收尾）时返回 0：此时本来就不逐行列出，不该冒出折叠提示。
     */
    fun hiddenBefore(
        steps: List<TaskStep>,
        visible: List<TaskStep> = window(steps)
    ): Int {
        if (steps.isEmpty() || visible.isEmpty()) return 0
        val firstId = visible.first().id
        return steps.indexOfFirst { it.id == firstId }.coerceAtLeast(0)
    }

    /**
     * [window] 之后还被藏起来的步骤数——UI 用它补一行「后面还有 N 步未显示」。
     *
     * 与 [hiddenBefore] 对称：窗口末尾之后（含窗口内被滤掉的 done 之后的）全部计入。
     */
    fun hiddenAfter(
        steps: List<TaskStep>,
        visible: List<TaskStep> = window(steps)
    ): Int {
        if (steps.isEmpty() || visible.isEmpty()) return 0
        val lastId = visible.last().id
        val idx = steps.indexOfLast { it.id == lastId }
        if (idx < 0) return 0
        return (steps.size - idx - 1).coerceAtLeast(0)
    }

    /**
     * 是否全部收尾：收尾后步骤条可整条退场。
     *
     * 判定比「没有 pending / in_progress」更严一点：failed / blocked 也算未收尾。
     * 理由——失败或阻塞的步骤必须留在屏幕上让用户看到断点在哪一步；真正的「任务结束」
     * 由数据源兜底（[com.mobileagent.data.repo.ChatRepository.observeActiveTaskState] 只观察
     * status='RUNNING' 的任务，任务转入终态后 steps 直接变空，步骤条自然退场）。
     * 空列表视为已收尾（调用方用空列表判空即可，不依赖本值）。
     */
    fun isFinished(steps: List<TaskStep>): Boolean = steps.all { it.status == STEP_DONE }
}
