package com.mobileagent.agent.extension

import android.content.Context
import android.net.Uri
import com.mobileagent.agent.HighRiskTools
import com.mobileagent.agent.McpToolSource
import com.mobileagent.agent.PluginToolSource
import com.mobileagent.agent.SkillToolSource
import com.mobileagent.agent.ToolSource
import com.mobileagent.agent.tools.normalizeSkillResources
import com.mobileagent.agent.tools.syncSkillResourcesOnDisk
import com.mobileagent.agent.tools.validateSkillResources
import com.mobileagent.agent.mcpToolName
import com.mobileagent.agent.pluginToolName
import com.mobileagent.agent.pluginToolPrefix
import com.mobileagent.agent.plugin.PluginIntegrity
import com.mobileagent.agent.plugin.PluginLoader
import com.mobileagent.agent.plugin.VerifyResult
import com.mobileagent.agent.plugin.shouldDemoteTrust
import com.mobileagent.agent.plugin.verifyDexRecord
import com.mobileagent.data.repo.ExtensionListHolder
import com.mobileagent.data.repo.replaceOrAppend
import com.mobileagent.data.mcp.McpConnection
import com.mobileagent.data.mcp.McpHttpClient
import com.mobileagent.data.mcp.McpStdioClient
import com.mobileagent.data.prefs.ExtensionStore
import com.mobileagent.data.prefs.*
import com.mobileagent.agent.plugin.js.AndroidHostBridge
import com.mobileagent.agent.plugin.js.JsPluginRegistry
import com.mobileagent.agent.plugin.js.UiActionResult
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.McpServerConfig
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillOrigin
import com.mobileagent.model.sanitizeSkillDirName
import com.mobileagent.model.TRANSPORT_STDIO
import com.mobileagent.model.convertExternalToolPkg
import com.mobileagent.model.extractedSkill
import com.mobileagent.model.hasMcpConfig
import com.mobileagent.model.parsePluginManifest
import com.mobileagent.model.pluginProviderId
import com.mobileagent.model.resolveProviderSlot
import com.mobileagent.util.AppLog
import com.mobileagent.util.WireJson
import com.mobileagent.util.isPathInside
import com.mobileagent.util.resolveInside
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream

/**
 * 插件 id 对应的安装目录；id 来自包内 plugin.json（不可信），
 * 必须拒绝让目录落在 [root] 之外或等于 [root]（否则可删/写到任意位置）。
 */
internal fun pluginDirUnder(root: File, id: String): File {
    val dir = File(root, id)
    val parentPath = runCatching { dir.canonicalFile.parentFile?.canonicalPath }.getOrNull()
    require(parentPath != null && parentPath == root.canonicalPath) { "非法插件 id: $id" }
    return dir
}

/**
 * 插件升级时保留宿主私有 KV。尤其是 kv.secure：它的密文由 Android Keystore 中
 * pluginId 派生的密钥加密；若只替换插件目录而不搬迁密文，更新后账号会全部消失。
 * 只复制宿主管理的两个固定文件，且旧目录的内容覆盖新 ZIP 内同名条目，避免包覆盖用户数据。
 */
internal fun clearPackagedPluginKv(stagingDir: File) {
    // 包内自带的 `classes.dex.sha256` 一律丢弃：校验记录只能由宿主在安装时按当前 dex 现算，
    // 不能让压缩包自己声明「这份 dex 的摘要是什么」。
    listOf("kv.json", "kv.secure", "classes.dex" + PluginIntegrity.PLUGIN_DEX_RECORD_SUFFIX).forEach { name ->
        val packaged = File(stagingDir, name)
        if (packaged.exists() && !packaged.delete()) {
            throw IllegalStateException("无法清理插件包内保留文件: $name")
        }
    }
}

internal fun preservePluginKv(previousDir: File, stagingDir: File) {
    listOf("kv.json", "kv.secure").forEach { name ->
        val source = File(previousDir, name)
        if (!source.isFile) return@forEach
        val target = File(stagingDir, name)
        target.parentFile?.mkdirs()
        source.copyTo(target, overwrite = true)
    }
}

/** 目录替换失败时恢复旧插件，避免升级失败导致现有插件和账号数据丢失。 */
internal fun replacePluginDirectory(stagingDir: File, targetDir: File) {
    val backup = File(targetDir.parentFile, ".${targetDir.name}.backup-${System.nanoTime()}")
    val hadTarget = targetDir.exists()
    if (hadTarget && !targetDir.renameTo(backup)) {
        throw IllegalStateException("无法暂存旧插件目录")
    }
    try {
        if (!stagingDir.renameTo(targetDir)) throw IllegalStateException("安装失败：无法写入插件目录")
        if (backup.exists()) backup.deleteRecursively()
    } catch (error: Throwable) {
        if (hadTarget && backup.exists() && !targetDir.exists()) {
            backup.renameTo(targetDir)
        }
        throw error
    }
}

/**
 * 安装/升级时在**暂存目录**里写下 `classes.dex` 的校验记录（替换目录之前调用）。
 *
 * 为什么必须在替换前写：记录写失败时旧目录与旧插件都没被动过，安装整体失败即可回退；
 * 若先替换再写，写失败会留下一个「dex 全新、无记录」的插件——按加载期规则它必被拒绝，
 * 而旧版本已经被覆盖删掉，用户只剩「重装才能用」的死局。
 * 非动态插件（声明式 / JS）暂存目录没有 `classes.dex`，直接跳过。
 * 插件包自带的同名记录条目会被这里覆盖，以当前 dex 的真实摘要为准。
 */
internal fun writeDexRecordForStaging(stagingDir: File): Result<Unit> {
    val dex = File(stagingDir, "classes.dex")
    if (!dex.isFile) return Result.success(Unit)
    return runCatching {
        PluginIntegrity.writeRecord(dex, PluginIntegrity.recordFileFor(dex))
        Unit
    }
}

/**
 * 消费一个 ZIP 条目的全部解压数据，同时只保留前 [keepBytes] 字节用于文本识别。
 * 即使条目名不受信任、内容不是文本或最终被跳过，也必须计入实际解压字节上限。
 */
internal data class BoundedZipEntry(val prefix: ByteArray, val totalBytes: Long)

internal fun readZipEntryBounded(
    input: java.io.InputStream,
    keepBytes: Int,
    maxBytes: Long
): BoundedZipEntry {
    require(keepBytes >= 0) { "keepBytes 不能为负数" }
    require(maxBytes >= 0) { "maxBytes 不能为负数" }
    val retained = java.io.ByteArrayOutputStream(minOf(keepBytes, 16 * 1024))
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) error("插件包解压总量超过上限（${maxBytes / 1024 / 1024}MB）")
        val remaining = keepBytes - retained.size()
        if (remaining > 0) retained.write(buffer, 0, minOf(read, remaining))
    }
    return BoundedZipEntry(retained.toByteArray(), total)
}

/**
 * 把 [input] 复制到 [sink]，最多写 [limit] 字节；超限抛错。
 *
 * 不用 `copyTo`：它按条目自报长度/直到 EOF 复制，遇到伪造 size 的 zip 会一直写下去。
 * 这里按**实际字节**累计并返回写入量（负数 [limit] 表示已经超额，同样抛错）。
 * 抽成顶层纯函数以便 JVM 单测覆盖（installPlugin 依赖 Context/Uri 无法单测）。
 */
@Throws(java.io.IOException::class)
internal fun copyWithLimit(
    input: java.io.InputStream,
    sink: java.io.OutputStream,
    limit: Long,
    maxTotalBytes: Long
): Long {
    if (limit <= 0) error("插件包解压总量超过上限（${maxTotalBytes / 1024 / 1024}MB）")
    var written = 0L
    val buffer = ByteArray(32 * 1024)
    while (true) {
        val n = input.read(buffer)
        if (n <= 0) break
        written += n
        if (written > limit) error("插件包解压总量超过上限（${maxTotalBytes / 1024 / 1024}MB）")
        sink.write(buffer, 0, n)
    }
    return written
}

/**
 * 删除插件前校验目录：[dir] 可能来自备份 JSON（不可信），
 * 必须严格落在 [root] 之内（不等于 [root]，比较含分隔符防前缀绕过，canonical 解析符号链接）。
 */
internal fun isDeletablePluginDir(root: File, dir: String): Boolean {
    if (dir.isBlank()) return false
    val rootPath = runCatching { root.canonicalPath }.getOrNull() ?: return false
    val targetPath = runCatching { File(dir).canonicalPath }.getOrNull() ?: return false
    return targetPath != rootPath && targetPath.startsWith(rootPath + File.separator)
}

/** 插件界面动作的结果：更新界面 / 插件忙 / 脚本没有 uiAction。 */
sealed interface PluginUiUpdate {
    /** 成功：新的界面描述 JSON。 */
    data class Updated(val json: String) : PluginUiUpdate

    /** 插件正忙于执行工具或长 HTTP，本次动作未执行。 */
    data object Busy : PluginUiUpdate

    /** 脚本没有 uiAction。 */
    data object NoHandler : PluginUiUpdate
}

/** 插件详情页展示的包内文件条目。 */
data class PluginFileEntry(
    val path: String,
    val sizeBytes: Long,
    val readable: Boolean,
    val sensitive: Boolean = false
)

/**
 * 扩展（MCP 服务 / 技能）管理：负责持久化、连接、工具发现，
 * 并把启用的扩展汇总成 [ToolSource] 交给 [onSourcesChanged]（写入 ToolRegistry）。
 */
class ExtensionRepository(
    private val context: Context,
    private val store: ExtensionStore,
    private val settingsStore: SettingsStore,
    private val workspaceProvider: WorkspaceProvider,
    private val onSourcesChanged: (List<ToolSource>) -> Unit,
    /**
     * GitHub 已登录 token 来源，最终传给 [AndroidHostBridge] 供 `host.github` 用。
     * 由组合根注入（WP-2.2）：仓库层不直接读 ServiceLocator。
     */
    private val githubTokenProvider: () -> String
) {

    // @Volatile 可见性 + 写操作整段互斥，都收敛到 ExtensionListHolder 里（见该类注释）：
    // 「读旧值 → 合并 → 赋值 → 落盘」若不加锁，并发保存会互相覆盖。
    // 持锁期间只做内存合并与落盘；网络/子进程（listTools）一律放在锁外。
    private val serverList = ExtensionListHolder<McpServerConfig>({ it.id }) { store.setMcpServers(it) }
    private val skillWriteMutex = Mutex()
    private val pluginWriteMutex = Mutex()

    private val skillListHolder = ExtensionListHolder<SkillConfig>({ it.id }) { store.setSkills(it) }
    private val pluginListHolder = ExtensionListHolder<InstalledPlugin>({ it.manifest.id }) { store.setPlugins(it) }

    private val connections = ConcurrentHashMap<String, McpConnection>()

    val mcpServers: Flow<List<McpServerConfig>> = store.mcpServers
    val skillList: Flow<List<SkillConfig>> = store.skills
    val pluginList: Flow<List<InstalledPlugin>> = store.plugins

    /** 当前已安装插件快照（供应商注册表 / 备份用）；不要在主线程频繁调。 */
    fun installedPlugins(): List<InstalledPlugin> = pluginListHolder.snapshot()

    /** 已启用的技能（供对话把目录拼进系统提示）。 */
    fun enabledSkills(): List<SkillConfig> = skillListHolder.snapshot().filter { it.enabled }

    /**
     * 全部已安装技能（含禁用的）。给只读的 extension_files 工具用：
     * 读扩展文件要能列出「已安装但被禁用」的技能，否则用户会以为技能丢了。
     */
    fun allSkills(): List<SkillConfig> = skillListHolder.snapshot()

    /** 启用插件的提示词片段（供对话拼进系统提示）；代码类插件必须先经信任。 */
    fun enabledPluginPrompts(): List<String> =
        filterEnabledPluginPrompts(pluginListHolder.snapshot())

    suspend fun start() {
        val loadedServers = store.mcpServers.first()
        val loadedSkills = store.skills.first()
        val loadedPlugins = store.plugins.first()
        serverList.reset(loadedServers)
        skillListHolder.reset(loadedSkills)
        pluginListHolder.reset(loadedPlugins)
        demoteUnverifiedPlugins(loadedPlugins)
        migrateLegacyPluginToolNames(pluginListHolder.snapshot())
        publish()
    }

    /**
     * 已信任的动态插件若 `classes.dex` 校验记录缺失或与实际不符，加载必然失败（见 [PluginLoader]）。
     * 这里把它们回退为未信任并落盘，界面回到「需确认信任」状态，避免「看起来已启用却没有工具」。
     *
     * 只处理记录缺失/不符这一状态本身，不改 dex、不重建记录：重建只能由用户显式信任触发（[trustPlugin]）。
     */
    private suspend fun demoteUnverifiedPlugins(plugins: List<InstalledPlugin>) {
        val invalidIds = plugins.filter { it.trusted }
            .filter { verifyDexRecordOf(it)?.let(::shouldDemoteTrust) == true }
            .map { it.manifest.id }
        if (invalidIds.isEmpty()) return
        invalidIds.forEach { AppLog.error(LOG_TAG, "插件校验记录无效，已回退为未信任：$it") }
        pluginListHolder.update { current ->
            val ids = invalidIds.toSet()
            current.map { if (it.manifest.id in ids) it.copy(trusted = false) else it }
        }
    }

    /** 仅动态插件有 `classes.dex`；返回它的校验结果，非动态 / 目录不可读时为 null。 */
    private fun verifyDexRecordOf(plugin: InstalledPlugin): VerifyResult? =
        verifyDexRecord(plugin.manifest.kind, plugin.dir)

    /**
     * 用户显式信任代码类插件：按**当前** `classes.dex` 重写校验记录后再置为信任+启用。
     *
     * 这是「无记录 / 记录不符」之后唯一的重建入口——用户知情确认，替代此前加载期自动补记的做法。
     * 写记录失败则不改变信任状态，返回 false。
     */
    /** 检查已登记插件的本地目录是否存在且位于插件根目录内（用于区分备份恢复后的缺失文件提示）。 */
    fun hasInstalledPluginDir(id: String): Boolean {
        val current = pluginListHolder.snapshot().firstOrNull { it.manifest.id == id } ?: return false
        val pluginsRoot = File(context.filesDir, "plugins")
        val dir = File(current.dir)
        return current.dir.isNotBlank() && dir.isDirectory && isPathInside(pluginsRoot, dir)
    }

    suspend fun trustPlugin(plugin: InstalledPlugin): Boolean = pluginWriteMutex.withLock {
        val current = pluginListHolder.snapshot().firstOrNull { it.manifest.id == plugin.manifest.id }
            ?: return@withLock false
        val pluginsRoot = File(context.filesDir, "plugins")
        val dir = File(current.dir)
        if (current.dir.isBlank() || !dir.isDirectory || !isPathInside(pluginsRoot, dir)) return@withLock false
        if (recordDexIntegrity(dir).isFailure) return@withLock false
        val trusted = pluginListHolder.replaceIfPresent(current.manifest.id) {
            it.copy(trusted = true, enabled = true)
        } ?: return@withLock false
        // 覆盖安装声明了 toolPrefix 的新版本插件时，信任后立刻迁移并清理旧前缀工具名
        migrateLegacyPluginToolNames(listOf(trusted))
        ensurePluginToolsEnabled(trusted)
        publish()
        true
    }

    /**
     * 工具命名规则修复后，只迁移此前确实处于启用状态的插件工具；
     * 用户主动关闭的工具不会被重新打开。迁移范围适用于所有 JS/Dynamic/Declarative 插件，不绑定具体插件。
     */
    private suspend fun migrateLegacyPluginToolNames(plugins: List<InstalledPlugin>) {
        val enabled = settingsStore.settings.first().enabledTools
        if (enabled.isEmpty()) return
        val add = linkedSetOf<String>()
        val remove = linkedSetOf<String>()
        plugins.filter { it.enabled && it.trusted }.forEach outer@{ plugin ->
            // 加载出来的 AgentTool.name 已是新规则下的完整工具名，不能再次套 pluginToolName()。
            val currentNames = runCatching { PluginLoader.load(context, plugin, workspaceProvider, githubTokenProvider) }
                .onFailure { AppLog.error(LOG_TAG, "迁移插件工具名称失败: ${plugin.manifest.id}", it) }
                .getOrDefault(emptyList())
                .map { it.name }
                .toSet()
            if (currentNames.isEmpty()) return@outer
            val (toRemove, toAdd) = computeLegacyPluginToolMigrations(
                pluginId = plugin.manifest.id,
                toolPrefix = plugin.manifest.toolPrefix,
                manifestToolNames = plugin.manifest.tools.map { it.name },
                loadedToolNames = currentNames,
                enabledTools = enabled
            )
            remove += toRemove
            add += toAdd
        }
        if (remove.isNotEmpty() || add.isNotEmpty()) {
            settingsStore.migrateEnabledTools(remove, add)
        }
    }

    suspend fun saveServer(server: McpServerConfig) {
        closeConnection(server.id)
        serverList.upsert(server)
        publish()
    }

    suspend fun deleteServer(id: String) {
        val removed = serverList.remove(id)
        closeConnection(id)
        if (removed != null) removeToolNames(removed)
        publish()
    }

    /** 连接服务并刷新 tools/list，返回工具数量。 */
    // 取消不是「操作失败」：末尾统一原样抛出，否则会被当成失败结果吞掉
    suspend fun refreshServer(id: String): Result<Int> = runCatching {
        // 取快照与 listTools() 在锁外（可能在网络/子进程上等很久）；写回时回锁
        val server = serverList.snapshot().firstOrNull { it.id == id } ?: error("服务不存在")
        closeConnection(id)
        val tools = connection(server).listTools()
        var stale = false
        val updated = serverList.replaceIfPresent(id) { cur ->
            val unchanged = cur.transport == server.transport &&
                cur.url == server.url &&
                cur.command == server.command &&
                cur.headers == server.headers
            if (!unchanged) {
                stale = true
                cur
            } else {
                cur.copy(tools = tools)
            }
        }
        // 期间可能被 deleteServer 删掉或 saveServer 修改了连接配置：丢弃陈旧结果不再覆盖启用
        if (stale) {
            closeConnection(id)
            return@runCatching 0
        }
        if (updated != null) {
            enableToolNames(updated)
            publish()
        }
        tools.size
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun saveSkill(skill: SkillConfig) {
        skillListHolder.upsert(skill)
        publish()
    }

    /**
     * 编辑保存：名字与其他条目冲突时**拒绝**并返回冲突名，成功返回 null。
     *
     * 为什么不在 [saveSkill] 里直接合并：编辑场景下用户改的是这一条的正文，
     * 若静默按名合并，会把「另一条同名技能」的内容覆盖掉——用户看不到自己删了谁。
     * 导入场景（[saveSkillReplacingByName]）语义相反：重装同名技能本就该覆盖旧版本。
     * 两者不能共用一条路径，所以在这里显式分流。
     */
    suspend fun saveSkillChecked(skill: SkillConfig): String? =
        saveSkillWithResourcesChecked(skill).exceptionOrNull()?.message

    /**
     * 编辑/新建技能并同步附属脚本资源到磁盘。
     * 校验：拒绝直接修改只读来源项、拒绝重名、校验附属资源路径/扩展名/大小。
     * 成功返回保存后的 [SkillConfig]，失败返回含明确原因的 [Result.failure]。
     */
    suspend fun saveSkillWithResourcesChecked(skill: SkillConfig): Result<SkillConfig> = skillWriteMutex.withLock {
        val current = skillListHolder.snapshot()
        val existing = current.firstOrNull { it.id == skill.id }
        if (existing?.isReadOnlyOrigin == true) {
            return@withLock Result.failure(IllegalStateException("该技能来自只读来源，无法直接修改；请先复制为本地副本"))
        }
        val cleanName = skill.name.trim()
        if (cleanName.isEmpty()) {
            return@withLock Result.failure(IllegalArgumentException("技能名称不能为空"))
        }
        val conflict = findNameConflict(current, skill.copy(name = cleanName))
        if (conflict != null) {
            return@withLock Result.failure(IllegalStateException("已有同名技能「$conflict」，请换一个名称"))
        }
        val resourceError = validateSkillResources(skill.resources)
        if (resourceError != null) {
            return@withLock Result.failure(IllegalArgumentException(resourceError))
        }
        val normalizedResources = normalizeSkillResources(skill.resources)
        val normalizedPaths = skill.paths.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        // 保留既有 resourceDirName，重命名技能时不破坏已有脚本落盘路径；首次带资源时按消毒名建唯一目录（防不同技能消毒碰撞）
        val otherSkills = current.filter { it.id != skill.id }
        val dirName = when {
            existing != null && existing.resourceDirName.isNotBlank() -> existing.resourceDirName
            skill.resourceDirName.isNotBlank() -> allocateUniqueSkillDirName(otherSkills, skill.resourceDirName, skill.id)
            normalizedResources.isNotEmpty() -> allocateUniqueSkillDirName(otherSkills, cleanName, skill.id)
            else -> ""
        }
        val installed = withContext(Dispatchers.IO) {
            if (dirName.isNotBlank()) {
                syncSkillResourcesOnDisk(context.filesDir, dirName, normalizedResources)
            } else {
                emptyMap()
            }
        }
        val syncedContent = if (normalizedResources.isNotEmpty() || existing?.resources?.isNotEmpty() == true) {
            com.mobileagent.agent.tools.appendResourceIndex(skill.content, installed)
        } else {
            skill.content
        }
        val finalSkill = skill.copy(
            name = cleanName,
            description = skill.description.trim(),
            content = syncedContent,
            paths = normalizedPaths,
            resources = normalizedResources,
            resourceDirName = if (normalizedResources.isNotEmpty()) dirName else ""
        )
        skillListHolder.upsert(finalSkill)
        publish()
        Result.success(finalSkill)
    }

    /** 将指定技能（尤其是只读内置/插件分发技能）复制为可编辑的本地副本。 */
    suspend fun duplicateSkillAsLocal(id: String): SkillConfig? = skillWriteMutex.withLock {
        val current = skillListHolder.snapshot()
        val source = current.firstOrNull { it.id == id } ?: return@withLock null
        val newId = java.util.UUID.randomUUID().toString()
        val newName = uniqueCopySkillName(current, source.name)
        val newDirName = if (source.resources.isNotEmpty()) {
            allocateUniqueSkillDirName(current, newName, newId)
        } else ""
        val installed = if (source.resources.isNotEmpty() && newDirName.isNotBlank()) {
            withContext(Dispatchers.IO) {
                syncSkillResourcesOnDisk(context.filesDir, newDirName, source.resources)
            }
        } else {
            emptyMap()
        }
        val syncedContent = if (source.resources.isNotEmpty()) {
            com.mobileagent.agent.tools.appendResourceIndex(source.content, installed)
        } else {
            source.content
        }
        val copy = source.copy(
            id = newId,
            name = newName,
            content = syncedContent,
            enabled = true,
            origin = SkillOrigin.LOCAL,
            sourceLabel = source.name,
            resourceDirName = newDirName
        )
        skillListHolder.upsert(copy)
        publish()
        copy
    }

    /**
     * 按名字覆盖式保存技能：同名首个条目被替换（复用其 id 与启用状态，位置不变），
     * 多余的同名重复条目一并清掉；没有同名则追加到末尾。
     *
     * 为什么需要它：导入 SKILL.md 时 id 每次都是新 UUID（见 `buildSkillFrom`），
     * 而 [skillListHolder] 按 id 去重——直接 [saveSkill] 只会不断追加同名条目，
     * 旧条目排在前面并继续被加载，工具描述里承诺的「覆盖旧版本」并不成立。
     */
    suspend fun saveSkillReplacingByName(skill: SkillConfig) {
        saveSkillReplacingByNameChecked(skill)
    }

    /** 带只读保护的覆盖式导入：同名目标若为内置/插件分发等只读来源，拒绝覆盖。 */
    suspend fun saveSkillReplacingByNameChecked(skill: SkillConfig): Result<SkillConfig> = skillWriteMutex.withLock {
        val sameName = skillListHolder.snapshot().firstOrNull { it.name == skill.name }
        if (sameName?.isReadOnlyOrigin == true) {
            return@withLock Result.failure(IllegalStateException("已有同名的只读技能「${sameName.name}」，无法通过导入覆盖"))
        }
        validateSkillResources(skill.resources)?.let { err ->
            return@withLock Result.failure(IllegalArgumentException(err))
        }
        val oldDirName = sameName?.effectiveResourceDirName().orEmpty()
        skillListHolder.update { mergeSkillInto(it, skill) }
        if (oldDirName.isNotBlank() && skill.resources.isEmpty() && !isSkillDirShared(skillListHolder.snapshot(), oldDirName)) {
            withContext(Dispatchers.IO) {
                val skillsRoot = File(context.filesDir, "skills")
                val target = File(skillsRoot, oldDirName)
                if (isDeletablePluginDir(skillsRoot, target.absolutePath)) {
                    runCatching { target.deleteRecursively() }
                        .onFailure { e -> AppLog.error(LOG_TAG, "覆盖导入清理旧技能资源目录失败: ${target.absolutePath}", e) }
                }
            }
        }
        publish()
        Result.success(skill)
    }

    suspend fun deleteSkill(id: String) = skillWriteMutex.withLock {
        val existing = skillListHolder.snapshot().firstOrNull { it.id == id }
        if (existing?.isReadOnlyOrigin == true) return@withLock
        val removed = skillListHolder.remove(id)
        if (removed != null) {
            val dirName = removed.effectiveResourceDirName()
            val stillShared = isSkillDirShared(skillListHolder.snapshot(), dirName)
            if (!stillShared && dirName.isNotBlank()) {
                withContext(Dispatchers.IO) {
                    val skillsRoot = File(context.filesDir, "skills")
                    val target = File(skillsRoot, dirName)
                    if (isDeletablePluginDir(skillsRoot, target.absolutePath)) {
                        runCatching { target.deleteRecursively() }
                            .onFailure { e -> AppLog.error(LOG_TAG, "删除技能资源目录失败: ${target.absolutePath}", e) }
                    }
                }
            }
        }
        publish()
    }

    /** 安装插件包（zip：根目录含 plugin.json，动态插件另含 classes.dex）。 */
    suspend fun installPlugin(uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
        val root = File(context.filesDir, "plugins").apply { mkdirs() }
        val temp = File(root, "tmp-${System.currentTimeMillis()}-${java.util.UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(input).use { zip ->
                    var entry = zip.nextEntry
                    var totalBytes = 0L
                    var entryCount = 0
                    while (entry != null) {
                        entryCount++
                        // 条目数上限：防「几百万个空条目」把 inode 和解析时间吃光
                        if (entryCount > MAX_ENTRIES) error("插件包条目过多（上限 $MAX_ENTRIES）")
                        val out = File(temp, entry.name)
                        // 前缀比较必须带分隔符，否则 "../tmp-<后缀>/x" 这类条目会被判为合法
                        if (!isInside(temp, out)) error("非法路径: ${entry.name}")
                        if (entry.isDirectory) {
                            out.mkdirs()
                            // ZIP 目录条目通常为空，但不能信任其内容长度；也按实际解压量计入总上限。
                            totalBytes += readZipEntryBounded(
                                zip,
                                keepBytes = 0,
                                maxBytes = MAX_TOTAL_BYTES - totalBytes
                            ).totalBytes
                        } else {
                            out.parentFile?.mkdirs()
                            // 累计字节上限：zip 的 size 字段可伪造（声明 1KB 实际解出 10GB），
                            // 所以按**实际写入**的字节累加，超了立刻中止并清掉临时目录
                            out.outputStream().use { sink ->
                                totalBytes += copyWithLimit(zip, sink, MAX_TOTAL_BYTES - totalBytes, MAX_TOTAL_BYTES)
                            }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            } ?: error("无法读取文件")

            val manifestFile = File(temp, "plugin.json")
            if (!manifestFile.isFile) error("包内缺少 plugin.json")
            if (manifestFile.length() > MAX_PLUGIN_MANIFEST_BYTES) error("plugin.json 超过大小上限")
            val manifest = parsePluginManifest(manifestFile.readText()) ?: error("plugin.json 解析失败")
            if (manifest.kind == PLUGIN_DECLARATIVE) {
                validateDeclarativeTools(manifest.tools)?.let { error(it) }
            }

            pluginWriteMutex.withLock {
                val dir = pluginDirUnder(root, manifest.id)
                // kv.* 属于宿主运行时数据，不允许插件压缩包自带或覆盖。
                clearPackagedPluginKv(temp)
                if (dir.exists()) preservePluginKv(dir, temp)
                // 校验记录在替换目录**之前**写进暂存目录：写失败就整次安装失败、旧插件原封不动；
                // 先替换后写会留下「新 dex + 无记录」的插件，加载期必被拒绝而旧版本已被删。
                writeDexRecordForStaging(temp).getOrThrow()
                JsPluginRegistry.abort(manifest.id)
                JsPluginRegistry.invalidate(manifest.id)
                replacePluginDirectory(temp, dir)

                val installed = InstalledPlugin(
                    manifest = manifest,
                    dir = dir.absolutePath,
                    enabled = true,
                    trusted = manifest.kind == PLUGIN_DECLARATIVE,
                    sourceUrl = sourceLabelOf(uri)
                )
                pluginListHolder.upsert(installed)
                if (installed.trusted) {
                    runCatching { ensurePluginToolsEnabled(installed) }
                        .onFailure {
                            if (it is CancellationException) throw it
                            AppLog.error("extension", "插件「${manifest.name}」自动启用工具失败", it)
                        }
                }
                publish()
            }
            manifest.name
        } catch (e: Exception) {
            temp.deleteRecursively()
            throw e
        }
    }.onFailure { if (it is CancellationException) throw it }
    }

    /** 安装内置示例插件：把 assets/plugins/<assetId>/ 下的文件复制到插件目录。 */
    suspend fun installBundled(assetId: String): Result<String> = withContext(Dispatchers.IO) {
        // 资产读取 / 复制 / 目录改名都是阻塞 I/O；调用方是 viewModelScope(Main)。
        runCatching {
        val root = File(context.filesDir, "plugins").apply { mkdirs() }
        val temp = File(root, "tmp-${System.currentTimeMillis()}-${java.util.UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            if (assetId.isBlank() || assetId.contains("..") || assetId.contains('/') || assetId.contains('\\')) {
                error("非法内置示例标识：$assetId")
            }
            val assetDir = "plugins/$assetId"
            val names = context.assets.list(assetDir).orEmpty()
            if (names.isEmpty()) error("找不到内置示例：$assetId")
            names.forEach { name ->
                if (name.contains("..") || name.contains('/') || name.contains('\\')) {
                    error("非法内置示例文件名：$name")
                }
                val out = File(temp, name)
                if (!isInside(temp, out)) error("内置示例路径越界：$name")
                context.assets.open("$assetDir/$name").use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
            }

            val manifestFile = File(temp, "plugin.json")
            if (!manifestFile.isFile) error("内置示例缺少 plugin.json")
            if (manifestFile.length() > MAX_PLUGIN_MANIFEST_BYTES) error("内置示例 plugin.json 超过大小上限")
            val manifest = parsePluginManifest(manifestFile.readText()) ?: error("plugin.json 解析失败")
            if (manifest.kind == PLUGIN_DECLARATIVE) {
                validateDeclarativeTools(manifest.tools)?.let { error(it) }
            }

            pluginWriteMutex.withLock {
                val dir = pluginDirUnder(root, manifest.id)
                // kv.* 属于宿主运行时数据，不允许插件压缩包自带或覆盖。
                clearPackagedPluginKv(temp)
                if (dir.exists()) preservePluginKv(dir, temp)
                // 校验记录在替换目录**之前**写进暂存目录：写失败就整次安装失败、旧插件原封不动；
                // 先替换后写会留下「新 dex + 无记录」的插件，加载期必被拒绝而旧版本已被删。
                writeDexRecordForStaging(temp).getOrThrow()
                JsPluginRegistry.abort(manifest.id)
                JsPluginRegistry.invalidate(manifest.id)
                replacePluginDirectory(temp, dir)

                val installed = InstalledPlugin(
                    manifest = manifest,
                    dir = dir.absolutePath,
                    enabled = true,
                    trusted = manifest.kind == PLUGIN_DECLARATIVE
                )
                pluginListHolder.upsert(installed)
                if (installed.trusted) {
                    runCatching { ensurePluginToolsEnabled(installed) }
                        .onFailure {
                            if (it is CancellationException) throw it
                            AppLog.error("extension", "插件「${manifest.name}」自动启用工具失败", it)
                        }
                }
                publish()
            }
            manifest.name
        } catch (e: Exception) {
            temp.deleteRecursively()
            throw e
        }
        }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * 安装来源的展示标签：优先 content:// 的 displayName（用户选中的文件名），
     * 退化到 lastPathSegment；都取不到时返回空串（= 未知来源）。
     * SAF 的 document id 形如 `primary:Download/xxx.zip`，直接展示会泄露存储卷名，故不用它。
     */
    private fun sourceLabelOf(uri: Uri): String =
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) {
                    cursor.getString(index)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        }.getOrNull()
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: ""

    /** [target] 是否落在目录 [root] 内（比较时含分隔符，防前缀绕过）。 */
    private fun isInside(root: File, target: File): Boolean = isPathInside(root, target)

    /**
     * 把 [input] 复制到 [sink]，最多写 [limit] 字节；超限抛错。
     *
     * 不用 `copyTo`：它按条目自报长度/直到 EOF 复制，遇到伪造 size 的 zip 会一直写下去。
     * 这里按**实际字节**累计并返回写入量（负数 [limit] 表示已经超额，同样抛错）。
     */
    suspend fun deletePlugin(id: String) = pluginWriteMutex.withLock {
        val currentPlugin = pluginListHolder.snapshot().firstOrNull { it.manifest.id == id }
        val enabledSnapshot = settingsStore.settings.first().enabledTools
        // 必须在删目录和 invalidate 之前收集工具名，否则 JS/Dynamic 插件的目录已删，PluginLoader.load 返回空列表。
        val loadedNames = currentPlugin?.let { plugin ->
            if (plugin.manifest.kind == PLUGIN_DECLARATIVE || plugin.trusted) {
                runCatching { PluginLoader.load(context, plugin, workspaceProvider, githubTokenProvider) }
                    .getOrDefault(emptyList())
                    .map { it.name }
                    .toSet()
            } else {
                emptySet()
            }
        }.orEmpty()
        val otherPlugins = pluginListHolder.snapshot().filterNot { it.manifest.id == id }
        val toolNamesToRemove = currentPlugin?.let {
            collectPluginToolNamesToClean(it, loadedNames, enabledSnapshot, otherPlugins)
        }.orEmpty()

        // 防止直接从仓库调用卸载时，旧插件网络请求仍在后台运行。
        JsPluginRegistry.abort(id)
        val removed = pluginListHolder.remove(id)
        JsPluginRegistry.invalidate(id)
        // 供应商插件可能在 started 表里挂着 providerStart 的状态，由上层 registry.sync 对账
        removed?.let {
            // 删目录与 Keystore 操作都是阻塞 I/O：调用方多为 viewModelScope(Main)，统一切到 IO。
            withContext(Dispatchers.IO) {
                val pluginsRoot = File(context.filesDir, "plugins")
                val safeDir = isDeletablePluginDir(pluginsRoot, it.dir)
                // 先校验目录合法性：越界目录只清理 Keystore 别名，绝不触发外部 mkdirs/文件删除。
                runCatching {
                    if (safeDir) {
                        AndroidHostBridge(context, it.manifest.id, it.dir, workspaceProvider, githubTokenProvider).secureKvClear()
                    } else {
                        AndroidHostBridge.clearSecureKeyAliasOnly(it.manifest.id)
                    }
                }.onFailure { error -> AppLog.error(LOG_TAG, "清理插件加密凭证失败: $id", error) }
                if (safeDir) {
                    runCatching { File(it.dir).deleteRecursively() }
                        .onFailure { e -> AppLog.error(LOG_TAG, "删除插件目录失败: ${it.dir}", e) }
                } else if (it.dir.isNotBlank()) {
                    AppLog.error(LOG_TAG, "插件 $id 的目录不在插件根目录内，已跳过删除: ${it.dir}")
                }
                // 同步清理动态插件的 dex 优化缓存目录（PluginLoader.loadDynamic 写入 codeCacheDir/plugins/<id>）
                val codeCacheRoot = File(context.codeCacheDir, "plugins")
                val codeCacheTarget = File(codeCacheRoot, it.manifest.id)
                if (isDeletablePluginDir(codeCacheRoot, codeCacheTarget.absolutePath)) {
                    runCatching { codeCacheTarget.deleteRecursively() }
                        .onFailure { e -> AppLog.error(LOG_TAG, "清理插件 dex 缓存失败: $id", e) }
                }
            }
            if (toolNamesToRemove.isNotEmpty()) {
                settingsStore.removeEnabledTools(toolNamesToRemove)
            }
            if (settingsStore.settings.first().preferredReadUrlAdapter == "plugin:$id") {
                settingsStore.setPreferredReadUrlAdapter("")
            }
            // 彻底卸载插件时同步移除其插件供应商配置（停用/取消信任不走 deletePlugin，仍保留配置）。
            val pluginPid = pluginProviderId(id)
            runCatching {
                settingsStore.updateStoredProviderConfigs { list ->
                    list.filterNot { entry -> entry.providerId == pluginPid }
                }
                val afterDelete = settingsStore.settings.first()
                if (afterDelete.providerId == pluginPid) {
                    settingsStore.switchProviderSlot(
                        slot = resolveProviderSlot(afterDelete.providerConfigs, "openai"),
                        expectedCurrentProviderId = pluginPid
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                AppLog.error(LOG_TAG, "清理已卸载插件供应商配置失败: $pluginPid", error)
            }
        }
        publish()
    }

    /** 撤销代码类插件的信任状态：立即中止并停用、清缓存与启用工具开关。 */
    suspend fun revokePluginTrust(id: String): Boolean = pluginWriteMutex.withLock {
        val current = pluginListHolder.snapshot().firstOrNull { it.manifest.id == id } ?: return@withLock false
        if (current.manifest.kind == PLUGIN_DECLARATIVE) return@withLock false
        val enabledSnapshot = settingsStore.settings.first().enabledTools
        val loadedNames = if (current.trusted) {
            runCatching { PluginLoader.load(context, current, workspaceProvider, githubTokenProvider) }
                .getOrDefault(emptyList())
                .map { it.name }
                .toSet()
        } else {
            emptySet()
        }
        val otherPlugins = pluginListHolder.snapshot().filterNot { it.manifest.id == id }
        val toRemove = collectPluginToolNamesToClean(current, loadedNames, enabledSnapshot, otherPlugins)
        JsPluginRegistry.abort(id)
        JsPluginRegistry.invalidate(id)
        val updated = pluginListHolder.replaceIfPresent(id) { it.copy(trusted = false, enabled = false) }
            ?: return@withLock false
        if (toRemove.isNotEmpty()) settingsStore.removeEnabledTools(toRemove)
        if (settingsStore.settings.first().preferredReadUrlAdapter == "plugin:$id") {
            settingsStore.setPreferredReadUrlAdapter("")
        }
        publish()
        updated.manifest.id == id
    }

    /**
     * 更新声明式插件清单（仅允许 [PLUGIN_DECLARATIVE]）：同步写回 plugin.json（若目录存在）与 DataStore，
     * 并刷新 enabledTools 中的工具名集合。代码类插件拒绝直接改清单，避免绕过完整性校验。
     */
    suspend fun updateDeclarativePlugin(
        pluginId: String,
        updatedManifest: PluginManifest
    ): Result<InstalledPlugin> = pluginWriteMutex.withLock {
        runCatching {
        val existing = pluginListHolder.snapshot().firstOrNull { it.manifest.id == pluginId }
            ?: error("插件不存在：$pluginId")
        require(existing.manifest.kind == PLUGIN_DECLARATIVE) { "仅声明式插件支持直接编辑清单" }
        require(updatedManifest.kind == PLUGIN_DECLARATIVE) { "不能将声明式插件类型改为代码类插件" }
        require(updatedManifest.id == pluginId) { "插件 ID 不可更改" }
        require(updatedManifest.name.isNotBlank()) { "插件名称不能为空" }
        validateDeclarativeTools(updatedManifest.tools)?.let { error(it) }

        val oldToolNames = existing.manifest.tools
            .map { pluginToolName(existing.manifest.id, it.name, existing.manifest.toolPrefix) }
            .toSet()
        val newToolNames = updatedManifest.tools
            .map { pluginToolName(updatedManifest.id, it.name, updatedManifest.toolPrefix) }
            .toSet()

        if (existing.dir.isNotBlank()) {
            withContext(Dispatchers.IO) {
                val pluginsRoot = File(context.filesDir, "plugins")
                if (isDeletablePluginDir(pluginsRoot, existing.dir)) {
                    val manifestFile = File(existing.dir, "plugin.json")
                    val encoded = WireJson.encoding.encodeToString(PluginManifest.serializer(), updatedManifest)
                    val tmpFile = File(manifestFile.parentFile, "plugin.json.tmp.${java.util.UUID.randomUUID().toString().take(8)}")
                    try {
                        java.io.FileOutputStream(tmpFile).use { out ->
                            out.write(encoded.toByteArray(Charsets.UTF_8))
                            out.fd.sync()
                        }
                        if (!tmpFile.renameTo(manifestFile)) {
                            throw java.io.IOException("无法原子替换插件清单：${manifestFile.name}")
                        }
                    } finally {
                        if (tmpFile.exists()) tmpFile.delete()
                    }
                }
            }
        }

        val updated = pluginListHolder.replaceIfPresent(pluginId) { it.copy(manifest = updatedManifest) }
            ?: error("插件已被删除：$pluginId")
        val removedTools = oldToolNames - newToolNames
        if (removedTools.isNotEmpty()) settingsStore.removeEnabledTools(removedTools)
        if (updated.enabled && newToolNames.isNotEmpty()) {
            settingsStore.addEnabledTools(newToolNames)
        }
        publish()
        updated
    }.onFailure { if (it is CancellationException) throw it }
    }

    /** 列出插件安装目录下的文件（按路径排序，屏蔽敏感凭证文件可读标记）。 */
    suspend fun listPluginFiles(id: String): List<PluginFileEntry> = withContext(Dispatchers.IO) {
        val plugin = pluginListHolder.snapshot().firstOrNull { it.manifest.id == id } ?: return@withContext emptyList()
        if (plugin.dir.isBlank()) return@withContext emptyList()
        val pluginsRoot = File(context.filesDir, "plugins")
        val dir = File(plugin.dir)
        if (!dir.isDirectory || !isPathInside(pluginsRoot, dir)) return@withContext emptyList()
        val out = mutableListOf<PluginFileEntry>()
        fun walk(current: File, prefix: String, depth: Int) {
            if (depth > 4 || out.size >= 200) return
            val children = current.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (out.size >= 200) return
                if (!isPathInside(dir, child)) continue
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    walk(child, rel, depth + 1)
                } else {
                    val sensitive = isPluginSensitiveFile(rel)
                    out += PluginFileEntry(
                        path = rel,
                        sizeBytes = child.length(),
                        readable = !sensitive && !isBinaryPluginFile(rel) && child.length() <= MAX_PLUGIN_PREVIEW_BYTES,
                        sensitive = sensitive
                    )
                }
            }
        }
        walk(dir, "", 0)
        out
    }

    /** 只读读取插件包内的文本文件（用于详情页源码检视）；拒绝敏感凭证与二进制文件。 */
    suspend fun readPluginTextFile(
        id: String,
        relativePath: String,
        maxChars: Int = 32_000
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val plugin = pluginListHolder.snapshot().firstOrNull { it.manifest.id == id }
                ?: error("插件不存在：$id")
            if (plugin.dir.isBlank()) error("该插件没有本地文件目录")
            val pluginsRoot = File(context.filesDir, "plugins")
            val dir = File(plugin.dir)
            if (!dir.isDirectory || !isPathInside(pluginsRoot, dir)) error("插件目录不可用")
            val file = resolveInside(dir, relativePath) ?: error("非法文件路径：$relativePath")
            val canonicalRel = file.canonicalFile.relativeTo(dir.canonicalFile).path.replace(File.separatorChar, '/')
            if (isPluginSensitiveFile(relativePath) || isPluginSensitiveFile(canonicalRel)) {
                error("该文件包含敏感凭证或内部校验数据，不支持预览")
            }
            if (!file.isFile) error("文件不存在：$relativePath")
            if (file.length() > MAX_PLUGIN_PREVIEW_BYTES) error("文件过大（超过 ${MAX_PLUGIN_PREVIEW_BYTES / 1024} KB）")
            val bytes = file.readBytes()
            if (bytes.any { it == 0.toByte() }) error("二进制文件不支持文本预览")
            val text = bytes.toString(Charsets.UTF_8)
            if (text.length <= maxChars) text
            else {
                var end = maxChars
                if (end in 1 until text.length &&
                    Character.isHighSurrogate(text[end - 1]) &&
                    Character.isLowSurrogate(text[end])
                ) {
                    end -= 1
                }
                text.substring(0, end) + "\n\n…（已截断，全文共 ${text.length} 字符）"
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * 打开插件配置界面：与 provider enabled 开关分离，用户可在停用插件时手工维护账号。
     * JS 插件仍必须先经用户信任；打开 UI 不会调用 providerStart，也不会启用供应商路由。
     */
    fun pluginUiJson(id: String): String? {
        val plugin = pluginListHolder.snapshot().firstOrNull { it.manifest.id == id } ?: return null
        if (plugin.manifest.kind != PLUGIN_DECLARATIVE && !plugin.trusted) return null
        if (plugin.manifest.kind == com.mobileagent.model.PLUGIN_JS) {
            JsPluginRegistry.tools(plugin) {
                AndroidHostBridge(context, plugin.manifest.id, plugin.dir, workspaceProvider, githubTokenProvider)
            }
        }
        return JsPluginRegistry.ui(id)
    }

    /**
     * 执行插件界面动作。[PluginUiUpdate.Busy] 表示插件正忙于执行工具/长请求，
     * 本次动作没有执行——界面要给出提示，不能让用户以为点了没反应。
     */
    fun pluginUiAction(id: String, action: String, valuesJson: String): PluginUiUpdate {
        val plugin = pluginListHolder.snapshot().firstOrNull { it.manifest.id == id }
            ?: return PluginUiUpdate.NoHandler
        if (plugin.manifest.kind != PLUGIN_DECLARATIVE && !plugin.trusted) {
            return PluginUiUpdate.NoHandler
        }
        return when (val result = JsPluginRegistry.action(id, action, valuesJson)) {
            is UiActionResult.Ok -> PluginUiUpdate.Updated(result.json)
            is UiActionResult.Busy -> PluginUiUpdate.Busy
            is UiActionResult.NoHandler -> PluginUiUpdate.NoHandler
        }
    }

    /**
     * 导入外部包：我们的插件包直接安装；外部 .toolpkg / 脚本包尽力转成声明式插件（默认未启用）；
     * 含 SKILL.md 或 MCP 配置的给出提示。
     */
    suspend fun importExternalPackage(uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        // readZipText 走 ContentResolver + 解压；调用方是 viewModelScope(Main)。
        runCatching {
        val files = readZipText(uri)
        if (files.isEmpty()) error("不是可识别的包（读不到文件）")

        if (files.keys.any { it.substringAfterLast('/') == "plugin.json" }) {
            return@runCatching "已安装插件：${installPlugin(uri).getOrThrow()}"
        }

        val manifest = convertExternalToolPkg(files)
        if (manifest != null) {
            pluginListHolder.upsert(
                InstalledPlugin(manifest = manifest, dir = "", enabled = false, trusted = false)
            )
            publish()
            val placeholders = manifest.tools.count { it.url.isBlank() }
            val skillNote = if (extractedSkill(files) != null) "；包内还含 SKILL.md，可到 Skill 标签导入" else ""
            return@runCatching "已导入外部包「${manifest.name}」：${manifest.tools.size} 个工具" +
                "（$placeholders 个需补实现，默认未启用）$skillNote"
        }

        if (extractedSkill(files) != null) return@runCatching "包内是 SKILL.md，请到 Skill 标签导入"
        if (hasMcpConfig(files)) return@runCatching "包内像是 MCP 配置，请到 MCP 标签手动添加"
        error("无法识别的外部包格式")
        }.onFailure { if (it is CancellationException) throw it }
    }

    /** 读取 zip 包内的文本文件（超 128KB 或含二进制字节的跳过）。 */
    private fun readZipText(uri: Uri): Map<String, String> {
        val result = mutableMapOf<String, String>()
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                var entryCount = 0
                var totalBytes = 0L
                while (entry != null) {
                    entryCount++
                    if (entryCount > MAX_ENTRIES) error("插件包条目过多（上限 $MAX_ENTRIES）")
                    val keepText = !entry.isDirectory && entry.name.length < 200
                    // 对所有条目（包括最终跳过的二进制/超长文件名）都统计实际解压字节，
                    // 否则攻击者可用海量非文本条目绕过单条文本长度限制耗尽 CPU/内存。
                    val bounded = readZipEntryBounded(
                        zip,
                        keepBytes = if (keepText) MAX_TEXT_BYTES + 1 else 0,
                        maxBytes = MAX_TOTAL_BYTES - totalBytes
                    )
                    totalBytes += bounded.totalBytes
                    if (keepText && bounded.totalBytes <= MAX_TEXT_BYTES) {
                        val text = String(bounded.prefix, Charsets.UTF_8)
                        if (text.none { it == '\u0000' }) result[entry.name] = text
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        } ?: error("无法读取文件")
        return result
    }

    suspend fun setPlugin(plugin: InstalledPlugin) = pluginWriteMutex.withLock {
        val updated = pluginListHolder.replaceIfPresent(plugin.manifest.id) {
            it.copy(enabled = plugin.enabled)
        } ?: return@withLock
        if (updated.enabled && updated.trusted) ensurePluginToolsEnabled(updated)
        publish()
    }

    /**
     * 安装完成后记录 `classes.dex` 的 SHA-256（记录文件与 dex 同目录，见 [PluginIntegrity]）。
     *
     * 声明式插件没有 dex，直接跳过。写记录失败时加载会被 [PluginLoader] 拒绝（无记录不放行），
     * 因此这里返回 [Result] 让调用方（安装流程 / 显式信任）自行决定是否继续。
     */
    private fun recordDexIntegrity(dir: File): Result<Unit> {
        val dex = File(dir, "classes.dex")
        if (!dex.isFile) return Result.success(Unit)
        return runCatching {
            PluginIntegrity.writeRecord(dex, PluginIntegrity.recordFileFor(dex))
            Unit
        }.onFailure { AppLog.error(LOG_TAG, "写入插件校验记录失败: ${dir.name}", it) }
    }

    private suspend fun ensurePluginToolsEnabled(plugin: InstalledPlugin) {
        val names = PluginLoader.load(context, plugin, workspaceProvider, githubTokenProvider).map { it.name }.toSet()
        if (names.isEmpty()) return
        settingsStore.addEnabledTools(names)
    }

    private suspend fun removePluginToolNames(plugin: InstalledPlugin) {
        val names = PluginLoader.load(context, plugin, workspaceProvider, githubTokenProvider).map { it.name }.toSet()
        if (names.isEmpty()) return
        settingsStore.removeEnabledTools(names)
    }

    private suspend fun enableToolNames(server: McpServerConfig) {
        val names = server.tools.map { mcpToolName(server, it.name) }.toSet()
        if (names.isEmpty()) return
        settingsStore.addEnabledTools(names)
    }

    private suspend fun removeToolNames(server: McpServerConfig) {
        val names = server.tools.map { mcpToolName(server, it.name) }.toSet()
        if (names.isEmpty()) return
        settingsStore.removeEnabledTools(names)
    }

    private fun publish() {
        val mcpServers = serverList.snapshot()
        val skillItems = skillListHolder.snapshot()
        val pluginItems = pluginListHolder.snapshot()
        val mcpSources = mcpServers
            .filter { it.enabled && it.tools.isNotEmpty() }
            .map { server -> McpToolSource(server, connection(server)) }
        val skillSources = if (skillItems.any { it.enabled }) listOf(SkillToolSource { skillItems }) else emptyList()
        val pluginSources = if (pluginItems.any { it.enabled }) {
            listOf(PluginToolSource({ pluginItems }, { PluginLoader.load(context, it, workspaceProvider, githubTokenProvider) }))
        } else {
            // 最后一个启用插件被卸载/停用时，PluginToolSource.tools() 不再被调用，必须主动清空高危插件名单
            HighRiskTools.replacePluginTools(emptyList())
            emptyList()
        }
        onSourcesChanged(mcpSources + skillSources + pluginSources)
    }

    private fun closeConnection(id: String) {
        (connections.remove(id) as? McpStdioClient)?.close()
    }

    private fun connection(server: McpServerConfig): McpConnection =
        connections.computeIfAbsent(server.id) {
            if (server.transport == TRANSPORT_STDIO) {
                McpStdioClient(server.command, File(context.filesDir, "workspace"))
            } else {
                McpHttpClient(server.url, server.headers)
            }
        }

    private companion object {
        const val LOG_TAG = "ExtensionRepository"
        const val MAX_TEXT_BYTES = 128 * 1024

        /** 插件包上限：条目数与解压后总字节。正常插件包远低于此（示例插件 <100KB）。 */
        const val MAX_ENTRIES = 2000
        const val MAX_TOTAL_BYTES = 64L * 1024 * 1024
        const val MAX_PLUGIN_MANIFEST_BYTES = 256 * 1024
        const val MAX_PLUGIN_PREVIEW_BYTES = 512 * 1024L
    }
}

/**
 * 把 [skill] 按名字合并进 [list]：
 * - 已有同名首个条目：原位替换内容，复用原 id 与 enabled（用户停用过的技能重装后仍是停用）；
 * - 存在多余的同名重复条目（本次去重逻辑上线前反复导入留下的）：一并移除；
 * - 没有同名：追加到末尾。
 */
internal fun mergeSkillInto(list: List<SkillConfig>, skill: SkillConfig): List<SkillConfig> {
    val keep = list.firstOrNull { it.name == skill.name }
    val merged = if (keep == null) skill else skill.copy(id = keep.id, enabled = keep.enabled)
    val pruned = list.filterNot { it.name == skill.name && it.id != merged.id }
    return replaceOrAppend(pruned, { it.id }, merged.id, merged)
}

/**
 * 编辑保存时的重名判定：返回被撞名的技能名，无冲突返回 null。
 *
 * 与自己同 id 的条目不算冲突（改名保持自身不变的情形）；空名不参与判定。
 * 抽成纯函数是为了能单测——[ExtensionRepository] 依赖 Context，构造代价高。
 */
internal fun findNameConflict(list: List<SkillConfig>, skill: SkillConfig): String? {
    val name = skill.name.trim()
    if (name.isEmpty()) return null
    return list.firstOrNull { it.id != skill.id && it.name.trim() == name }?.name
}

/**
 * 计算插件工具名从历史默认前缀（`plg_<id前4>_`）迁移到当前规则（含 `toolPrefix`）所需的增删集合。
 *
 * 兼容两类插件：
 * - 声明式插件：按 `manifestToolNames` 重算旧名与新名；
 * - JS / Dynamic 插件（`manifest.tools` 为空，工具由运行时动态导出）：当声明了自定义 `toolPrefix` 时，
 *   从已加载的新工具名反推工具后缀并拼出历史前缀旧名，避免旧名永久残留为孤儿开关。
 */
private val LEGACY_UNSAFE_TOOL_CHARS = Regex("[^A-Za-z0-9_]")

internal fun computeLegacyPluginToolMigrations(
    pluginId: String,
    toolPrefix: String,
    manifestToolNames: List<String>,
    loadedToolNames: Set<String>,
    enabledTools: Set<String>
): Pair<Set<String>, Set<String>> {
    val remove = linkedSetOf<String>()
    val add = linkedSetOf<String>()
    val legacyPrefix = pluginToolPrefix(pluginId)
    val currentPrefix = pluginToolPrefix(pluginId, toolPrefix)

    manifestToolNames.forEach { rawToolName ->
        val legacy = legacyPrefix + rawToolName.replace(LEGACY_UNSAFE_TOOL_CHARS, "_")
        val current = pluginToolName(pluginId, rawToolName, toolPrefix)
        if (legacy != current && legacy in enabledTools && current in loadedToolNames) {
            remove += legacy
            add += current
        }
    }

    if (legacyPrefix != currentPrefix) {
        loadedToolNames.forEach { current ->
            if (!current.startsWith(currentPrefix)) return@forEach
            val suffix = current.removePrefix(currentPrefix)
            if (suffix.isEmpty()) return@forEach
            val legacy = legacyPrefix + suffix
            if (legacy != current && legacy in enabledTools) {
                remove += legacy
                add += current
            }
        }
    }
    return remove to add
}


/**
 * 过滤可注入系统提示的插件提示词片段：
 * 声明式插件只要启用即生效；代码类（JS / Dynamic）插件必须同时满足已信任，防止未信任插件绕过信任门注入提示词。
 */
internal fun filterEnabledPluginPrompts(plugins: List<InstalledPlugin>): List<String> =
    plugins
        .filter { it.enabled && (it.manifest.kind == PLUGIN_DECLARATIVE || it.trusted) }
        .map { it.manifest.prompt.trim() }
        .filter { it.isNotEmpty() }

/**
 * 计算卸载/撤销信任某插件时需要从 `enabledTools` 中清理的全部工具名：
 * 合并 manifest 声明名、已加载工具名，以及按当前/历史插件前缀在 `enabledTools` 中命中的残留名。
 */
internal fun collectPluginToolNamesToClean(
    plugin: InstalledPlugin,
    loadedToolNames: Set<String>,
    enabledTools: Set<String>,
    otherPlugins: List<InstalledPlugin> = emptyList()
): Set<String> {
    val out = linkedSetOf<String>()
    out += loadedToolNames
    plugin.manifest.tools.forEach { spec ->
        out += pluginToolName(plugin.manifest.id, spec.name, plugin.manifest.toolPrefix)
        out += pluginToolName(plugin.manifest.id, spec.name)
    }
    val otherOwnedNames = linkedSetOf<String>()
    val otherPrefixes = linkedSetOf<String>()
    otherPlugins.forEach { other ->
        if (other.manifest.id == plugin.manifest.id) return@forEach
        otherPrefixes += pluginToolPrefix(other.manifest.id, other.manifest.toolPrefix)
        otherPrefixes += pluginToolPrefix(other.manifest.id)
        other.manifest.tools.forEach { spec ->
            otherOwnedNames += pluginToolName(other.manifest.id, spec.name, other.manifest.toolPrefix)
            otherOwnedNames += pluginToolName(other.manifest.id, spec.name)
        }
    }
    val currentPrefix = pluginToolPrefix(plugin.manifest.id, plugin.manifest.toolPrefix)
    val legacyPrefix = pluginToolPrefix(plugin.manifest.id)
    enabledTools.forEach { name ->
        val matchesCurrent = name.startsWith(currentPrefix) && currentPrefix !in otherPrefixes
        val matchesLegacy = name.startsWith(legacyPrefix) && legacyPrefix !in otherPrefixes
        if ((matchesCurrent || matchesLegacy) && name !in otherOwnedNames) {
            out += name
        }
    }
    return out
}

/** 为「复制为本地副本」生成不与现有列表冲突的唯一名称。 */
internal fun uniqueCopySkillName(existing: List<SkillConfig>, baseName: String): String {
    val taken = existing.map { it.name.trim() }.toSet()
    val cleanBase = baseName.trim().ifBlank { "未命名技能" }
    val first = "$cleanBase (副本)"
    if (first !in taken) return first
    var n = 2
    while ("$cleanBase (副本 $n)" in taken) n++
    return "$cleanBase (副本 $n)"
}
