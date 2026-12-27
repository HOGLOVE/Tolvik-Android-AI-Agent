package com.mobileagent.agent.plugin

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Tolvik 1.0.1 回归测试：
 * - 卸载插件时同步移除 plugin:<id> 供应商并在其为当前供应商时自动切离
 * - 已失效的插件供应商允许在供应商列表、详情页与 SettingsTool 中删除
 * - 已失效的插件供应商详情页禁止点击「设为当前」与启用开关
 * - 删除供应商同步清理关联 API Key 池
 * - 信任插件时区分本地文件缺失与校验写入失败
 */
class PluginProviderDeleteRegressionTest {

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$relativePath"),
            File("app/src/main/java/com/mobileagent/$relativePath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Cannot locate source file: $relativePath (cwd=${File(".").absolutePath})")
        return file.readText()
    }

    @Test
    fun deletePluginCleansPluginProviderConfig() {
        val src = readSource("agent/extension/ExtensionRepository.kt")
        assertTrue(src.contains("val pluginPid = pluginProviderId(id)"))
        assertTrue(src.contains("list.filterNot { entry -> entry.providerId == pluginPid }"))
        assertTrue(src.contains("expectedCurrentProviderId = pluginPid"))
        assertTrue(src.contains("fun hasInstalledPluginDir(id: String): Boolean"))
    }

    @Test
    fun unavailablePluginProviderCanBeDeletedInUiAndSettingsTool() {
        val listScreen = readSource("ui/settings/ProviderSettingsScreen.kt")
        assertTrue(listScreen.contains("onDelete = if (!config.pluginAvailable) ({ deleting = config }) else null"))

        val detailScreen = readSource("ui/settings/screens/PluginProviderDetailScreen.kt")
        assertTrue(detailScreen.contains("if (!inUse && pluginAvailable)"))
        assertTrue(detailScreen.contains("if (!pluginAvailable && onDeleteProvider != null)"))

        val settingsTool = readSource("agent/tools/SettingsTool.kt")
        assertTrue(settingsTool.contains("if (isPluginProviderId(providerId) && target.pluginAvailable) return false"))
        assertTrue(settingsTool.contains("if (isPluginProviderId(targetId) && existing?.pluginAvailable == true)"))
    }

    @Test
    fun deleteProviderAlsoRemovesApiKeyPool() {
        val delegate = readSource("ui/settings/ProviderConfigDelegate.kt")
        val fnStart = delegate.indexOf("fun deleteProvider(id: String)")
        assertTrue("deleteProvider not found", fnStart >= 0)
        val fnSlice = delegate.substring(fnStart, minOf(delegate.length, fnStart + 900))
        assertTrue(fnSlice.contains("store.removeProviderKeyPool(id)"))
        assertTrue(fnSlice.contains("locator.apiKeyPoolManager.replacePool(ProviderKeyPool(id))"))
    }

    @Test
    fun webViewCrashGuardAndProxyFeatureCheckPresent() {
        val webView = readSource("ui/common/MessageWebView.kt")
        assertTrue(webView.contains("override fun onRenderProcessGone"))

        val proxy = readSource("browser/BrowserProxyController.kt")
        assertTrue(proxy.contains("WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)"))
    }

    @Test
    fun settingsToolAndDelegateBlockUnavailablePluginSwitchAndCleanKeyPool() {
        val settingsTool = readSource("agent/tools/SettingsTool.kt")
        assertTrue(settingsTool.contains("if (isPluginProviderId(target.providerId) && !target.pluginAvailable)"))
        assertTrue(settingsTool.contains("if (isPluginProviderId(prev.providerId) && !prev.pluginAvailable)"))
        assertTrue(settingsTool.contains("removedIds.distinct().forEach { settingsStore.removeProviderKeyPool(it) }"))

        val delegate = readSource("ui/settings/ProviderConfigDelegate.kt")
        val selModelStart = delegate.indexOf("fun selectProviderAndModel(id: String, model: String)")
        assertTrue("selectProviderAndModel not found", selModelStart >= 0)
        val selModelSlice = delegate.substring(selModelStart, minOf(delegate.length, selModelStart + 1600))
        assertTrue(selModelSlice.contains("reloadProviderPoolIntoRuntime(id)"))
        assertTrue(selModelSlice.contains("?.pluginAvailable != true"))
    }
}
