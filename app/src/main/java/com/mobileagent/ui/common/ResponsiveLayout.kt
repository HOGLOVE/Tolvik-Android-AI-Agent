package com.mobileagent.ui.common

import kotlin.math.roundToInt

/** Shared responsive dimensions for primary chat, navigation, and settings surfaces. */
internal object ResponsiveLayout {
    const val MIN_DRAWER_WIDTH_DP = 280
    const val MAX_DRAWER_WIDTH_DP = 360
    const val EXPANDED_WINDOW_MIN_WIDTH_DP = 840
    const val PERMANENT_SIDEBAR_WIDTH_DP = 340
    const val DRAWER_WIDTH_FRACTION = 0.84f
    const val CHAT_CONTENT_MAX_WIDTH_DP = 960
    const val SETTINGS_CONTENT_MAX_WIDTH_DP = 760
    const val COMPOSER_MAX_WIDTH_DP = 960

    /** Switch to a permanent navigation rail when the current app window is expanded. */
    fun isExpandedWindow(windowWidthDp: Int): Boolean =
        windowWidthDp >= EXPANDED_WINDOW_MIN_WIDTH_DP

    /** Use most of a compact window while capping the drawer before it dominates a large window. */
    fun drawerWidthDp(windowWidthDp: Int): Int {
        if (windowWidthDp <= 0) return 0
        val upperBound = minOf(MAX_DRAWER_WIDTH_DP, windowWidthDp)
        val lowerBound = minOf(MIN_DRAWER_WIDTH_DP, upperBound)
        return (windowWidthDp * DRAWER_WIDTH_FRACTION)
            .roundToInt()
            .coerceIn(lowerBound, upperBound)
    }
}
