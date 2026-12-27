package com.mobileagent.ui.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale
import com.mobileagent.model.AppLanguage

class AppLanguageTest {

    @Test
    fun mapsLanguageToLocale() {
        assertEquals(Locale.SIMPLIFIED_CHINESE, localeOf(AppLanguage.ZH))
        assertEquals(Locale.ENGLISH, localeOf(AppLanguage.EN))
        assertNull(localeOf(AppLanguage.SYSTEM))
    }

    @Test
    fun parsesStoredIdWithFallback() {
        assertEquals(AppLanguage.ZH, AppLanguage.fromId("zh"))
        assertEquals(AppLanguage.EN, AppLanguage.fromId("en"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId("system"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId("fr"))
    }
}
