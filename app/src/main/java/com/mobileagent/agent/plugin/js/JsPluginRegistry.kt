package com.mobileagent.agent.plugin.js

import com.mobileagent.agent.AgentTool
import com.mobileagent.model.InstalledPlugin
import org.mozilla.javascript.Scriptable
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 按插件缓存已求值的 JS 作用域与工具：避免每次枚举工具都重新执行脚本（性能 + 保住脚本内存态），
 * 并让「界面」「工具」「模型供应商」共享同一脚本状态。`main.js` 修改后自动失效重载。
 */
object JsPluginRegistry {

    /** 脚本大小上限（字节）：读文件前先粗查，避免把超大脚本整个读进内存。 */
    private const val MAX_SCRIPT_BYTES = 512 * 1024

    private class Entry(
        val signature: String,
        val scope: Scriptable,
        val tools: List<AgentTool>,
        val bridge: HostBridge,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    /** 正在加载的作用域也必须可取消，避免首次加载窗口内的协程取消漏掉桥接请求。 */
    private val loadingBridges = ConcurrentHashMap<String, HostBridge>()
    /** 同一插件只允许一个线程创建/替换作用域；防止并发首次加载产生脱离注册表的旧作用域。 */
    private val entryLockStripes = Array(64) { Any() }
    private fun lockFor(pluginId: String): Any =
        entryLockStripes[(pluginId.hashCode() and 0x7fffffff) % entryLockStripes.size]

    fun tools(plugin: InstalledPlugin, bridgeProvider: () -> HostBridge): List<AgentTool> =
        entryOf(plugin, bridgeProvider)?.tools ?: emptyList()

    fun ui(pluginId: String): String? = entries[pluginId]?.let { JsRuntime.ui(it.scope) }

    fun action(pluginId: String, action: String, valuesJson: String): UiActionResult =
        entries[pluginId]?.let { JsRuntime.uiAction(it.scope, action, valuesJson) }
            ?: UiActionResult.NoHandler

    /** 在移除缓存前调用旧作用域的生命周期方法，避免误执行刚安装但尚未信任的新脚本。 */
    fun callCached(pluginId: String, name: String, argsJson: String?, timeoutMs: Long): String? {
        val scope = entries[pluginId]?.scope ?: return null
        return JsRuntime.callGlobal(scope, name, argsJson, timeoutMs)
    }

    /** 中止指定插件当前的同步 HTTP 调用，不依赖 JsRuntime 的“最近加载插件”全局指针。 */
    fun abort(pluginId: String) {
        // 可能尚未完成首次脚本加载，也可能已经进入缓存；两种状态都要能取消。
        loadingBridges[pluginId]?.let { bridge -> runCatching { bridge.abortInFlight() } }
        entries[pluginId]?.bridge?.let { bridge -> runCatching { bridge.abortInFlight() } }
    }

    fun invalidate(pluginId: String) {
        val lock = lockFor(pluginId)
        synchronized(lock) {
            // 插件停用、卸载或脚本热替换时，先中止旧作用域发出的网络请求并移除缓存。
            abort(pluginId)
            entries.remove(pluginId)
        }
    }

    /**
     * 确保脚本已加载并回传作用域；加载失败返回 null。
     * 供应商调用 / 工具 / 界面共用这一条加载路径。
     */
    fun ensureScope(plugin: InstalledPlugin, bridgeProvider: () -> HostBridge): Scriptable? =
        entryOf(plugin, bridgeProvider)?.scope

    /**
     * 调用插件全局函数（providerChat / providerModels / providerStart…）。
     *
     * 超时 / 脚本抛错原样上抛（[JsEvalTimeout] 等）；函数缺失返回 null。
     * [bridgeProvider] 惰性取：只有真的要加载脚本时才构造宿主桥。
     */
    fun call(
        plugin: InstalledPlugin,
        name: String,
        argsJson: String?,
        timeoutMs: Long,
        bridgeProvider: () -> HostBridge,
    ): String? {
        val scope = ensureScope(plugin, bridgeProvider) ?: return null
        return JsRuntime.callGlobal(scope, name, argsJson, timeoutMs)
    }

    /** 调用插件 SSE 入口；providerStream 中的 host.streamEmit 会实时转发给 onEvent。 */
    fun callStreaming(
        plugin: InstalledPlugin,
        name: String,
        argsJson: String?,
        timeoutMs: Long,
        onEvent: (String) -> Unit,
        bridgeProvider: () -> HostBridge,
    ): String? {
        val scope = ensureScope(plugin, bridgeProvider) ?: return null
        return JsRuntime.callGlobal(scope, name, argsJson, timeoutMs, onEvent)
    }

    fun hasFunction(
        plugin: InstalledPlugin,
        name: String,
        bridgeProvider: () -> HostBridge,
    ): Boolean {
        val scope = ensureScope(plugin, bridgeProvider) ?: return false
        return JsRuntime.hasGlobal(scope, name)
    }

    private fun entryOf(plugin: InstalledPlugin, bridgeProvider: () -> HostBridge): Entry? {
        val lock = lockFor(plugin.manifest.id)
        return synchronized(lock) { entryOfLocked(plugin, bridgeProvider) }
    }

    /** 读取 main.js 时按实际流量限长，防止文件在 length() 检查后被并发扩大的 TOCTOU。 */
    private fun readScriptBytesCapped(file: File): ByteArray? = runCatching {
        file.inputStream().use { input ->
            val output = ByteArrayOutputStream(minOf(file.length().toInt().coerceAtLeast(0), MAX_SCRIPT_BYTES))
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_SCRIPT_BYTES) { "main.js 超过 ${MAX_SCRIPT_BYTES} 字节上限" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }.getOrNull()

    private fun entryOfLocked(plugin: InstalledPlugin, bridgeProvider: () -> HostBridge): Entry? {
        if (plugin.dir.isBlank()) return null
        val script = File(plugin.dir, "main.js")
        if (!script.isFile) return null
        // 先检查文件元数据，再读取并二次检查实际字节数：不能先 readBytes() 再限长，
        // 否则异常膨胀的 main.js 会在拒绝前占满内存。摘要与求值必须使用同一份快照，
        // 避免文件在两次读取之间被替换而出现“摘要对应 A、执行内容为 B”的竞态。
        if (script.length() > MAX_SCRIPT_BYTES) return null
        val scriptBytes = readScriptBytesCapped(script) ?: return null
        val signature = MessageDigest.getInstance("SHA-256").digest(scriptBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        entries[plugin.manifest.id]?.let { if (it.signature == signature) return it }
        val source = runCatching { scriptBytes.toString(Charsets.UTF_8) }.getOrNull() ?: return null
        // 脚本内容变化时，先中止并释放旧作用域，避免旧工具仍持有失效桥接。
        entries[plugin.manifest.id]?.let { previous ->
            runCatching { previous.bridge.abortInFlight() }
            entries.remove(plugin.manifest.id, previous)
        }
        val bridge = bridgeProvider()
        loadingBridges[plugin.manifest.id] = bridge
        try {
            val scope = JsRuntime.load(source, bridge) ?: return null
            val tools = JsRuntime.tools(scope).map { JsPluginTool(plugin.manifest.id, it, plugin.manifest.toolPrefix) }
            val entry = Entry(signature, scope, tools, bridge)
            entries[plugin.manifest.id] = entry
            return entry
        } finally {
            loadingBridges.remove(plugin.manifest.id, bridge)
        }
    }
}
