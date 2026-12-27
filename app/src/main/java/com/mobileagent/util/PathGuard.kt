package com.mobileagent.util

import java.io.File

/**
 * 路径越界判定（解压/安装插件等不可信输入的唯一守门函数）。
 *
 * 之前 TarExtractor 与 ExtensionRepository 各写一份，判定必须「含分隔符」比较，
 * 否则 `/tmp/plugin-evil` 会被判成在 `/tmp/plugin` 内。逻辑只有一处，改动不必两边对齐。
 */
internal fun isPathInside(root: File, target: File): Boolean {
    val rootPath = runCatching { root.canonicalPath }.getOrNull() ?: return false
    val targetPath = runCatching { target.canonicalPath }.getOrNull() ?: return false
    return targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)
}

/**
 * 把不可信条目名解析为「确保落在 [destDir] 内」的文件；越界或无法解析返回 null。
 * `../`、绝对路径、空白名都会被拒。
 */
internal fun resolveInside(destDir: File, entryName: String): File? {
    val cleaned = entryName.removePrefix("./").trimEnd('/')
    if (cleaned.isBlank()) return null
    // 绝对路径一律拒（不是「解析到 destDir 内就算了」）：调用方传进来的应是压缩包里的
    // 相对条目名，出现前导分隔符说明条目本身可疑，直接判越界。
    if (cleaned.startsWith("/") || cleaned.startsWith(File.separator)) return null
    val candidate = File(destDir, cleaned)
    val target = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
    return target.takeIf { isPathInside(destDir, it) }
}

/**
 * 把所有用户/AI 提供的路径限制在 root 目录内。
 * 越界访问一律拒绝，不允许静默修正。
 */
class PathGuard(private val root: File) {

    private val canonicalRoot: String = root.canonicalPath

    fun resolve(userPath: String): File {
        if (userPath.isBlank()) throw SecurityException("路径为空")
        if (userPath.contains('\u0000')) throw SecurityException("路径含非法字符")
        if (File(userPath).isAbsolute) throw SecurityException("不接受绝对路径: $userPath")

        val candidate = File(root, userPath)
        val canonical = File(candidate.canonicalPath)

        if (!canonical.path.startsWith(canonicalRoot + File.separator) &&
            canonical.path != canonicalRoot
        ) {
            throw SecurityException("路径越出工作区: $userPath")
        }
        return canonical
    }

    /**
     * 解析路径但**不解引用末级符号链接**（用于删除操作）。
     * 父目录仍走 [resolve] 做规范路径越界校验，叶节点只允许单段合法文件名，
     * 确保删除工作区内符号链接时只删链接本身而非目标，且悬空符号链接也能被删除。
     */
    fun resolveNoFollowLeaf(userPath: String): File {
        if (userPath.isBlank()) throw SecurityException("路径为空")
        if (userPath.contains('\u0000')) throw SecurityException("路径含非法字符")
        if (File(userPath).isAbsolute) throw SecurityException("不接受绝对路径: $userPath")
        val normalized = userPath.replace('\\', '/').trimEnd('/')
        if (normalized.isEmpty()) throw SecurityException("路径为空")
        val lastSlash = normalized.lastIndexOf('/')
        val parentRel = if (lastSlash >= 0) normalized.substring(0, lastSlash) else ""
        val leaf = if (lastSlash >= 0) normalized.substring(lastSlash + 1) else normalized
        if (leaf.isEmpty() || leaf == "." || leaf == "..") {
            throw SecurityException("非法路径叶节点: $userPath")
        }
        val parentDir = if (parentRel.isEmpty()) File(canonicalRoot) else resolve(parentRel)
        return File(parentDir, leaf)
    }

    fun relativeTo(absolute: File): String {
        val canonical = File(absolute.canonicalPath)
        return canonical.path.removePrefix(canonicalRoot).removePrefix(File.separator)
    }

    companion object {
        const val DEFAULT_USER_PATH = ""
    }
}
