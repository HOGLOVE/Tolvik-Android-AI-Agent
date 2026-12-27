package com.mobileagent.ui.chat

/** 消息窗口相关纯逻辑（便于单测）。 */
object MessageWindow {

    /** 定位到目标消息后额外多留的条数，保证目标附近也有上下文。 */
    const val MARGIN = 20

    /** 目标消息距末尾 positionFromEnd 条时，窗口至少要开到多少条。 */
    fun requiredLimit(positionFromEnd: Int, page: Int, margin: Int = MARGIN): Int =
        maxOf(page, positionFromEnd.coerceAtLeast(0) + margin)

    /**
     * 判断列表这次变多是「往前插入了旧消息」而不是「末尾追加了新消息」：
     * 末条 id 未变且条数变大即为前置插入——此时应保持阅读位置，不要滚到底。
     */
    fun isPrepend(prevLastId: Long?, prevSize: Int, newLastId: Long?, newSize: Int): Boolean =
        prevSize > 0 && newSize > prevSize && prevLastId != null && prevLastId == newLastId
}
