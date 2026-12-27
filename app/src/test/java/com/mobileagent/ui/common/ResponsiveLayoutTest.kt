package com.mobileagent.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class ResponsiveLayoutTest {
    @Test
    fun drawerUsesCompactWindowFractionUntilItReachesMaximum() {
        assertEquals(328, ResponsiveLayout.drawerWidthDp(390))
        assertEquals(336, ResponsiveLayout.drawerWidthDp(400))
        assertEquals(360, ResponsiveLayout.drawerWidthDp(500))
    }

    @Test
    fun drawerRemainsCappedOnMediumAndExpandedWindows() {
        assertEquals(360, ResponsiveLayout.drawerWidthDp(600))
        assertEquals(360, ResponsiveLayout.drawerWidthDp(840))
        assertEquals(360, ResponsiveLayout.drawerWidthDp(1440))
    }

    @Test
    fun drawerWidthNeverExceedsVeryNarrowWindow() {
        assertEquals(240, ResponsiveLayout.drawerWidthDp(240))
        assertEquals(0, ResponsiveLayout.drawerWidthDp(0))
    }
    @Test
    fun settingsContentUsesAReadableMaximumWidthOnExpandedWindows() {
        assertEquals(760, ResponsiveLayout.SETTINGS_CONTENT_MAX_WIDTH_DP)
        assertEquals(false, ResponsiveLayout.isExpandedWindow(839))
        assertEquals(true, ResponsiveLayout.isExpandedWindow(840))
    }

    @Test
    fun expandedWindowBreakpointMatchesPermanentSidebarLayout() {
        assertEquals(false, ResponsiveLayout.isExpandedWindow(839))
        assertEquals(true, ResponsiveLayout.isExpandedWindow(840))
        assertEquals(340, ResponsiveLayout.PERMANENT_SIDEBAR_WIDTH_DP)
    }

    @Test
    fun mediumWindowsKeepSingleColumnDrawerUntilExpandedBreakpoint() {
        assertEquals(false, ResponsiveLayout.isExpandedWindow(600))
        assertEquals(false, ResponsiveLayout.isExpandedWindow(839))
        assertEquals(true, ResponsiveLayout.isExpandedWindow(840))
        assertEquals(360, ResponsiveLayout.drawerWidthDp(600))
        assertEquals(360, ResponsiveLayout.drawerWidthDp(839))
    }

}
