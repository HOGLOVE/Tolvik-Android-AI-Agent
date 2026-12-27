package com.mobileagent.agent.plugin

import android.content.Context
import com.mobileagent.agent.plugin.js.AndroidHostBridge
import com.mobileagent.agent.plugin.js.JsPluginRegistry
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PluginProviderSpec
import com.mobileagent.model.isPluginProviderId
import com.mobileagent.model.pluginIdFromProviderId
import com.mobileagent.model.pluginProviderId
import com.mobileagent.net.PluginProviderClient
import com.mobileagent.util.AppLog
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 插件供应商注册表：宿主与「任意符合规范的插件供应商」之间唯一的运行时入口。
 *
 * 宿主**不出现**任何具体产品名。插件只要：
 * 1. plugin.json 里带 `provider` 声明；
 * 2. main.js 实现 `providerChat`（可选 `providerModels` / `providerStart` / `providerStop`）；
 * 3. 安装 + 启用（JS 类还需信任）；
 * 就会出现在模型供应商列表里。
 *
 * 生命周期：启用/信任时 [ensureStarted]；停用/卸载时 [stop]。
 * 对话时 [clientFor] 惰性加载脚本并调用 providerStart（幂等）。
 */
class PluginProviderRegistry(
    private val context: Context,
    private val workspaceProvider: WorkspaceProvider,
    private val pluginsProvider: () -> List<InstalledPlugin>,
    /**
     * GitHub 已登录 token 来源，透传给 [AndroidHostBridge]。由组合根注入（WP-2.2），
     * 本类不直接读 ServiceLocator。
     */
    private val githubTokenProvider: () -> String,
) {

    private val started = ConcurrentHashMap<String, Boolean>()
    private val startedFingerprints = ConcurrentHashMap<String, String>()
    private val lifecycleLocks = ConcurrentHashMap<String, Any>()

    /** 当前应出现在供应商列表里的插件（启用 + 声明了 provider + 代码类已信任）。 */
    fun usableProviders(): List<InstalledPlugin> =
        pluginsProvider().filter { it.isUsableProvider() }

    /** 按 providerId（`plugin:<id>`）取客户端；不可用返回 null。 */
    fun clientFor(providerId: String): PluginProviderClient? {
        val pluginId = pluginIdFromProviderId(providerId) ?: return null
        val plugin = pluginsProvider().firstOrNull { it.manifest.id == pluginId } ?: return null
        if (!plugin.isUsableProvider()) return null
        val spec = plugin.manifest.provider ?: return null
        if (!ensureStarted(plugin, spec)) {
            throw IllegalStateException("插件供应商 ${plugin.manifest.name} 启动失败；请检查插件配置后重试")
        }
        val label = spec.displayName.ifBlank { plugin.manifest.name }
        return PluginProviderClient(
            providerId = providerId,
            displayName = label,
            spec = spec,
            callJs = { name, argsJson, timeoutMs ->
                JsPluginRegistry.call(plugin, name, argsJson, timeoutMs) { bridgeFor(plugin) }
            },
            callJsStreaming = { name, argsJson, timeoutMs, onEvent ->
                JsPluginRegistry.callStreaming(plugin, name, argsJson, timeoutMs, onEvent) { bridgeFor(plugin) }
            },
            cancelJsCall = { JsPluginRegistry.abort(plugin.manifest.id) }
        )
    }

    /** 拉一次模型清单；失败抛 IOException（由调用方转成界面提示）。 */
    fun listModels(providerId: String): List<String> =
        clientFor(providerId)?.listModels().orEmpty()

    /** 启用/信任后调用：跑一次 providerStart（缺省跳过）。 */
    fun ensureStarted(plugin: InstalledPlugin) {
        val spec = plugin.manifest.provider ?: return
        if (plugin.isUsableProvider()) ensureStarted(plugin, spec)
    }

    /** 停用/卸载后调用：跑一次 providerStop 并清掉 started 标记与脚本缓存。 */
    fun stop(pluginId: String) {
        val lock = lifecycleLocks.computeIfAbsent(pluginId) { Any() }
        synchronized(lock) {
            // 先结束对话/模型列表等在途调用，再让插件执行 providerStop。
            JsPluginRegistry.abort(pluginId)
            if (started[pluginId] == true) {
                // 始终在已启动的旧作用域执行 stop；不能从当前插件清单重新加载不受信任的新代码。
                runCatching {
                    JsPluginRegistry.callCached(pluginId, "providerStop", null, 10_000)
                }.onFailure {
                    AppLog.error("PluginProvider", "providerStop 失败: $pluginId", it)
                }
            }
            started.remove(pluginId)
            startedFingerprints.remove(pluginId)
            JsPluginRegistry.invalidate(pluginId)
        }
    }

    /** 插件列表变化后对账：停掉已卸载/停用供应商，拉起新启用的。 */
    fun sync(plugins: List<InstalledPlugin>) {
        val usableIds = plugins.filter { it.isUsableProvider() }.map { it.manifest.id }.toSet()
        started.keys.filterNot { it in usableIds }.forEach { stop(it) }
        plugins.filter { it.isUsableProvider() }.forEach { ensureStarted(it) }
    }

    private fun ensureStarted(plugin: InstalledPlugin, spec: PluginProviderSpec): Boolean {
        val id = plugin.manifest.id
        val lock = lifecycleLocks.computeIfAbsent(id) { Any() }
        synchronized(lock) {
            val fingerprint = runtimeFingerprint(plugin) ?: return false
            if (started[id] == true && startedFingerprints[id] == fingerprint) return true
            if (started[id] == true) {
                // 同一插件 ID 安装了新版本：先让旧作用域退出，再清除缓存并启动新版本。
                runCatching { JsPluginRegistry.callCached(id, "providerStop", null, 10_000) }
                    .onFailure { AppLog.error("PluginProvider", "旧版本 providerStop 失败: $id", it) }
                started.remove(id)
                startedFingerprints.remove(id)
                JsPluginRegistry.invalidate(id)
            }
            return try {
                // 只有 providerStart 正常返回后才登记 started；异常必须允许后续再次启动。
                JsPluginRegistry.call(plugin, "providerStart", null, 30_000) { bridgeFor(plugin) }
                started[id] = true
                startedFingerprints[id] = fingerprint
                true
            } catch (error: kotlinx.coroutines.CancellationException) {
                started.remove(id)
                startedFingerprints.remove(id)
                throw error
            } catch (error: Exception) {
                started.remove(id)
                startedFingerprints.remove(id)
                AppLog.error("PluginProvider", "providerStart 失败，允许后续重试: $id", error)
                false
            }
        }
    }

    /** 计算运行指纹时同样限长，避免超大/被外部修改的插件文件在启动前被整块读入内存。 */
    private fun runtimeFingerprint(plugin: InstalledPlugin): String? {
        val dir = java.io.File(plugin.dir)
        val entry = java.io.File(dir, "main.js")
        val manifest = java.io.File(dir, "plugin.json")
        if (manifest.isFile && manifest.length() > MAX_MANIFEST_BYTES) return null
        if (entry.isFile && entry.length() > MAX_SCRIPT_BYTES) return null
        val digest = MessageDigest.getInstance("SHA-256")
        if (manifest.isFile && !digestFileCapped(manifest, digest, MAX_MANIFEST_BYTES)) return null
        digest.update(0.toByte())
        if (entry.isFile && !digestFileCapped(entry, digest, MAX_SCRIPT_BYTES)) return null
        return "${plugin.manifest.version}:${digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }}"
    }

    private fun digestFileCapped(file: java.io.File, digest: MessageDigest, maxBytes: Int): Boolean =
        runCatching {
            file.inputStream().use { input ->
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > maxBytes) return false
                    digest.update(buffer, 0, count)
                }
            }
            true
        }.getOrDefault(false)

    private companion object {
        const val MAX_SCRIPT_BYTES = 512 * 1024
        const val MAX_MANIFEST_BYTES = 256 * 1024
    }

    private fun bridgeFor(plugin: InstalledPlugin) =
        AndroidHostBridge(context, plugin.manifest.id, plugin.dir, workspaceProvider, githubTokenProvider)
}
