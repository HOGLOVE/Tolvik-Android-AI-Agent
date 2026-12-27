package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginProviderManifestTest {

    @Test
    fun parse_manifest_with_provider() {
        val raw = """
            {
              "id": "wb.hub",
              "name": "WorkBuddy 供应商",
              "kind": "js",
              "provider": {
                "displayName": "WorkBuddy",
                "defaultModel": "",
                "requiresApiKey": false,
                "supportsModelList": true,
                "invalidModelIds": ["default-model", "fast-model", "balanced-model"]
              }
            }
        """.trimIndent()
        val manifest = parsePluginManifest(raw)
        assertNotNull(manifest)
        assertNotNull(manifest!!.provider)
        assertEquals("WorkBuddy", manifest.provider!!.displayName)
        assertEquals("", manifest.provider!!.defaultModel)
        assertEquals(false, manifest.provider!!.requiresApiKey)
        assertEquals(listOf("default-model", "fast-model", "balanced-model"), manifest.provider!!.invalidModelIds)
    }

    @Test
    fun parse_manifest_without_provider_keeps_null() {
        val raw = """
            {"id":"demo","name":"Demo","kind":"declarative"}
        """.trimIndent()
        val manifest = parsePluginManifest(raw)
        assertNotNull(manifest)
        assertNull(manifest!!.provider)
    }

    @Test
    fun provider_id_roundtrip() {
        val pid = pluginProviderId("wb.hub")
        assertEquals("plugin:wb.hub", pid)
        assertTrue(isPluginProviderId(pid))
        assertEquals("wb.hub", pluginIdFromProviderId(pid))
        assertNull(pluginIdFromProviderId("openai"))
        assertTrue(!isPluginProviderId("openai"))
    }

    @Test
    fun usable_provider_requires_trust_for_js() {
        val manifest = PluginManifest(
            id = "wb.hub",
            name = "WorkBuddy",
            kind = PLUGIN_JS,
            provider = PluginProviderSpec()
        )
        val untrusted = InstalledPlugin(manifest = manifest, enabled = true, trusted = false)
        val trusted = InstalledPlugin(manifest = manifest, enabled = true, trusted = true)
        val disabled = InstalledPlugin(manifest = manifest, enabled = false, trusted = true)
        assertTrue(!untrusted.isUsableProvider())
        assertTrue(trusted.isUsableProvider())
        assertTrue(!disabled.isUsableProvider())
    }
}
