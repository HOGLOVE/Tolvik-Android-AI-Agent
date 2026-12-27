package com.mobileagent.data.prefs

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrefCodecTest {

    @Test
    fun encodesScalars() {
        assertEquals("b:true", encodePrefValue(true))
        assertEquals("b:false", encodePrefValue(false))
        assertEquals("i:5", encodePrefValue(5))
        assertEquals("l:900000000000", encodePrefValue(900_000_000_000L))
        assertEquals("f:0.5", encodePrefValue(0.5f))
        assertEquals("d:0.25", encodePrefValue(0.25))
        assertEquals("s:text", encodePrefValue("text"))
    }

    @Test
    fun encodesAndSplitsStringSet() {
        val encoded = encodePrefValue(setOf("a", "b"))!!

        assertEquals("S:a\u0001b", encoded)
        assertEquals(setOf("a", "b"), splitPrefSet(encoded.drop(2)))
    }

    @Test
    fun ignoresUnsupportedTypes() {
        assertNull(encodePrefValue(null))
        assertNull(encodePrefValue(listOf(1, 2)))
    }

    @Test
    fun applyPrefValueRoundTripsEveryType() {
        val prefs = mutablePreferencesOf()

        applyPrefValue(prefs, "b", encodePrefValue(true)!!)
        applyPrefValue(prefs, "i", encodePrefValue(-7)!!)
        applyPrefValue(prefs, "l", encodePrefValue(9_000_000_000L)!!)
        applyPrefValue(prefs, "f", encodePrefValue(0.5f)!!)
        applyPrefValue(prefs, "d", encodePrefValue(0.25)!!)
        applyPrefValue(prefs, "s", encodePrefValue("hello")!!)
        applyPrefValue(prefs, "S", encodePrefValue(setOf("a", "b"))!!)

        assertEquals(true, prefs[booleanPreferencesKey("b")]!!)
        assertEquals(-7, prefs[intPreferencesKey("i")]!!)
        assertEquals(9_000_000_000L, prefs[longPreferencesKey("l")]!!)
        assertEquals(0.5f, prefs[floatPreferencesKey("f")]!!, 0f)
        assertEquals(0.25, prefs[doublePreferencesKey("d")]!!, 0.0)
        assertEquals("hello", prefs[stringPreferencesKey("s")])
        assertEquals(setOf("a", "b"), prefs[stringSetPreferencesKey("S")])
    }

    @Test
    fun applyPrefValueKeepsIntAndLongApart() {
        val prefs = mutablePreferencesOf()

        applyPrefValue(prefs, "k", "i:900000000000")
        applyPrefValue(prefs, "k2", "l:900000000000")

        // i: 溢出 Int 时忽略该键（保留原值），l: 正常写入
        assertNull(prefs[intPreferencesKey("k")])
        assertEquals(900_000_000_000L, prefs[longPreferencesKey("k2")]!!)
    }

    @Test
    fun applyPrefValueIgnoresCorruptEntries() {
        val prefs = mutablePreferencesOf()
        prefs[intPreferencesKey("n")] = 7

        applyPrefValue(prefs, "n", "i:not-a-number")
        applyPrefValue(prefs, "bad", "x:1")
        applyPrefValue(prefs, "short", "i")
        applyPrefValue(prefs, "empty", "")
        applyPrefValue(prefs, "f", "f:")
        applyPrefValue(prefs, "d", "d:1.2.3")

        assertEquals(7, prefs[intPreferencesKey("n")]!!)
        assertNull(prefs[intPreferencesKey("bad")])
        assertNull(prefs[stringPreferencesKey("short")])
        assertNull(prefs[stringPreferencesKey("empty")])
        assertNull(prefs[floatPreferencesKey("f")])
        assertNull(prefs[doublePreferencesKey("d")])
    }

    @Test
    fun applyPrefValueTreatsEmptySetEncodedFormAsEmptySet() {
        val prefs = mutablePreferencesOf()

        applyPrefValue(prefs, "s1", "S:")
        applyPrefValue(prefs, "s2", "S:\u0001\u0001")

        assertEquals(emptySet<String>(), prefs[stringSetPreferencesKey("s1")])
        assertEquals(emptySet<String>(), prefs[stringSetPreferencesKey("s2")])
    }

    @Test
    fun applyPrefValueKeepsPrefixLikeBodyIntact() {
        val prefs = mutablePreferencesOf()

        applyPrefValue(prefs, "k", "s:i:5")
        applyPrefValue(prefs, "k2", "s:b:true")

        assertEquals("i:5", prefs[stringPreferencesKey("k")])
        assertEquals("b:true", prefs[stringPreferencesKey("k2")])
    }

    @Test
    fun applyPrefValueOnlyTouchesGivenKeys() {
        val prefs = mutablePreferencesOf()
        prefs[stringPreferencesKey("keep")] = "old"
        prefs[booleanPreferencesKey("flag")] = false

        applyPrefValue(prefs, "new", "i:1")

        assertEquals("old", prefs[stringPreferencesKey("keep")])
        assertEquals(false, prefs[booleanPreferencesKey("flag")]!!)
        assertEquals(1, prefs[intPreferencesKey("new")]!!)
    }
}
