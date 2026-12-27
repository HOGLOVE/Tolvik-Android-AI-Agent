package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAutoScrollTest {

    /** 便捷构造：视口高 2000，末项底边距视口底还有 [gapPx] 像素。 */
    private fun dist(gapPx: Int) = gapPx

    /**
     * 贴底松紧阈值：模拟 UI 层按 LazyColumn contentPadding 底部值（Spacing.lg = 16dp）
     * 换算出的像素。所有断言都显式传它，确保不依赖任何写死的默认值。
     */
    private val SLACK = 16

    @Test
    fun followsNewItemsWhenNotPinned() {
        assertTrue(ChatAutoScroll.shouldFollowNewItems(pinned = false, prepend = false))
    }

    @Test
    fun doesNotFollowWhenUserPinned() {
        // 用户上滑看历史时，AI 还在跑导致新增显示项 → 不再甩到底部
        assertFalse(ChatAutoScroll.shouldFollowNewItems(pinned = true, prepend = false))
    }

    @Test
    fun doesNotFollowOnPrepend() {
        assertFalse(ChatAutoScroll.shouldFollowNewItems(pinned = false, prepend = true))
    }

    // ---- distanceFromBottomPx：末项底边与视口底边的间距 ----

    @Test
    fun distanceIsViewportEndMinusLastItemEnd() {
        // 末项 offset=1200 size=600 → 底边 1800；视口底 2000 → 距底 200px
        assertEquals(
            200,
            ChatAutoScroll.distanceFromBottomPx(
                lastVisibleOffset = 1200,
                lastVisibleSize = 600,
                viewportEndOffset = 2000
            )
        )
    }

    @Test
    fun distanceIsZeroWhenLastItemFlushWithBottom() {
        assertEquals(
            0,
            ChatAutoScroll.distanceFromBottomPx(
                lastVisibleOffset = 1400,
                lastVisibleSize = 600,
                viewportEndOffset = 2000
            )
        )
    }

    @Test
    fun distanceIsMaxWhenLastItemScrolledAboveViewport() {
        // 末项整个滚出视口上方 → 远在底部之外
        assertEquals(
            Int.MAX_VALUE,
            ChatAutoScroll.distanceFromBottomPx(
                lastVisibleOffset = -800,
                lastVisibleSize = 600,
                viewportEndOffset = 2000
            )
        )
    }

    @Test
    fun distanceCanBeNegativeWhenLastItemIsClippedByViewportBottom() {
        // 末项底边伸到视口底边之外（被截断）：用户上滑 / 过滚的中间态。
        // 2026-10-19 起负距离一律不算贴底——旧实现 distance<=slack 让负数恒真，
        // 导致 userPinned 永不置真、每个 token 把列表拽回最新气泡顶部。
        val d = ChatAutoScroll.distanceFromBottomPx(
            lastVisibleOffset = 1500,
            lastVisibleSize = 700,
            viewportEndOffset = 2000
        )
        assertEquals(-200, d)
        assertFalse(ChatAutoScroll.isAtBottom(d, SLACK))
    }

    // ---- isAtBottom：像素贴底判定（流式期间防拽回的核心闸门）----

    @Test
    fun atBottomWithinPixelSlack() {
        assertTrue(ChatAutoScroll.isAtBottom(0, SLACK))
        assertTrue(ChatAutoScroll.isAtBottom(SLACK, SLACK))
    }

    @Test
    fun notAtBottomWhenDistanceIsNegative() {
        // 关键回归（2026-10-19 真机报障）：末项被视口底边截断 → 负距离 → 必须判为不贴底，
        // 否则流式期间 userPinned 永不置真，列表被反复拽回最新气泡顶部
        assertFalse(ChatAutoScroll.isAtBottom(-1, SLACK))
        assertFalse(ChatAutoScroll.isAtBottom(-500, SLACK))
    }

    @Test
    fun notAtBottomJustBeyondPixelSlack() {
        // 关键回归：末项索引完全没变（仍在最后一屏内），仅上拖 120px → 必须判为不贴底，
        // 否则每个 token 的 scrollToItem 会把用户拽回底部（2026-10-18 真机复现）
        assertFalse(ChatAutoScroll.isAtBottom(SLACK + 1, SLACK))
        assertFalse(ChatAutoScroll.isAtBottom(400, SLACK))
    }

    @Test
    fun notAtBottomWhenMaxDistance() {
        assertFalse(ChatAutoScroll.isAtBottom(Int.MAX_VALUE, SLACK))
    }

    @Test
    fun slackIsSuppliedByCallerNotHardCoded() {
        // 阈值由调用方（LazyColumn contentPadding 底部值）决定：UI 层用 16dp 换算值
        assertTrue(ChatAutoScroll.isAtBottom(16, 16))
        assertFalse(ChatAutoScroll.isAtBottom(17, 16))
    }

    // ---- pinnedAfterUserScroll ----

    @Test
    fun pinsWhenUserScrollsAwayFromBottom() {
        assertTrue(
            ChatAutoScroll.pinnedAfterUserScroll(
                distanceFromBottomPx = dist(600),
                programmaticScroll = false,
                bottomSlackPx = SLACK
            )
        )
    }

    @Test
    fun pinsWhenStreamingBubbleIsClippedByViewportBottom() {
        // 关键回归（2026-10-19 真机报障）：流式气泡被视口底边截断 → 负距离。
        // 负距离必须判为不贴底，从而钉住阅读位置；旧实现负数恒「贴底」导致钉不住。
        assertTrue(
            ChatAutoScroll.pinnedAfterUserScroll(
                distanceFromBottomPx = dist(-500),
                programmaticScroll = false,
                bottomSlackPx = SLACK
            )
        )
    }

    @Test
    fun unpinsWhenUserScrollsBackToBottom() {
        assertFalse(
            ChatAutoScroll.pinnedAfterUserScroll(
                distanceFromBottomPx = dist(0),
                programmaticScroll = false,
                bottomSlackPx = SLACK
            )
        )
    }

    @Test
    fun staysUnpinnedWithinPixelSlack() {
        assertFalse(
            ChatAutoScroll.pinnedAfterUserScroll(
                distanceFromBottomPx = dist(SLACK),
                programmaticScroll = false,
                bottomSlackPx = SLACK
            )
        )
        assertTrue(
            ChatAutoScroll.pinnedAfterUserScroll(
                distanceFromBottomPx = dist(SLACK + 1),
                programmaticScroll = false,
                bottomSlackPx = SLACK
            )
        )
    }

    @Test
    fun programmaticScrollNeverPins() {
        // 自动滚底会改变可见项位置，不能被误判成「用户上滑」而自我钉住
        assertFalse(
            ChatAutoScroll.pinnedAfterUserScroll(
                distanceFromBottomPx = dist(900),
                programmaticScroll = true,
                bottomSlackPx = SLACK
            )
        )
    }

    // ---- shouldShowScrollToBottom ----

    @Test
    fun scrollToBottomButtonShownOnlyWhenAwayFromBottom() {
        assertTrue(ChatAutoScroll.shouldShowScrollToBottom(600, SLACK))
        assertFalse(ChatAutoScroll.shouldShowScrollToBottom(0, SLACK))
        assertFalse(ChatAutoScroll.shouldShowScrollToBottom(Int.MAX_VALUE, SLACK))
    }

    @Test
    fun scrollToBottomButtonShownWhenBubbleIsClipped() {
        // 气泡被截断（负距离）时应亮起「回到底部」按钮，让用户有一键回去的出口
        assertTrue(ChatAutoScroll.shouldShowScrollToBottom(-500, SLACK))
    }

    @Test
    fun scrollToBottomButtonHiddenWhenConversationHasNoMessages() {
        // 新会话的 LazyListState 可能仍保留上一会话的布局快照；没有消息时不应显示悬浮按钮。
        assertFalse(
            ChatAutoScroll.shouldShowScrollToBottom(
                hasMessages = false,
                distanceFromBottomPx = 900,
                bottomSlackPx = SLACK
            )
        )
    }

    @Test
    fun scrollToBottomButtonStillShownForExistingMessagesAwayFromBottom() {
        assertTrue(
            ChatAutoScroll.shouldShowScrollToBottom(
                hasMessages = true,
                distanceFromBottomPx = 900,
                bottomSlackPx = SLACK
            )
        )
    }

    // ---- 端到端：模拟流式输出时用户上拖 ----

    @Test
    fun streamingWhileUserDragsUpDoesNotFollow() {
        // 末项（流式气泡）底边距视口底 120px：索引判定会误判成贴底，像素判定不会
        val gap = 120
        val distance = ChatAutoScroll.distanceFromBottomPx(
            lastVisibleOffset = 1000,
            lastVisibleSize = 880,
            viewportEndOffset = 2000
        )
        assertEquals(120, distance)
        val pinned = ChatAutoScroll.pinnedAfterUserScroll(distance, programmaticScroll = false, bottomSlackPx = SLACK)
        assertTrue("上拖后应钉住", pinned)
        assertFalse(
            "钉住后新增内容不得跟随",
            ChatAutoScroll.shouldFollowNewItems(pinned, prepend = false)
        )
        assertFalse("未贴底时流式 token 不得触发滚动", ChatAutoScroll.isAtBottom(gap, SLACK))
    }

    @Test
    fun streamingWhileBubbleIsClippedDoesNotFollow() {
        // 关键回归（2026-10-19）：流式气泡被视口底边截断 → 负距离。
        // 旧实现在此恒判「贴底」，userPinned 永不置真，于是每个 token 都把用户拽回最新气泡顶部。
        val distance = ChatAutoScroll.distanceFromBottomPx(
            lastVisibleOffset = 1500,
            lastVisibleSize = 700,
            viewportEndOffset = 2000
        )
        assertEquals(-200, distance)
        assertFalse("负距离不得算贴底", ChatAutoScroll.isAtBottom(distance, SLACK))
        val pinned = ChatAutoScroll.pinnedAfterUserScroll(distance, programmaticScroll = false, bottomSlackPx = SLACK)
        assertTrue("气泡被截断时应钉住阅读位置", pinned)
        assertFalse(
            "钉住后流式 token 不得拽回底部",
            ChatAutoScroll.shouldFollowNewItems(pinned, prepend = false)
        )
    }

    // ---- lastMessageIndex：跳过列表尾部的非消息项 ----

    @Test
    fun lastMessageIndexSkipsTailNonMessageItems() {
        val keys: List<Any?> = listOf("load-earlier", "m-1", "m-2", "subagent-1", "running-indicator")
        assertEquals(2, ChatAutoScroll.lastMessageIndex(keys))
    }

    @Test
    fun lastMessageIndexIgnoresAnonymousItems() {
        // 无 key 的匿名 item（历史遗留或第三方 item）不算消息项
        val keys: List<Any?> = listOf("m-1", null, "running-indicator")
        assertEquals(0, ChatAutoScroll.lastMessageIndex(keys))
    }

    @Test
    fun lastMessageIndexSkipsOrphanTeamCard() {
        // 1.21.45：归属未知的团队兜底卡也贴在列表尾部，键是 team-N，必须同样跳过
        val keys: List<Any?> = listOf("m-1", "team-9", "running-indicator")
        assertEquals(0, ChatAutoScroll.lastMessageIndex(keys))
    }

    @Test
    fun lastMessageIndexReturnsMinusOneWhenOnlyTailItems() {
        val keys: List<Any?> = listOf("subagent-1", "running-indicator")
        assertEquals(-1, ChatAutoScroll.lastMessageIndex(keys))
    }

    @Test
    fun lastMessageIndexOnEmptyList() {
        assertEquals(-1, ChatAutoScroll.lastMessageIndex(emptyList()))
    }

    @Test
    fun lastMessageIndexKeepsUserKeysThatSharePrefix() {
        // 消息 key 只是「以相同前缀开头」而不是等于前缀时，不应被误判成尾部项
        val keys: List<Any?> = listOf("subagent-card-x", "m-9")
        assertEquals(1, ChatAutoScroll.lastMessageIndex(keys))
    }

    @Test
    fun lastMessageIndexIgnoresNonStringKeys() {
        // 数字 key / 其它对象 key 都不是消息项
        val keys: List<Any?> = listOf("m-1", 42, "running-indicator")
        assertEquals(0, ChatAutoScroll.lastMessageIndex(keys))
    }

    // ---- isAtListEnd：末条消息是否真的抵达列表末尾 ----

    @Test
    fun isAtListEndTrueWhenLastVisibleIsLastItem() {
        assertTrue(ChatAutoScroll.isAtListEnd(lastVisibleIndex = 7, lastItemIndex = 7))
    }

    @Test
    fun isAtListEndFalseWhenProgrammaticScrollLeftGap() {
        // 程序滚动把末条气泡顶到视口顶部后，末条可见项并不是列表最后一项
        assertFalse(ChatAutoScroll.isAtListEnd(lastVisibleIndex = 3, lastItemIndex = 7))
    }

    @Test
    fun isAtListEndFalseWhenNoVisibleItem() {
        assertFalse(ChatAutoScroll.isAtListEnd(lastVisibleIndex = -1, lastItemIndex = 7))
    }

    @Test
    fun isAtListEndTrueWhenTailNonMessageItemsNotYetVisible() {
        // 末条消息项是列表最后一项（AI 已结束、RunningIndicator 已移除）
        assertTrue(ChatAutoScroll.isAtListEnd(lastVisibleIndex = 6, lastItemIndex = 6))
    }

    // ---- 端到端：AI 执行期间用户滑到底，不得被反复顶回气泡顶部 ----

    @Test
    fun runningIndicatorDoesNotFakeBottomProximity() {
        // 复现 HANDOVER §6.11 根因 C：AI 执行期间末条可见项是 running-indicator（小高度），
        // 旧实现据此算出「距底 0」，守卫恒真。新实现跳过它，取末条消息项算距离。
        val keys = listOf("m-1", "m-2", "running-indicator")
        val messageIndex = ChatAutoScroll.lastMessageIndex(keys)
        assertEquals(1, messageIndex)
        // 末条消息项（m-2）底边距视口底 300px → 用户已滑离底部
        val distance = ChatAutoScroll.distanceFromBottomPx(
            lastVisibleOffset = 1000,
            lastVisibleSize = 700,
            viewportEndOffset = 2000
        )
        assertFalse("AI 执行期间同样要按消息项判贴底", ChatAutoScroll.isAtBottom(distance, SLACK))
    }

    @Test
    fun programmaticScrollToLastItemDoesNotTriggerAnotherScroll() {
        // 复现 HANDOVER §6.11 根因 A/B：scrollToItem(末项) 后末项被顶到视口顶部、
        // 距底 0，只按像素距离会再触发一次滚动。补「末条可见项 index >= 末项 index」后不再触发。
        val distanceAfterProgrammaticScroll = 0
        val looksLikeBottom = ChatAutoScroll.isAtBottom(distanceAfterProgrammaticScroll, SLACK)
        assertTrue(looksLikeBottom)
        assertFalse(
            "末条可见项不是列表末项时不得再次跟随",
            ChatAutoScroll.isAtListEnd(lastVisibleIndex = 2, lastItemIndex = 9)
        )
    }
}
