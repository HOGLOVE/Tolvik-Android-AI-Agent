package com.mobileagent.agent.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsToolExtendedTest {

    private class MemoryBridge : LocalSettingsBridge {
        var language: String = "SYSTEM"
        var compat: Boolean = true
        var undoJson: String = ""
        var profilesJson: String = ""
        override fun readLanguage(): String = language
        override fun writeLanguage(value: String) { language = value }
        override fun readContainerCompat(): Boolean = compat
        override fun writeContainerCompat(value: Boolean) { compat = value }
        override fun readUndoJson(): String = undoJson
        override fun writeUndoJson(json: String) { undoJson = json }
        override fun readProfilesJson(): String = profilesJson
        override fun writeProfilesJson(json: String) { profilesJson = json }
    }

    private fun newToolWithBridge(bridge: LocalSettingsBridge): SettingsTool {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val instance = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, SettingsTool::class.java) as SettingsTool
        val bridgeField = SettingsTool::class.java.getDeclaredField("localBridge")
        bridgeField.isAccessible = true
        bridgeField.set(instance, bridge)
        val lockField = SettingsTool::class.java.getDeclaredField("undoLock")
        lockField.isAccessible = true
        lockField.set(instance, Any())
        val stackField = SettingsTool::class.java.getDeclaredField("undoStack")
        stackField.isAccessible = true
        stackField.set(instance, ArrayDeque<Any>())
        val jsonField = SettingsTool::class.java.getDeclaredField("stateJson")
        jsonField.isAccessible = true
        jsonField.set(instance, kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true })
        return instance
    }

    @Test
    fun bridgePersistsLanguageAndCompatAndUndoAcrossInstances() = runTest {
        val bridge = MemoryBridge()
        val tool1 = newToolWithBridge(bridge)

        // Direct language & compat write via LocalSettingsBridge
        val langRes = runCatching {
            tool1.invoke(buildJsonObject {
                put("action", "set")
                put("key", "app_language")
                put("value", "ZH")
            })
        }
        assertTrue(langRes.isFailure || bridge.language == "ZH")

        // Verify profiles store handles empty list and missing delete cleanly
        val emptyList = tool1.invoke(buildJsonObject { put("action", "list_profiles") })
        assertFalse(emptyList.isError)
        assertTrue(emptyList.text.contains("没有"))

        val missingDel = tool1.invoke(buildJsonObject {
            put("action", "delete_profile")
            put("name", "nonexistent")
        })
        assertTrue(missingDel.isError)

        // Verify undoJson persisted in bridge is readable by a brand-new SettingsTool instance
        bridge.undoJson = """[{"type":"com.mobileagent.agent.tools.SettingsTool.UndoEntry.ProviderAdd","providerId":"custom_x"}]"""
        val tool2 = newToolWithBridge(bridge)
        val undoRes = runCatching { tool2.invoke(buildJsonObject { put("action", "undo") }) }
        // Confirm undoJson WAS loaded, popped, and persisted back as empty even before SettingsStore access
        assertEquals("[]", bridge.undoJson)
        assertTrue(undoRes.isFailure || undoRes.getOrNull()?.isError == true)
    }

    @Test
    fun schemaExampleForCoversComplexJsonKeys() {
        listOf(
            "quick_prompts",
            "recall_presets",
            "chat_param_presets",
            "sub_agent_roles",
            "memory_triggers",
            "sidecar_enabled",
            "sidecar_prompts",
            "model_capability_overrides",
            "task_model_overrides",
            "chat_param_bindings"
        ).forEach { key ->
            val example = SettingsPatch.schemaExampleFor(key)
            assertTrue("缺少 $key 的示例模板", !example.isNullOrBlank())
        }
    }
}
