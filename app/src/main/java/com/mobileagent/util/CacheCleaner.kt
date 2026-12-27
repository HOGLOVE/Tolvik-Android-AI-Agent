package com.mobileagent.util

import java.io.File
import java.nio.file.Files

/**
 * 应用可清理缓存的大小统计与清理。
 *
 * 只覆盖「丢了能自动重建、且不影响用户数据」的目录：
 * - `cacheDir`：语音录音、插件安装临时包、WebView 磁盘缓存等
 * - `externalCacheDir`：外部存储上的应用缓存兜底
 * - `codeCacheDir/plugins`：动态插件的 ART 优化产物（vdex/oat，下次加载时重建）
 *
 * 明确**不**覆盖：`filesDir/logs`（应用错误日志，只由日志页的「清空」与保留期/总量预算管理，
 * 见 [LogPaths.prune]）、`filesDir` 的其余内容（数据库、设置、插件、工作区、头像、聊天附件都在里面）、
 * `filesDir/linux/rootfs`（Linux 环境，有自己的重建入口）、
 * `codeCacheDir` 其余部分（含 WebView 着色器等，删除时机不受控）。
 *
 * 全部逻辑抽成纯函数（只吃 [File]），便于在 JVM 单测里用临时目录验证。
 */
object CacheCleaner {

    /** 动态插件优化产物目录名，须与 PluginLoader 里 DexClassLoader 的 optimizedDirectory 一致。 */
    const val PLUGIN_CACHE_SUBDIR: String = "plugins"

    /**
     * 可清理的缓存目录列表；目录可能不存在（外部存储卸载等），返回项均允许为 null。
     *
     * 只返回 [cacheDir] / [externalCacheDir] / [codeCacheDir] 的 `plugins` 子目录这三项，
     * 不含 `filesDir/logs`：错误日志不由「清理缓存」管理。
     */
    fun roots(
        cacheDir: File?,
        externalCacheDir: File?,
        codeCacheDir: File?
    ): List<File> = listOfNotNull(
        cacheDir,
        externalCacheDir,
        codeCacheDir?.let { File(it, PLUGIN_CACHE_SUBDIR) }
    )

    /**
     * 统计 [roots] 下所有普通文件的总字节数。
     *
     * 只在 [File.length] 已有基础上累加，不做任何 IO 副作用；目录/符号链接不计。
     * 单个文件读不到长度时按 0 处理（concurrent delete 场景，不应让整体统计失败）。
     */
    fun totalBytes(roots: List<File>): Long =
        roots.sumOf { root -> countBytesNoFollow(root) }

    /**
     * 删除 [roots] 的**直接子项**（保留根目录本身），返回实际释放的字节数。
     *
     * 逐个子目录/文件单独 `runCatching`：一个删不掉（例如被进程占用）不能连带其余全部失败。
     * 不跟随符号链接（防止缓存目录中意外出现的软链误删外部文件）。
     */
    fun clear(roots: List<File>): Long {
        val before = totalBytes(roots)
        roots.forEach { root ->
            root.listFiles()?.forEach { child -> runCatching { deleteTreeNoFollow(child) } }
        }
        return (before - totalBytes(roots)).coerceAtLeast(0L)
    }

    private fun isSymlink(file: File): Boolean = runCatching {
        if (Files.isSymbolicLink(file.toPath())) return@runCatching true
        val parent = file.parentFile ?: return@runCatching false
        val canonicalInParent = File(parent.canonicalFile, file.name)
        canonicalInParent.canonicalPath != canonicalInParent.absolutePath
    }.getOrDefault(true)

    private fun countBytesNoFollow(file: File): Long {
        if (!file.exists() || isSymlink(file)) return 0L
        if (file.isFile) return runCatching { file.length() }.getOrDefault(0L)
        if (!file.isDirectory) return 0L
        return file.listFiles()?.sumOf { countBytesNoFollow(it) } ?: 0L
    }

    private fun deleteTreeNoFollow(file: File) {
        if (isSymlink(file)) {
            file.delete()
            return
        }
        if (file.isDirectory) {
            file.listFiles()?.forEach { child -> runCatching { deleteTreeNoFollow(child) } }
        }
        file.delete()
    }
}
