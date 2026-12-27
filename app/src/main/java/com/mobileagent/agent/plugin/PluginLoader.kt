package com.mobileagent.agent.plugin

import android.content.Context
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.plugin.js.AndroidHostBridge
import com.mobileagent.agent.plugin.js.JsPluginLoader
import com.mobileagent.agent.tools.DeclarativeHttpTool
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DYNAMIC
import com.mobileagent.model.PLUGIN_JS
import dalvik.system.DexClassLoader
import com.mobileagent.util.AppLog
import java.io.File

/** 按插件类型构建其工具：声明式解释 manifest，JS 用 Rhino，动态用 DexClassLoader。 */
object PluginLoader {

    /**
     * [githubTokenProvider] 由组合根注入（ServiceLocator），供 `host.github` 附加已登录 token。
     * 插件桥不自己去取，避免 agent 层反向依赖 ServiceLocator。
     */
    fun load(
        context: Context,
        plugin: InstalledPlugin,
        workspaceProvider: WorkspaceProvider,
        githubTokenProvider: () -> String
    ): List<AgentTool> = when (plugin.manifest.kind) {
        PLUGIN_DYNAMIC -> loadDynamic(context, plugin)
        PLUGIN_JS -> JsPluginLoader.load(
            plugin,
            AndroidHostBridge(context, plugin.manifest.id, plugin.dir, workspaceProvider, githubTokenProvider)
        )

        else -> plugin.manifest.tools.map {
            DeclarativeHttpTool(plugin.manifest.id, it, toolPrefix = plugin.manifest.toolPrefix)
        }
    }

    private val dynamicLoadLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun loadDynamic(context: Context, plugin: InstalledPlugin): List<AgentTool> = runCatching {
        val dex = File(plugin.dir, "classes.dex")
        if (!dex.isFile) error("缺少 classes.dex")
        val record = PluginIntegrity.recordFileFor(dex)
        val pluginsCodeCache = File(context.codeCacheDir, "plugins").apply { mkdirs() }
        val optimized = File(pluginsCodeCache, plugin.manifest.id)
        val rootCanonical = pluginsCodeCache.canonicalPath.trimEnd(File.separatorChar) + File.separatorChar
        val targetCanonical = optimized.canonicalPath
        if (!targetCanonical.startsWith(rootCanonical) || plugin.manifest.id.isBlank()) {
            error("非法插件 ID：${plugin.manifest.id}")
        }
        val pluginLock = dynamicLoadLocks.computeIfAbsent(plugin.manifest.id) { Any() }
        val loader = synchronized(pluginLock) {
            optimized.mkdirs()
            // 清理历次加载遗留的更早 staging dex，保留最近 1 份以防仍在运行的旧 DexClassLoader 懒加载失败。
            val existingStaged = optimized.listFiles()
                ?.filter { it.isFile && it.name.startsWith("verified-") && it.name.endsWith(".dex") }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            existingStaged.drop(1).forEach { oldFile ->
                oldFile.setWritable(true, true)
                oldFile.delete()
            }
            // 先复制到宿主私有 codeCache 副本再校验并设为只读，消除可写目录中的 TOCTOU 窗口。
            val staged = File(optimized, "verified-${System.nanoTime()}.dex")
            dex.copyTo(staged, overwrite = true)
            staged.setReadOnly()
            try {
                verifyDexIntegrity(plugin.manifest.id, staged, record)
            } catch (e: Throwable) {
                staged.setWritable(true, true)
                staged.delete()
                throw e
            }
            // 父加载器必须是宿主加载器（不能用 context.classLoader：插件运行于独立
            // LoadedApk/模块化环境时它可能就是插件自己的加载器）。但直接当父级仍等于把
            // 宿主全部内部类开放给不受信任的 dex，所以套一层白名单过滤见 [PluginParentClassLoader]。
            DexClassLoader(
                staged.absolutePath,
                optimized.absolutePath,
                null,
                PluginParentClassLoader(PluginLoader::class.java.classLoader ?: ClassLoader.getSystemClassLoader())
            )
        }
        val clazz = Class.forName(plugin.manifest.entryClass, false, loader)
        require(PluginEntry::class.java.isAssignableFrom(clazz)) {
            "入口类未实现 PluginEntry：${plugin.manifest.entryClass}"
        }
        val entry = clazz.getDeclaredConstructor().newInstance() as PluginEntry
        entry.tools().map { DynamicPluginTool(plugin.manifest.id, it, plugin.manifest.toolPrefix) }
    }.getOrElse {
        // 之前静默返回空列表：用户看到“已启用”却没有工具，也无从排查
        AppLog.error("plugin", "动态插件加载失败：${plugin.manifest.id}", it)
        emptyList()
    }

    /**
     * 加载 classes.dex 之前先校验 SHA-256。
     *
     * - 与安装记录不符 → 抛错，加载失败（上层日志会带出「插件校验失败」原因）；
     * - 没有记录 → 同样抛错，**不再**按「旧插件迁移」补写记录后放行：记录文件与 dex 同目录，
     *   插件自己就能改写它，无记录时先补后放行等于「谁先写谁可信」。缺记录只可能来自
     *   安装/升级流程没写成（见 `ExtensionRepository.recordDexIntegrity`），此时应重新安装插件，
     *   或在插件详情里显式「确认信任」由宿主重建记录；
     * - 一致 → 放行。
     *
     * 校验只保证「dex 自安装后未被改动」，防不住首次记录之前就被替换的旧插件。
     */
    private fun verifyDexIntegrity(pluginId: String, dex: File, record: File = PluginIntegrity.recordFileFor(dex)) {
        when (val result = PluginIntegrity.verify(dex, record)) {
            VerifyResult.Verified -> Unit
            VerifyResult.NoRecord -> error(
                "插件校验失败：缺少 classes.dex 的安装记录（$pluginId），" +
                    "请重新安装该插件或在插件详情中确认信任以重建记录"
            )

            is VerifyResult.Mismatch -> error(
                "插件校验失败：classes.dex 与安装记录不一致" +
                    "（记录 ${result.recorded.take(16)}…，实际 ${result.actual.take(16)}…）"
            )
        }
    }
}

/**
 * 动态插件的 `classes.dex` 校验结果；非动态插件（无 dex）或目录不可读时返回 null。
 *
 * 抽成纯函数供 [com.mobileagent.agent.extension.ExtensionRepository] 在启动时核对已信任插件，
 * 判定口径与 [PluginLoader] 加载前一致（同一个 [PluginIntegrity.verify]）。
 */
internal fun verifyDexRecord(kind: String, dir: String): VerifyResult? {
    if (kind != PLUGIN_DYNAMIC || dir.isBlank()) return null
    val dex = File(dir, "classes.dex")
    if (!dex.isFile) return null
    return runCatching { PluginIntegrity.verify(dex) }.getOrNull()
}

/**
 * 已信任的动态插件是否应因校验记录无效而回退为未信任。
 *
 * 记录缺失（[VerifyResult.NoRecord]）与记录不符（[VerifyResult.Mismatch]）都算：
 * 前者加载会被拒（不再静默补记），后者本身就是篡改信号，都不该继续保持「已信任」外观。
 */
internal fun shouldDemoteTrust(result: VerifyResult): Boolean =
    result is VerifyResult.NoRecord || result is VerifyResult.Mismatch

/**
 * 动态插件的父类加载器：只把「插件契约 + 语言运行时 + 平台公开 API」放行给插件 dex，
 * 其余宿主类（含 com.mobileagent 内部的数据库、仓库、提示词、宿主桥）一律拒绝。
 *
 * 为什么需要它：把宿主的 ClassLoader 直接当 DexClassLoader 的 parent 时，
 * 插件里一句 `Class.forName("com.mobileagent.data.prefs.SettingsStore")` 就能拿到宿主
 * 内部类并反射调用，插件边界形同虚设。
 *
 * 注意：这里只做**类可见性**收敛，不构成完整沙箱（插件仍运行在同一进程/同一 VM 内）。
 * 判定逻辑是纯函数 [isClassVisibleToPlugin]，便于单测。
 */
internal class PluginParentClassLoader(
    private val host: ClassLoader
) : ClassLoader(null as ClassLoader?) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (!isClassVisibleToPlugin(name)) {
            throw ClassNotFoundException("插件无权访问宿主类: $name")
        }
        val clazz = host.loadClass(name)
        if (resolve) resolveClass(clazz)
        return clazz
    }

    // 资源读取交给宿主：插件包里的资源由 DexClassLoader 自己找，父级只需能读到平台资源
    override fun getResource(name: String): java.net.URL? = host.getResource(name)

    override fun getResourceAsStream(name: String): java.io.InputStream? = host.getResourceAsStream(name)

    override fun getResources(name: String): java.util.Enumeration<java.net.URL> = host.getResources(name)
}

/**
 * 插件允许访问的类名前缀。
 * - [PLUGIN_API_PREFIXES]：跨进程/跨版本稳定的插件契约（接口 + 数据类）。
 * - 语言与平台运行时不屏蔽：屏蔽也无法形成隔离（dex 里内联的调用仍会执行），
 *   只会让正常插件在 Log / JSON 处理上莫名崩溃。
 */
private val PLUGIN_API_PREFIXES = listOf(
    "com.mobileagent.agent.plugin.PluginEntry",
    "com.mobileagent.agent.plugin.PluginTool"
)

private val ALLOWED_RUNTIME_PREFIXES = listOf(
    "java.", "javax.", "kotlin.", "kotlinx.", "android.", "dalvik.", "org.json.", "org.xml.", "org.w3c.", "org.apache."
)

/** 类名是否对插件可见（纯函数，便于单测）。 */
internal fun isClassVisibleToPlugin(className: String): Boolean {
    if (PLUGIN_API_PREFIXES.any { className.startsWith(it) }) return true
    if (ALLOWED_RUNTIME_PREFIXES.any { className.startsWith(it) }) return true
    // 数组描述符（如 [Lcom.mobileagent.Foo;）按元素类型判定，否则会误放行
    if (className.startsWith("[")) return isClassVisibleToPlugin(className.trimStart('[').removePrefix("L").removeSuffix(";"))
    return false
}
