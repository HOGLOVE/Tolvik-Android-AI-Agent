package com.mobileagent.ui.settings

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.agent.extension.PluginFileEntry
import com.mobileagent.agent.extension.PluginUiUpdate
import com.mobileagent.agent.tools.buildSkillPackageFromBytesChecked
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.McpServerConfig
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginUiScreen
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.parsePluginUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 扩展管理设置控制器：MCP 服务器、技能（Skills）与插件（Plugins / Plugin UI / 信任校验）。
 *
 * 从 `SettingsViewModel` 抽出，统一管理 `_mcpBusy`、`_extensionMessage` 与 `_pluginUi` 状态流。
 */
internal class ExtensionSettingsController(
    private val app: Application,
    private val locator: ServiceLocator,
    private val scope: CoroutineScope,
    private val str: (Int, Array<out Any?>) -> String
) {
    private val _mcpBusy = MutableStateFlow(false)
    val mcpBusy: StateFlow<Boolean> = _mcpBusy.asStateFlow()

    private val _extensionMessage = MutableStateFlow<String?>(null)
    val extensionMessage: StateFlow<String?> = _extensionMessage.asStateFlow()

    private val _pluginUi = MutableStateFlow<PluginUiScreen?>(null)
    val pluginUi: StateFlow<PluginUiScreen?> = _pluginUi.asStateFlow()

    fun saveMcpServer(server: McpServerConfig) {
        scope.launch { locator.extensionRepository.saveServer(server) }
    }

    fun deleteMcpServer(id: String) {
        scope.launch { locator.extensionRepository.deleteServer(id) }
    }

    fun setMcpServerEnabled(server: McpServerConfig, enabled: Boolean) {
        scope.launch {
            locator.extensionRepository.saveServer(server.copy(enabled = enabled))
        }
    }

    fun refreshMcpServer(id: String) {
        if (_mcpBusy.value) return
        scope.launch {
            _mcpBusy.value = true
            _extensionMessage.value = null
            try {
                locator.extensionRepository.refreshServer(id)
                    .onSuccess { count -> _extensionMessage.value = str(R.string.msg_ext_refresh_done, arrayOf(count)) }
                    .onFailure {
                        _extensionMessage.value = str(
                            R.string.msg_ext_refresh_failed,
                            arrayOf(it.message ?: it::class.simpleName)
                        )
                    }
            } finally {
                _mcpBusy.value = false
            }
        }
    }

    fun dismissExtensionMessage() {
        _extensionMessage.value = null
    }

    fun setSkillEnabled(skill: SkillConfig, enabled: Boolean) {
        scope.launch {
            locator.extensionRepository.saveSkill(skill.copy(enabled = enabled))
        }
    }

    fun deleteSkill(id: String) {
        scope.launch { locator.extensionRepository.deleteSkill(id) }
    }

    fun saveSkill(skill: SkillConfig) {
        scope.launch {
            locator.extensionRepository.saveSkillWithResourcesChecked(skill)
                .onSuccess { saved ->
                    _extensionMessage.value = str(R.string.msg_ext_skill_saved, arrayOf(saved.name))
                }
                .onFailure { err ->
                    _extensionMessage.value = err.message ?: err::class.simpleName
                }
        }
    }

    fun duplicateSkill(id: String) {
        scope.launch {
            val copy = locator.extensionRepository.duplicateSkillAsLocal(id)
            if (copy != null) {
                _extensionMessage.value = str(R.string.msg_ext_skill_duplicated, arrayOf(copy.name))
            }
        }
    }

    /** 从 SAF 选中的文件导入技能：`.md` 单文件，或 `.zip` 技能包（含脚本资源）。 */
    fun importSkill(uri: Uri) {
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    val name = queryDisplayName(uri) ?: uri.lastPathSegment.orEmpty()
                    val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
                        readBoundedBytes(input, MAX_SKILL_IMPORT_BYTES)
                    } ?: error(str(R.string.msg_ext_import_failed_read, emptyArray()))
                    buildSkillPackageFromBytesChecked(bytes, name, app.filesDir, locator.extensionRepository.allSkills())
                        .getOrThrow()
                }.onFailure { if (it is CancellationException) throw it }
            }
            val skill = parsed.getOrElse { err ->
                _extensionMessage.value = err.message ?: str(R.string.msg_ext_import_failed_read, emptyArray())
                return@launch
            }
            locator.extensionRepository.saveSkillReplacingByNameChecked(skill)
                .onSuccess {
                    _extensionMessage.value = str(R.string.msg_ext_skill_imported, arrayOf(skill.name))
                }
                .onFailure { err ->
                    _extensionMessage.value = err.message ?: err::class.simpleName
                }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        app.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    fun installPlugin(uri: Uri) {
        scope.launch {
            _extensionMessage.value = null
            locator.extensionRepository.installPlugin(uri)
                .onSuccess { name -> _extensionMessage.value = str(R.string.msg_ext_plugin_installed, arrayOf(name)) }
                .onFailure {
                    _extensionMessage.value = str(
                        R.string.msg_ext_plugin_install_failed,
                        arrayOf(it.message ?: it::class.simpleName)
                    )
                }
        }
    }

    fun installBundledPlugin(assetId: String) {
        scope.launch {
            _extensionMessage.value = null
            locator.extensionRepository.installBundled(assetId)
                .onSuccess { name -> _extensionMessage.value = str(R.string.msg_ext_bundled_installed, arrayOf(name)) }
                .onFailure {
                    _extensionMessage.value = str(
                        R.string.msg_ext_plugin_install_failed,
                        arrayOf(it.message ?: it::class.simpleName)
                    )
                }
        }
    }

    fun deletePlugin(id: String) {
        scope.launch {
            withContext(kotlinx.coroutines.NonCancellable) {
                locator.pluginProviderRegistry.stop(id)
                locator.extensionRepository.deletePlugin(id)
            }
        }
    }

    fun setPluginEnabled(plugin: InstalledPlugin, enabled: Boolean) {
        scope.launch {
            if (!enabled) locator.pluginProviderRegistry.stop(plugin.manifest.id)
            locator.extensionRepository.setPlugin(plugin.copy(enabled = enabled))
            if (enabled) locator.pluginProviderRegistry.ensureStarted(plugin.copy(enabled = enabled))
        }
    }

    fun revokePluginTrust(plugin: InstalledPlugin) {
        scope.launch {
            locator.pluginProviderRegistry.stop(plugin.manifest.id)
            if (locator.extensionRepository.revokePluginTrust(plugin.manifest.id)) {
                _extensionMessage.value = str(R.string.msg_ext_plugin_trust_revoked, arrayOf(plugin.manifest.name))
            }
        }
    }

    fun updateDeclarativePlugin(pluginId: String, manifest: PluginManifest) {
        scope.launch {
            locator.extensionRepository.updateDeclarativePlugin(pluginId, manifest)
                .onSuccess { updated ->
                    _extensionMessage.value = str(R.string.msg_ext_plugin_updated, arrayOf(updated.manifest.name))
                }
                .onFailure { err ->
                    _extensionMessage.value = str(
                        R.string.msg_ext_plugin_update_failed,
                        arrayOf(err.message ?: err::class.simpleName)
                    )
                }
        }
    }

    suspend fun listPluginFiles(id: String): List<PluginFileEntry> =
        locator.extensionRepository.listPluginFiles(id)

    suspend fun readPluginTextFile(id: String, path: String): Result<String> =
        locator.extensionRepository.readPluginTextFile(id, path)

    fun notifyNoPluginUi() {
        _extensionMessage.value = str(R.string.msg_ext_plugin_no_ui, emptyArray())
    }

    fun importExternalPlugin(uri: Uri) {
        scope.launch {
            _extensionMessage.value = null
            locator.extensionRepository.importExternalPackage(uri)
                .onSuccess { _extensionMessage.value = it }
                .onFailure {
                    _extensionMessage.value = str(
                        R.string.msg_ext_import_failed,
                        arrayOf(it.message ?: it::class.simpleName)
                    )
                }
        }
    }

    private var activePluginUiId: String? = null
    private var pluginUiSeq = 0L

    fun openPluginUi(id: String) {
        activePluginUiId = id
        val seq = ++pluginUiSeq
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                locator.extensionRepository.pluginUiJson(id)?.let { parsePluginUi(it) }
            }
            if (activePluginUiId == id && pluginUiSeq == seq) {
                _pluginUi.value = loaded
            }
        }
    }

    fun runPluginUiAction(id: String, action: String, valuesJson: String) {
        val seq = ++pluginUiSeq
        scope.launch {
            val update = withContext(Dispatchers.IO) {
                locator.extensionRepository.pluginUiAction(id, action, valuesJson)
            }
            if (activePluginUiId != id || pluginUiSeq != seq) return@launch
            when (update) {
                is PluginUiUpdate.Updated -> {
                    _pluginUi.value = parsePluginUi(update.json)
                }
                is PluginUiUpdate.Busy -> {
                    _extensionMessage.value = str(R.string.msg_ext_plugin_ui_busy, emptyArray())
                }
                is PluginUiUpdate.NoHandler -> Unit
            }
        }
    }

    fun closePluginUi() {
        activePluginUiId = null
        pluginUiSeq++
        _pluginUi.value = null
    }

    fun trustPlugin(plugin: InstalledPlugin) {
        scope.launch {
            val trusted = plugin.copy(trusted = true, enabled = true)
            val missingFiles = !locator.extensionRepository.hasInstalledPluginDir(plugin.manifest.id)
            if (!locator.extensionRepository.trustPlugin(plugin)) {
                val resId = if (missingFiles) {
                    R.string.msg_ext_plugin_trust_missing_files
                } else {
                    R.string.msg_ext_plugin_trust_failed
                }
                _extensionMessage.value = str(resId, arrayOf(plugin.manifest.name))
                return@launch
            }
            locator.pluginProviderRegistry.ensureStarted(trusted)
            _extensionMessage.value = str(R.string.msg_ext_plugin_trusted, arrayOf(plugin.manifest.name))
        }
    }

    private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) error("导入文件过大（超过 ${maxBytes / 1024 / 1024} MB）")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private companion object {
        const val MAX_SKILL_IMPORT_BYTES = 8 * 1024 * 1024
    }
}
