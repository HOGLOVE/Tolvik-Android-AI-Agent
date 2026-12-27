package com.mobileagent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceChannelSelectionTest {

    @Test
    fun rootOnlyWhenPreferredAndSuDetected() {
        assertEquals(
            DeviceChannel.ROOT,
            RootChannel.selectChannel(
                rootPreferred = true,
                suAvailable = true,
                shizukuReady = true,
                accessibilityReady = true
            )
        )
    }

    @Test
    fun rootToggleOffFallsBackToShizuku() {
        assertEquals(
            DeviceChannel.SHIZUKU,
            RootChannel.selectChannel(
                rootPreferred = false,
                suAvailable = true,
                shizukuReady = true,
                accessibilityReady = true
            )
        )
    }

    @Test
    fun noSuFallsBackToShizuku() {
        assertEquals(
            DeviceChannel.SHIZUKU,
            RootChannel.selectChannel(
                rootPreferred = true,
                suAvailable = false,
                shizukuReady = true,
                accessibilityReady = true
            )
        )
    }

    @Test
    fun fallsBackToAccessibilityThenNothing() {
        assertEquals(
            DeviceChannel.ACCESSIBILITY,
            RootChannel.selectChannel(
                rootPreferred = false,
                suAvailable = false,
                shizukuReady = false,
                accessibilityReady = true
            )
        )
        assertNull(
            RootChannel.selectChannel(
                rootPreferred = false,
                suAvailable = false,
                shizukuReady = false,
                accessibilityReady = false
            )
        )
    }

    @Test
    fun suProbeChecksCommonPaths() {
        assertTrue(RootChannel.suCandidates().contains("/system/bin/su"))
        assertTrue(RootChannel.suLikelyAvailable { it == "/sbin/su" })
        assertFalse(RootChannel.suLikelyAvailable { false })
    }

    @Test
    fun detectsRootFromIdOutput() {
        assertTrue(RootChannel.isRootId("uid=0(root) gid=0(root) groups=0(root) context=u:r:magisk:s0"))
        assertFalse(RootChannel.isRootId("uid=2000(shell) gid=2000(shell) groups=2000(shell)"))
    }
}
