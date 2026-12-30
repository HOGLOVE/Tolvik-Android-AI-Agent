package com.mobileagent.ui.chat

/**
 * 通知卡片「停止」按钮到 ViewModel 的唯一通道。
 *
 * 通知的 PendingIntent 只能拉起 Activity 或发广播，拿不到 ViewModel 实例；
 * 这里做一层 application 级中转：运行期由 ChatViewModel 注册回调，运行结束时注销。
 * 只允许有一个订阅者（同一时刻只有一个「当前会话」在跑），后注册的覆盖先注册的。
 *
 * 刻意不持 Context、不持 Activity：唯一持有的是 ViewModel 传进来的 lambda，
 * 注销在 [ChatViewModel.releaseRunSlot] 的「无运行中会话」分支与 [ChatProgressNotifier.cancel] 前，
 * 避免 object 静态持有 ViewModel 造成泄漏。
 */
object RunBridge {

    @Volatile
    private var stopHandler: ((Long) -> Unit)? = null

    fun register(handler: (Long) -> Unit) {
        stopHandler = handler
    }

    fun unregister() {
        stopHandler = null
    }

    /** 当前是否存在活跃对话任务（用于退后台时决定是否保持 Shizuku 等设备通道）。 */
    fun hasActiveRuns(): Boolean = stopHandler != null

    /** @return true 表示已经有人接手；false 时调用方应退回「只撤销通知」。 */
    fun requestStop(sessionId: Long): Boolean {
        val handler = stopHandler ?: return false
        handler(sessionId)
        return true
    }
}
