package com.mobileagent.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 快照里的标签段（1.21.29，P4）。
 *
 * 只开了一个标签时不该污染快照（模型每次多读一段无用信息）；
 * 多标签时必须给出 id、当前标记与标题，否则模型无法在 tab_switch 时选对目标。
 */
class BrowserSnapshotTabsTest {

    private val payload = """{"url":"https://a.example.com/x","title":"A 页","truncated":false,"elements":[]}"""

    @Test
    fun noTabsSectionForSingleTab() {
        val yaml = BrowserSnapshot.render(payload = payload)
        assertFalse(yaml.contains("tabs:"))
    }

    @Test
    fun listsAllTabsWithActiveMarker() {
        val yaml = BrowserSnapshot.render(
            payload = payload,
            activeTabId = 2,
            tabs = listOf(
                TabInfo(id = 1, url = "https://a.example.com/x", title = "A 页", active = false, lastUsedAt = 10L),
                TabInfo(id = 2, url = "https://b.example.com/y", title = "B 页", active = true, lastUsedAt = 20L)
            )
        )
        assertTrue(yaml.contains("tabs: 2 个"))
        assertTrue(yaml.contains("- #1 \"A 页\" https://a.example.com/x"))
        assertTrue(yaml.contains("* #2 \"B 页\" https://b.example.com/y"))
    }

    @Test
    fun blankTitleFallsBackToPlaceholder() {
        val yaml = BrowserSnapshot.render(
            payload = payload,
            tabs = listOf(TabInfo(id = 3, url = "about:blank", title = "", active = true, lastUsedAt = 0L))
        )
        assertTrue(yaml.contains("* #3 \"(无标题)\" about:blank"))
    }
}
