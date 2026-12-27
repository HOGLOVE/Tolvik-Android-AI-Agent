package com.mobileagent.util

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * 递归删除 [target]，**不跟随符号链接**（1.23.14）。
 *
 * 遇到符号链接只删链接本身，不会下降进它指向的目录。`File.deleteRecursively()` 用 `isDirectory`
 * 判断是否下降，而 `isDirectory` 对「指向目录的符号链接」返回 true——目录树里只要嵌着一条指向外部的链接
 * （比如在 Linux 容器里 `ln -s /sdcard/Download ~/dl`），删整棵树就会把链接指向的真实文件一并删掉。
 *
 * 语义与 `deleteRecursively` 对齐：目标不存在视为已删除（返回 true）；中途失败返回 false，
 * 此时可能已发生部分删除。
 */
fun deleteTreeNoFollow(target: File): Boolean {
    val start = target.toPath()
    if (!Files.exists(start, LinkOption.NOFOLLOW_LINKS)) return true
    return try {
        // 不传 FOLLOW_LINKS：符号链接（含指向目录的）按普通条目走 visitFile，只删链接本身
        Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
        true
    } catch (e: Exception) {
        false
    }
}
