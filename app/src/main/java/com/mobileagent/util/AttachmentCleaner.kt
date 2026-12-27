package com.mobileagent.util

import com.mobileagent.model.decodeAttachments
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * 聊天附件目录（`filesDir/attachments`）的孤儿文件回收。
 *
 * 背景：删会话/删消息只清数据库行，**不会删磁盘上的附件副本**（`ChatViewModel.copyAttachment`
 * 把用户选的文件原样复制进 `filesDir/attachments/<uuid>_<原名>`）。长期使用后目录里会积累
 * 不再被任何消息引用的图片/文件。
 *
 * 这里只做「安全回收」：先由 [referencedPaths] 从所有消息的 `attachmentsJson` 收集仍被引用的
 * 路径，再删除目录下其余文件。判定优先用**完整路径**比对；路径前缀在不同 ROM 上不一致时
 * 退回按文件名比对，避免误删。
 *
 * 明确不做：不碰 `filesDir` 其它目录（工作区、日志、数据库、头像、Linux）、不删目录本身。
 * 全部逻辑抽成纯函数（只吃 [File] / 字符串），便于 JVM 单测用临时目录验证。
 */
object AttachmentCleaner {

    /** 附件在 `filesDir` 下的目录名，须与 `ChatViewModel.copyAttachment` 的写入路径一致。 */
    const val DIR_NAME: String = "attachments"

    /** 最近这段时间内写入的附件一律保留：可能是已选好但尚未发送的附件。 */
    const val DEFAULT_MIN_AGE_MILLIS: Long = 10 * 60 * 1000L

    /**
     * 从若干条消息的 `attachmentsJson` 里收集仍被引用的附件路径。
     *
     * 解析失败的条目直接跳过（按 [decodeAttachments] 的既有语义返回空列表），
     * 宁可漏收也不要因为一条脏数据导致整轮回收失败。
     */
    fun referencedPaths(attachmentsJsonList: List<String?>): Set<String> =
        attachmentsJsonList
            .asSequence()
            .flatMap { decodeAttachments(it).asSequence() }
            .map { it.path.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    /** 从 [referencedPaths] 提取仍被引用的文件名（路径分隔符按 `/` 处理）。 */
    fun referencedNames(referencedPaths: Set<String>): Set<String> =
        referencedPaths
            .asSequence()
            .map { it.substringAfterLast('/') }
            .filter { it.isNotEmpty() }
            .toSet()

    /** 列出 [dir] 下所有普通文件（递归，不跟随符号链接），不含目录本身；目录不存在返回空列表。 */
    fun filesIn(dir: File?): List<File> {
        if (dir == null || !dir.isDirectory) return emptyList()
        val result = mutableListOf<File>()
        runCatching {
            Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink || Files.isSymbolicLink(d)) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink && attrs.isRegularFile) {
                        result.add(file.toFile())
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                    FileVisitResult.CONTINUE
            })
        }
        return result
    }

    /**
     * 从 [files] 里挑出不再被引用的孤儿文件。
     *
     * 命中条件放宽为「路径在白名单里 **或** 文件名在白名单里」：附件一旦被复制进目录，
     * 路径就固定了，正常情况必命中第一条；按名兜底覆盖路径前缀在不同 ROM 上不一致的情况。
     *
     * 两道保守闸门：
     * 1. [referenced] 为空直接返回空——通常意味着数据库读取失败，此时删光附件目录不可接受。
     * 2. 最近 [minAgeMillis] 内写入的文件一律保留——用户可能刚选好图片还没点发送，
     *    那些文件此刻还没有消息引用，但绝不是垃圾。
     */
    fun orphans(
        files: List<File>,
        referenced: Set<String>,
        now: Long = System.currentTimeMillis(),
        minAgeMillis: Long = DEFAULT_MIN_AGE_MILLIS
    ): List<File> {
        if (referenced.isEmpty()) return emptyList()
        val names = referencedNames(referenced)
        val cutoff = now - minAgeMillis
        return files.filter { file ->
            val isReferenced = file.absolutePath in referenced || file.name in names
            val isFresh = runCatching { file.lastModified() > cutoff }.getOrDefault(true)
            !isReferenced && !isFresh
        }
    }

    /** 统计 [files] 的总字节数，单个文件读不到按 0 处理。 */
    fun totalBytes(files: List<File>): Long =
        files.sumOf { runCatching { it.length() }.getOrDefault(0L) }

    /**
     * 删除孤儿文件，返回实际释放的字节数。
     *
     * 逐个 `runCatching`：一个删不掉不应连带其余全部失败。返回值按实际删除量累加，
     * 与界面上「已清理 X」一致（早先 `CacheCleaner` 踩过返回删前总量的虚报坑）。
     */
    fun delete(files: List<File>): Long =
        files.sumOf { file ->
            val size = runCatching { file.length() }.getOrDefault(0L)
            if (runCatching { file.delete() }.getOrDefault(false)) size else 0L
        }
}
