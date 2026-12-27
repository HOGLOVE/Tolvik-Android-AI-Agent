package com.mobileagent.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareIntentTest {

    @Test
    fun usesBodyWhenNoSubject() {
        assertEquals("正文", buildShareText(null, "  正文 "))
        assertEquals("", buildShareText(null, null))
    }

    @Test
    fun keepsTitleAndBody() {
        assertEquals("标题\n\n正文", buildShareText("标题", "正文"))
    }

    @Test
    fun titleOnlyWhenNoBody() {
        assertEquals("标题", buildShareText("标题", "  "))
    }

    @Test
    fun doesNotDuplicateTitleInsideBody() {
        assertEquals("标题\n都在这", buildShareText("标题", "标题\n都在这"))
    }

    @Test
    fun acceptsForeignContentUri() {
        assertTrue(isAcceptableShareUri("content", "com.android.providers.media.documents", OWN))
        assertTrue(isAcceptableShareUri("CONTENT", "media", OWN))
    }

    @Test
    fun rejectsNonContentSchemes() {
        assertFalse(isAcceptableShareUri("file", "", OWN))
        assertFalse(isAcceptableShareUri("file", null, OWN))
        assertFalse(isAcceptableShareUri("http", "example.com", OWN))
        assertFalse(isAcceptableShareUri(null, "media", OWN))
    }

    @Test
    fun rejectsOwnAuthorities() {
        assertFalse(isAcceptableShareUri("content", OWN, OWN))
        assertFalse(isAcceptableShareUri("content", "$OWN.fileprovider", OWN))
        assertFalse(isAcceptableShareUri("content", "COM.MOBILEAGENT.FileProvider", OWN))
    }

    @Test
    fun rejectsBlankAuthorityButNotPrefixLookalike() {
        assertFalse(isAcceptableShareUri("content", "  ", OWN))
        assertTrue(isAcceptableShareUri("content", "com.mobileagentx.provider", OWN))
    }

    private companion object {
        const val OWN = "com.mobileagent"
    }
}
