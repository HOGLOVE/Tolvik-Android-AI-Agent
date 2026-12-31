package com.mobileagent

import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.mobileagent.agent.plugin.js.HostBridge
import com.mobileagent.agent.plugin.js.JsRuntime
import com.mobileagent.data.prefs.applyPrefValue
import com.mobileagent.data.prefs.encodePrefValue
import com.mobileagent.data.update.UpdateManager
import com.mobileagent.ui.settings.screens.formatTimeInput
import com.mobileagent.ui.settings.screens.parseTimeOrNull
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 深度审计 Round 34 回归测试：
 * 1. UpdateManager.hasEnoughUpdateSpace 防止大 apkSize 乘 2 溢出绕过磁盘空间检查。
 * 2. PrefCodec 拒绝编码和解码 NaN / Infinity 浮点值，防止损坏的备份污染 DataStore。
 * 3. JsRuntime.jsonToScriptable 正确把 JSON null 映射为 JS null 而非字符串 "null"。
 */
class AuditRound34RegressionTest {

    @Test
    fun updateSpaceCheck_rejectsOverflowingApkSize() {
        assertFalse(UpdateManager.hasEnoughUpdateSpace(usableBytes = 100L * 1024 * 1024, apkSizeBytes = Long.MAX_VALUE))
        assertFalse(UpdateManager.hasEnoughUpdateSpace(usableBytes = 100L * 1024 * 1024, apkSizeBytes = Long.MAX_VALUE / 2 + 1))
        assertFalse(UpdateManager.hasEnoughUpdateSpace(usableBytes = -1L, apkSizeBytes = 1024L))
    }

    @Test
    fun updateSpaceCheck_handlesNormalAndZeroApkSize() {
        assertTrue(UpdateManager.hasEnoughUpdateSpace(usableBytes = 0L, apkSizeBytes = 0L))
        assertTrue(UpdateManager.hasEnoughUpdateSpace(usableBytes = 200L, apkSizeBytes = 100L))
        assertFalse(UpdateManager.hasEnoughUpdateSpace(usableBytes = 199L, apkSizeBytes = 100L))
    }

    @Test
    fun prefCodec_rejectsNonFiniteFloatsAndDoubles() {
        assertNull(encodePrefValue(Float.NaN))
        assertNull(encodePrefValue(Float.POSITIVE_INFINITY))
        assertNull(encodePrefValue(Float.NEGATIVE_INFINITY))
        assertNull(encodePrefValue(Double.NaN))
        assertNull(encodePrefValue(Double.POSITIVE_INFINITY))
        assertNull(encodePrefValue(Double.NEGATIVE_INFINITY))

        val fKey = floatPreferencesKey("temp")
        val dKey = doublePreferencesKey("ratio")
        val prefs = mutablePreferencesOf(fKey to 0.7f, dKey to 1.5)

        applyPrefValue(prefs, "temp", "f:NaN")
        applyPrefValue(prefs, "temp", "f:Infinity")
        applyPrefValue(prefs, "temp", "f:-Infinity")
        applyPrefValue(prefs, "ratio", "d:NaN")
        applyPrefValue(prefs, "ratio", "d:Infinity")
        applyPrefValue(prefs, "ratio", "d:-Infinity")

        assertEquals(0.7f, prefs[fKey])
        assertEquals(1.5, prefs[dKey]!!, 1e-9)
    }

    @Test
    fun jsRuntime_mapsJsonNullToJsNullInsteadOfStringNull() {
        val bridge = object : HostBridge {
            override fun log(message: String) = Unit
            override fun kvGet(key: String): String? = null
            override fun kvSet(key: String, value: String) = Unit
            override fun kvDel(key: String) = Unit
            override fun workspaceList(path: String): String = ""
            override fun workspaceRead(path: String): String = ""
            override fun workspaceWrite(path: String, content: String): String = ""
            override fun http(method: String, url: String, headers: String, body: String): String = ""
            override fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String = ""
        }
        val script = """
            function tools() {
              return [{
                name: "check_null",
                description: "check null mapping",
                parameters: { type: "object", properties: { filter: { type: "string" } } },
                invoke: function (args) {
                  return (args.filter === null ? "is_null" : "not_null:" + typeof args.filter + ":" + args.filter)
                    + "|" + (args.arr[0] === null ? "arr_null" : "arr_not_null");
                }
              }];
            }
        """.trimIndent()
        val scope = JsRuntime.load(script, bridge)!!
        val tool = JsRuntime.tools(scope).single()
        val result = JsRuntime.invoke(tool, """{"filter":null,"arr":[null,1]}""")
        assertEquals("is_null|arr_null", result)
    }

    @Test
    fun scheduledTaskTimeFormat_isLocaleInvariantUnderArabicLocale() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ar", "EG"))
            val formatted = formatTimeInput(8, 30)
            assertEquals("08:30", formatted)
            assertEquals(8 to 30, parseTimeOrNull(formatted))
        } finally {
            Locale.setDefault(prev)
        }
    }
}
