package com.mobileagent.ui.chat

/**
 * 聊天列表「自动滚到底」的纯逻辑（便于单测）。
 *
 * 背景：原来的 effect 只看「列表规模变了 / 末项 id 变了」，不看用户当前在看哪，
 * 于是 AI 还在跑、工具调用消息一条条进来时（size 变 / lastItemId 变），
 * 会把用户从正在看的历史处无情甩到底部。
 *
 * 规则：用户主动上滑离开底部后进入「钉住」状态，此后新增显示项不再自动滚底；
 * 只有用户自己滑回底部（或点「回到底部」）才解除，发送新消息时也强制解除。
 *
 * 2026-10-19 修订：贴底判定的「松紧阈值」不再写死像素值，由 UI 层按 LazyColumn
 * contentPadding 底部值换算后传入；且距离为**负数**（末项被视口底边截断）时一律不算贴底。
 */

object ChatAutoScroll {

    /** 列表为空时视为贴底（无可滚内容）。 */
    const val EMPTY_LIST_AT_BOTTOM = true

    /**
     * 末条可见项到底部的像素距离。调用方直接取
     * [androidx.compose.foundation.lazy.LazyListLayoutInfo]，避免 ChatScreen 里散落算式。
     *
     * @return 距离视口底边的像素数；末项不在视口内（列表已滚过头）时返回 [Int.MAX_VALUE]。
     */
    fun distanceFromBottomPx(
        lastVisibleOffset: Int,
        lastVisibleSize: Int,
        viewportEndOffset: Int
    ): Int {
        val lastVisibleEnd = lastVisibleOffset + lastVisibleSize
        // 末项已经整个滚出视口上方 → 远在底部之外
        if (lastVisibleEnd <= 0) return Int.MAX_VALUE
        return viewportEndOffset - lastVisibleEnd
    }

    /**
     * 效果触发瞬间是否「贴底」：末条可见项距视口底边在 [bottomSlackPx] 以内。
     *
     * 不再用 item 索引：流式输出时最后一条气泡持续变高，用户在最后一屏内上拖时
     * 索引完全不变，用索引会把「正在拖离底部」误判成贴底，然后自动滚底和用户手势对抗
     * （2026-10-18 视频报障，真机复测仍复现）。
     *
     * **负距离不算贴底**（2026-10-19 修）：距离为负意味着末条可见项底边伸到视口底边之外
     * （被视口截断），这正是用户上滑途中的常态。旧实现 `distance <= slack` 让负数恒成立，
     * 于是贴底判定永远为真、`userPinned` 永不置真，每个 token 都触发 `scrollToItem`，
     * 把用户从正在看的历史处拽回「最新回复气泡顶部」。故判定区间收紧为 `0..slack`。
     *
     * @param bottomSlackPx 贴底松紧阈值（px），由 UI 层按 LazyColumn contentPadding
     *   底部值换算后传入，避免写死像素在高密度屏上失真。
     */
    fun isAtBottom(distanceFromBottomPx: Int, bottomSlackPx: Int): Boolean {
        if (distanceFromBottomPx == Int.MAX_VALUE) return false
        return distanceFromBottomPx in 0..bottomSlackPx
    }

    /**
     * 用户滚动后是否处于「钉住」（不在底部）状态。
     *
     * [distanceFromBottomPx] 为 [distanceFromBottomPx] 的结果；
     * [programmaticScroll] 为真时是程序自己在滚（animateScrollToItem 等），
     * 不算用户操作——否则会把自动滚底误判成「用户离开底部」而把自己钉住。
     */
    fun pinnedAfterUserScroll(
        distanceFromBottomPx: Int,
        programmaticScroll: Boolean,
        bottomSlackPx: Int
    ): Boolean {
        if (programmaticScroll) return false
        return !isAtBottom(distanceFromBottomPx, bottomSlackPx)
    }

    /**
     * 新增显示项时是否该自动滚到底。
     *
     * [pinned] 为用户是否钉住了阅读位置；[prepend] 为这次变化是不是
     * 「往前插旧消息」（那种情况本来就该保持原位，见 [MessageWindow.isPrepend]）。
     */
    fun shouldFollowNewItems(pinned: Boolean, prepend: Boolean): Boolean =
        !pinned && !prepend

    /**
     * 「回到底部」按钮是否显示：没贴底就显示。
     * 与判定同源，避免按钮该亮不亮。
     */
    fun shouldShowScrollToBottom(distanceFromBottomPx: Int, bottomSlackPx: Int): Boolean {
        // Int.MAX_VALUE：末条可见项整个滚出视口（等价于没有可滚内容），无「回到底部」可言
        if (distanceFromBottomPx == Int.MAX_VALUE) return false
        return !isAtBottom(distanceFromBottomPx, bottomSlackPx)
    }

    /** 空会话没有可回到底部的消息；避免 LazyListState 沿用上一会话布局时误显示按钮。 */
    fun shouldShowScrollToBottom(
        hasMessages: Boolean,
        distanceFromBottomPx: Int,
        bottomSlackPx: Int
    ): Boolean = hasMessages && shouldShowScrollToBottom(distanceFromBottomPx, bottomSlackPx)

    /**
     * 列表尾部「非消息项」的 key 前缀：AI 执行期间常驻的 RunningIndicator、
     * 以及**归属未知**的子代理兜底卡片（1.21.45 起有归属的卡片搬进气泡内部，
     * 只有 ownerMessageId 为 null 的旧 run 还留在尾部，键为 subagent-N / team-N）。
     *
     * 这些项没有 key 时（RunningIndicator 就是无 key 的匿名 item），
     * `visibleItemsInfo.lastOrNull()` 会恒取到它们——它们高度小且始终贴在列表末尾，
     * 于是「末条可见项距视口底边」恒 ≈ 0，守卫在 AI 执行期间恒真，
     * 用户滑到底后仍然被判定为贴底（1.17.0 后仍复现的「跳一次然后僵住」）。
     */
    val TAIL_NON_MESSAGE_KEY_PREFIXES = listOf("running-indicator", "subagent-", "team-")

    /**
     * 从后往前找出「最后一条消息项」的下标；全是尾部非消息项时返回 -1。
     *
     * @param keys 与 [androidx.compose.foundation.lazy.LazyListLayoutInfo.visibleItemsInfo]
     *   同序的可见项 key 列表（LazyListItemInfo.key 的类型是 Any，非字符串 key 视为非消息项）。
     */
    fun lastMessageIndex(keys: List<Any?>): Int =
        keys.indexOfLast { key ->
            key is String && TAIL_NON_MESSAGE_KEY_PREFIXES.none { key.startsWith(it) }
        }

    /**
     * 贴底守卫是否成立：末条**消息**项已抵达列表末尾。
     *
     * 程序滚动（`scrollToItem(末项)`）会把末条气泡的起始边对齐视口起始边
     * （见 `LazyListScrollPosition.requestPositionAndForgetLastKnownKey(index, 0)`），
     * 这一次滚动之后列表处在「末项可见且距底 0」的状态——只看像素距离会把它当成
     * 用户自己滑回来的，于是下一个 token 又触发一次滚动，用户被反复顶回气泡顶部。
     * 补一条「末条可见项 index 就是列表最后一项 index」即可区分这两种情形。
     *
     * @param lastVisibleIndex 末条可见项在列表中的下标
     * @param lastItemIndex    列表最后一项的下标（含尾部非消息项）
     */
    fun isAtListEnd(lastVisibleIndex: Int, lastItemIndex: Int): Boolean =
        lastVisibleIndex >= 0 && lastVisibleIndex >= lastItemIndex
}
