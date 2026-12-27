package com.mobileagent.browser

import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred

/**
 * 一个标签（1.21.28，P4）：WebView + 它自己的页面状态。
 *
 * 页面状态跟着标签走而不是跟着引擎走——否则切标签后
 * `canGoBack`/`error`/`title` 全是另一个页面的，模型会读到错的快照。
 */
internal class BrowserTab(
    val id: Int,
    var view: WebView?,
) {
    var page: BrowserPage = BrowserPage()
    var pendingLoad: CompletableDeferred<BrowserPage>? = null
    var lastError: String = ""
    var lastUsedAt: Long = System.currentTimeMillis()
}

/** 给工具层看的标签概览（只读快照，不持有 WebView）。 */
internal data class TabInfo(
    val id: Int,
    val url: String,
    val title: String,
    val active: Boolean,
    val lastUsedAt: Long,
)

/**
 * 一个标签的回收元数据（1.21.28，P4）。
 *
 * 刻意与 WebView 解耦：这里只放「谁更久没用、谁正被指着」，
 * 好让淘汰决策能在 JVM 单测里跑，不必起 Android 运行时。
 */
internal data class TabSlot(
    val id: Int,
    val lastUsedAt: Long,
    val active: Boolean,
)

/**
 * 多标签池策略：上限 [MAX_TABS]，建新标签前先回收「最久未用且不是当前」的那个。
 *
 * 不回收当前标签：它可能正在加载、正被工具层引用，回收等于把脚下的地板抽掉。
 * 只剩一个标签时永不回收，避免把唯一的页面关掉后连地址都没得读。
 */
internal object TabPool {
    const val MAX_TABS = 5

    /** 返回应被回收的标签 id；未超限或无可回收对象时返回 null。 */
    fun pickEviction(slots: List<TabSlot>, limit: Int = MAX_TABS): Int? {
        if (slots.size < limit || slots.size <= 1) return null
        return slots.asSequence()
            .filterNot { it.active }
            .minWithOrNull(compareBy({ it.lastUsedAt }, { it.id }))
            ?.id
    }
}
