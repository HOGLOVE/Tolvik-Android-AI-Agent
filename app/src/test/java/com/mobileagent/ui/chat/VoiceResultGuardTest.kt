package com.mobileagent.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 转写结果只写回发起转写时的会话（1.23.14）。 */
class VoiceResultGuardTest {

    @Test
    fun `同一会话写回`() {
        assertTrue(shouldApplyVoiceResult(7L, 7L))
    }

    @Test
    fun `转写期间切到别的会话则丢弃`() {
        assertFalse(shouldApplyVoiceResult(7L, 8L))
    }

    @Test
    fun `发起时没有会话而现在有会话也丢弃`() {
        assertFalse(shouldApplyVoiceResult(null, 8L))
    }

    @Test
    fun `发起时有会话而现在没有会话也丢弃`() {
        assertFalse(shouldApplyVoiceResult(7L, null))
    }

    @Test
    fun `两边都没有会话视为同一处`() {
        assertTrue(shouldApplyVoiceResult(null, null))
    }
}
