package com.mobileagent.ui.chat

import kotlinx.coroutines.Job

/**
 * 每个会话一份的「运行占位」，替代 1.21.50 之前的单个 `runJob` 字段。
 *
 * 为什么要有它：ViewModel 由 Activity 共享，而旧实现只有一个 `runJob` + 一个布尔 `running`，
 * 于是「会话 A 在跑」会直接挡住「会话 B 发消息」，切到别的会话再发还会把 A 的 job 覆盖掉
 * （问题 2）。改成按 sessionId 占位后：
 * - 同一个会话同时只能跑一条（再发就入队，保持原口径）；
 * - 不同会话可并行，最多 [maxConcurrent] 条，超出的转排队；
 * - 待确认的工具调用按会话归属，只弹给当前会话，不会串到别的会话上。
 *
 * 线程约定：只在主线程（viewModelScope）调用，内部用 [LinkedHashMap] 保持占位顺序。
 */
class RunController(private val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT) {

    /** sessionId → 该会话的 job；刚 [reserve] 尚未 [attach] 时值为 null。 */
    private val slots = LinkedHashMap<Long, Job?>()

    /** sessionId → 该会话挂起的工具确认（同一会话同时只有一条在跑，故最多一个）。 */
    private val pendings = HashMap<Long, PendingConfirmation>()

    /** 正在跑的会话数。 */
    val size: Int get() = slots.size

    fun isRunning(sessionId: Long?): Boolean = sessionId != null && slots.containsKey(sessionId)

    fun atCapacity(): Boolean = slots.size >= maxConcurrent

    fun runningSessionIds(): Set<Long> = slots.keys.toSet()

    /**
     * 占位。同会话已在跑、或已达并发上限时返回 false（调用方据此转排队）。
     */
    fun reserve(sessionId: Long): Boolean {
        if (slots.containsKey(sessionId)) return false
        if (atCapacity()) return false
        slots[sessionId] = null
        return true
    }

    /** 绑定协程句柄；预留槽若已被取消，立即取消迟到的 Job，防止任务复活。 */
    fun attach(sessionId: Long, job: Job) {
        if (slots.containsKey(sessionId)) {
            slots[sessionId] = job
        } else {
            // 占位在 Job 绑定前已被删除：不能让这条刚创建的任务“复活”。
            job.cancel()
        }
    }

    /** 释放占位，返回被移除的 job（可能 null）。 */
    fun release(sessionId: Long): Job? = slots.remove(sessionId)

    /** 只读查询：某会话槽位里的 Job（null = 未占位，或已 reserve 但尚未 attach）。 */
    fun activeJob(sessionId: Long): Job? = slots[sessionId]

    /** 取消某会话的运行；已绑定时由 finally 释放，尚未绑定时直接撤销预留槽。 */
    fun cancel(sessionId: Long): Boolean {
        if (!slots.containsKey(sessionId)) return false
        val job = slots[sessionId]
        if (job == null) {
            // 删除入口可能撞上 reserve → launch → attach 的极短窗口；先移除占位，
            // 后续 attach 会识别到失效占位并立即取消 Job。
            slots.remove(sessionId)
        } else {
            job.cancel()
        }
        return true
    }

    /** ViewModel 销毁时兜底取消全部运行；未绑定的预留槽也一并撤销。 */
    fun cancelAll() {
        slots.keys.toList().forEach(::cancel)
    }

    fun putPending(sessionId: Long, pending: PendingConfirmation) {
        pendings[sessionId] = pending
    }

    fun pendingFor(sessionId: Long?): PendingConfirmation? = sessionId?.let { pendings[it] }

    fun clearPending(sessionId: Long?): PendingConfirmation? = sessionId?.let { pendings.remove(it) }

    companion object {
        /** 默认并发上限：再多就是烧钱刷 RPM，且真机上内存/事件流也撑不住。 */
        const val DEFAULT_MAX_CONCURRENT = 3
    }
}
