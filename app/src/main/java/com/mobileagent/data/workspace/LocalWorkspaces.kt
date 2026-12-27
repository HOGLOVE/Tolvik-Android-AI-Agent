package com.mobileagent.data.workspace

import com.mobileagent.util.deleteTreeNoFollow
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

/**
 * 本地（App 私有目录）工作区的纯逻辑：名称校验、id/目录名生成与
 * 「目录必须位于私有工作区根内」的安全约束。不依赖 Android，可直接单测。
 */

/** 工作区显示名的长度上限（字符数）。 */
const val LOCAL_WORKSPACE_NAME_MAX_LENGTH = 40

/**
 * 校验用户输入的工作区名称并返回去首尾空格后的结果：
 * 非空、不超长、不含 `..`（含单独 `.`）、不含 `/` 与 `\`、不是绝对路径写法、
 * 不含控制字符、且不与 [existingNames] 中的名称重复（不区分大小写）。
 */
fun validateLocalWorkspaceName(raw: String, existingNames: Collection<String>): Result<String> {
    val name = raw.trim()
    if (name.isEmpty()) {
        return Result.failure(IllegalArgumentException("名称不能为空"))
    }
    if (name.length > LOCAL_WORKSPACE_NAME_MAX_LENGTH) {
        return Result.failure(IllegalArgumentException("名称不能超过 $LOCAL_WORKSPACE_NAME_MAX_LENGTH 个字符"))
    }
    if (name == "." || name.contains("..")) {
        return Result.failure(IllegalArgumentException("名称不能包含 .."))
    }
    if (name.contains('/') || name.contains('\\')) {
        return Result.failure(IllegalArgumentException("名称不能包含 / 或 \\"))
    }
    if (isAbsolutePathLike(name)) {
        return Result.failure(IllegalArgumentException("名称不能是绝对路径"))
    }
    if (name.any { it.code < 0x20 || it.code == 0x7F }) {
        return Result.failure(IllegalArgumentException("名称不能包含控制字符"))
    }
    if (existingNames.any { it.trim().equals(name, ignoreCase = true) }) {
        return Result.failure(IllegalArgumentException("名称已存在: $name"))
    }
    return Result.success(name)
}

/** 形如 `/x`、`\x`、`C:x` 等绝对路径写法；分隔符校验与之互为兜底。 */
private fun isAbsolutePathLike(name: String): Boolean =
    name.startsWith('/') || name.startsWith('\\') ||
        (name.length >= 2 && name[1] == ':' && name[0].isLetter())

/** 生成稳定的本地工作区 id（随机，不依赖列表顺序；[random] 仅供测试注入）。 */
fun generateLocalWorkspaceId(random: UUID = UUID.randomUUID()): String =
    "w" + random.toString().replace("-", "").take(10)

/** 本地工作区目录名前缀：孤儿目录回收只认这个前缀，避免误删 workspaces/ 下的其它内容。 */
const val LOCAL_WORKSPACE_DIR_PREFIX = "ws_"

/** 由 id 推导目录名；目录名不随显示名变化，保证引用稳定。 */
fun localWorkspaceDirName(id: String): String = "$LOCAL_WORKSPACE_DIR_PREFIX$id"

/** 在 [taken] 中查重后给出可用目录名（已占用时追加 -2/-3…）。 */
fun uniqueLocalDirName(base: String, taken: Collection<String>): String {
    if (base !in taken) return base
    var n = 2
    while ("$base-$n" in taken) n++
    return "$base-$n"
}

/**
 * 把目录名解析为 [root] 下的 File，并校验 canonical 结果的父目录就是 [root]
 * （拒绝 `..` 逃逸与符号链接；参照 ExtensionRepository.pluginDirUnder 的写法）。
 * 目录不存在时同样做检查，返回可用于创建/删除的 canonical File。
 */
fun localDirUnder(root: File, dirName: String): File {
    require(dirName.isNotBlank()) { "目录名不能为空" }
    val dir = File(root, dirName)
    val parentPath = runCatching { dir.canonicalFile.parentFile?.canonicalPath }.getOrNull()
    require(parentPath != null && parentPath == root.canonicalPath) { "非法目录名: $dirName" }
    return dir.canonicalFile
}

/** 删除 [root] 内的一个子目录（严格校验后不跟随符号链接地递归删除）；目录不存在视为已删除。 */
fun deleteLocalDirUnder(root: File, dirName: String): Result<Unit> = runCatching {
    val dir = localDirUnder(root, dirName)
    if (dir.exists() && !deleteTreeNoFollow(dir)) {
        error("删除目录失败: $dirName")
    }
}

/**
 * 列出 [root] 下的孤儿目录名：以 [LOCAL_WORKSPACE_DIR_PREFIX] 开头、且不在 [registeredDirNames]
 * （已注册本地工作区的 dirName 集合）里的目录。
 *
 * 只看真实目录（符号链接不算，避免把指向外部的链接当成可删目录）；[root] 不存在或读不了返回空。
 */
fun orphanLocalDirNames(root: File, registeredDirNames: Collection<String>): List<String> {
    val entries = root.listFiles() ?: return emptyList()
    return entries.asSequence()
        .filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
        .map { it.name }
        .filter { it.startsWith(LOCAL_WORKSPACE_DIR_PREFIX) && it !in registeredDirNames }
        .sorted()
        .toList()
}

/** 校验孤儿目录名可清理：非空、带 ws_ 前缀、不含路径分隔符、且不在 [registeredDirNames] 里。 */
fun validateOrphanLocalDirName(dirName: String, registeredDirNames: Collection<String>): Result<String> =
    runCatching {
        require(dirName.isNotBlank()) { "目录名不能为空" }
        require(dirName.startsWith(LOCAL_WORKSPACE_DIR_PREFIX)) { "不是本地工作区目录: $dirName" }
        require(!dirName.contains('/') && !dirName.contains('\\')) { "非法目录名: $dirName" }
        require(dirName !in registeredDirNames) { "该目录属于已注册工作区，请用 local_delete: $dirName" }
        dirName
    }
