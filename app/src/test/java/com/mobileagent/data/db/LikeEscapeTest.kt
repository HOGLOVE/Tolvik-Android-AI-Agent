package com.mobileagent.data.db

import org.junit.Assert.assertEquals
import org.junit.Test

class LikeEscapeTest {

    @Test
    fun wrapsPlainText() {
        assertEquals("%abc%", likeContainsPattern("abc"))
    }

    @Test
    fun escapesWildcards() {
        assertEquals("%100\\%\\_done%", likeContainsPattern("100%_done"))
    }

    @Test
    fun escapesBackslash() {
        assertEquals("%a\\\\b%", likeContainsPattern("a\\b"))
    }
}
