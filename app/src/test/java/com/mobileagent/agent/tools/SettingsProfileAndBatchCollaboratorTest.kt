package com.mobileagent.agent.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsProfileAndBatchCollaboratorTest {

    private class MemoryLocalBridge : LocalSettingsBridge {
        var lang = "ZH"
        var compat = false
        var undoJson = ""
        var profilesJson = ""

        override fun readLanguage(): String = lang
        override fun writeLanguage(value: String) { lang = value }
        override fun readContainerCompat(): Boolean = compat
        override fun writeContainerCompat(value: Boolean) { compat = value }
        override fun readUndoJson(): String = undoJson
        override fun writeUndoJson(json: String) { undoJson = json }
        override fun readProfilesJson(): String = profilesJson
        override fun writeProfilesJson(json: String) { profilesJson = json }
    }

    @Test
    fun parseSettingsBatchHandlesValidNumericBooleanObjectAndMalformedInputs() {
        val args = buildJsonObject {
            put(
                "items",
                """[
                    {"key":"temperature","value":0.5},
                    {"key":"stream_enabled","value":true},
                    {"key":"sidecar_enabled","value":{"title":false}},
                    {"key":"  ","value":"ignored"},
                    "not-an-object"
                ]"""
            )
        }
        val items = parseSettingsBatch(args)
        assertEquals(3, items.size)
        assertEquals(SettingsBatchItem("temperature", "0.5"), items[0])
        assertEquals(SettingsBatchItem("stream_enabled", "true"), items[1])
        assertEquals(SettingsBatchItem("sidecar_enabled", """{"title":false}"""), items[2])

        assertTrue(parseSettingsBatch(buildJsonObject { put("items", "not-json") }).isEmpty())
        assertTrue(parseSettingsBatch(buildJsonObject {}).isEmpty())
    }

    @Test
    fun profileManagerSavesFiltersSensitiveKeysLoadsAndDeletes() = runBlocking {
        val bridge = MemoryLocalBridge()
        val liveValues = mutableMapOf(
            "temperature" to "0.7",
            "stream_enabled" to "true",
            "api_key" to "sk-secret",
            "base_url" to "https://api.example.com"
        )
        val recordedUndo = mutableListOf<Pair<List<Pair<String, String>>, String>>()
        val manager = SettingsProfileManager(
            localBridge = bridge,
            stateJson = Json { encodeDefaults = true; ignoreUnknownKeys = true },
            currentValues = { liveValues.toMap() },
            applyValue = { k, v -> liveValues[k] = v },
            recordSettingsUndo = { pairs, summary -> recordedUndo += pairs to summary }
        )

        val saveRes = manager.saveProfile(
            buildJsonObject {
                put("name", "Work")
                put("keys", "temperature, stream_enabled, api_key, base_url")
            }
        )
        assertFalse(saveRes.isError)
        val saved = manager.findProfile("work")
        assertNotNull(saved)
        assertTrue("temperature" in saved!!.values)
        assertTrue("stream_enabled" in saved.values)
        assertFalse("api_key must never be stored in profile", "api_key" in saved.values)

        val listRes = manager.listProfiles()
        assertFalse(listRes.isError)
        assertTrue(listRes.text.contains("Work"))

        liveValues["temperature"] = "0.2"
        liveValues["stream_enabled"] = "false"
        val loadRes = manager.loadProfile(buildJsonObject { put("name", "WORK") })
        assertFalse(loadRes.isError)
        assertEquals("0.7", liveValues["temperature"])
        assertEquals("true", liveValues["stream_enabled"])
        assertEquals(1, recordedUndo.size)

        val delRes = manager.deleteProfile(buildJsonObject { put("name", "work") })
        assertFalse(delRes.isError)
        assertNull(manager.findProfile("Work"))

        val delMissing = manager.deleteProfile(buildJsonObject { put("name", "work") })
        assertTrue(delMissing.isError)
    }

    @Test
    fun profileManagerReturnsErrorWhenLocalBridgeAbsent() = runBlocking {
        val manager = SettingsProfileManager(
            localBridge = null,
            stateJson = Json { encodeDefaults = true; ignoreUnknownKeys = true },
            currentValues = { emptyMap() },
            applyValue = { _, _ -> },
            recordSettingsUndo = { _, _ -> }
        )
        assertTrue(manager.listProfiles().isError)
        assertTrue(manager.saveProfile(buildJsonObject { put("name", "p1") }).isError)
        assertTrue(manager.loadProfile(buildJsonObject { put("name", "p1") }).isError)
        assertTrue(manager.deleteProfile(buildJsonObject { put("name", "p1") }).isError)
    }
}
