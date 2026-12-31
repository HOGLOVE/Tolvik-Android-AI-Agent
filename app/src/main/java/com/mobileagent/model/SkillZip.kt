package com.mobileagent.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/**
 * 技能包 zip 的读取上限。
 *
 * 与 [com.mobileagent.agent.extension.ExtensionRepository] 的插件包上限同一量级，
 * 但更保守：技能包就是一份 SKILL.md 加几个脚本，正常几百 KB；给到 8MB 只是防呆，
 * 不为了让用户往里塞数据。
 */
const val MAX_SKILL_ZIP_BYTES = 8 * 1024 * 1024

/** 技能包 zip 的条目数上限（防「几百万个空条目」吃光解析时间）。 */
const val MAX_SKILL_ZIP_ENTRIES = 200

/** zip 条目名的安全校验：拒绝绝对路径与 `..` 段，防止解到包外。 */
internal fun isSafeZipEntryName(name: String): Boolean {
    if (name.isEmpty()) return false
    if (name.any { it < ' ' || it == '\u007F' }) return false
    if (name.startsWith("/") || name.startsWith("\\")) return false
    if (name.length >= 2 && name[1] == ':') return false // Windows 盘符
    val parts = name.split('/', '\\')
    return parts.none { it == ".." }
}

/**
 * 把 zip 字节读成「包内相对路径 → 内容字节」。
 *
 * 这是纯函数（不碰文件系统），便于 JVM 单测覆盖安全边界：路径逃逸、条目过多、总量超限。
 * 目录条目直接跳过（技能包不需要保留空目录），`__MACOSX/` 之类的 mac 打包垃圾由
 * [parseSkillPackage] 的资源过滤再挡一次。
 *
 * 为什么不用 `ZipFile`：它需要真实文件；这里输入是内存里的字节，
 * 而 [ZipInputStream] 只能顺序读——技能包很小，顺序读没有性能问题。
 *
 * @return 失败返回 null（格式非法 / 超过条目或字节上限 / 路径逃逸）
 */
fun readSkillZip(bytes: ByteArray): Map<String, ByteArray>? {
    if (bytes.isEmpty()) return null
    val out = LinkedHashMap<String, ByteArray>()
    var total = 0L
    var count = 0
    val parsed = runCatching {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                count++
                if (count > MAX_SKILL_ZIP_ENTRIES) return null
                // 必须先拿**原始条目名**做安全校验，再做任何规范化：
                // 若先 trimStart('.','/') 再校验，`../../evil.sh` 会被削成 `evil.sh` 而"洗白"通过，
                // `/etc/passwd` 同理——这正是 zip slip 的经典入口。
                val raw = entry.name
                if (entry.isDirectory) {
                    val skipped = skipEntryBounded(zip, MAX_SKILL_ZIP_BYTES - total) ?: return null
                    total += skipped
                    if (total > MAX_SKILL_ZIP_BYTES) return null
                } else {
                    val name = raw.replace('\\', '/')
                    if (name.isNotEmpty()) {
                        if (!isSafeZipEntryName(name)) return null
                        val content = readEntryBounded(zip, MAX_SKILL_ZIP_BYTES - total) ?: return null
                        total += content.size
                        if (total > MAX_SKILL_ZIP_BYTES) return null
                        out[name] = content
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        out
    }.getOrNull() ?: return null
    // 一个条目都没读出来 = 不是 zip（ZipInputStream 对垃圾字节不抛异常，只是 nextEntry 直接返回 null），
    // 不能把空 map 当成"合法的空包"交给上层。
    return parsed.takeIf { it.isNotEmpty() }
}

/**
 * 读单个条目，最多 [limit] 字节；超限返回 null（调用方视为整个包不合法）。
 * 必须带上限：zip 的 size 字段可伪造（声明 1KB 实际解出 10GB）。
 */
private fun readEntryBounded(zip: ZipInputStream, limit: Long): ByteArray? {
    if (limit <= 0) return null
    val buffer = ByteArrayOutputStream()
    val chunk = ByteArray(8 * 1024)
    while (true) {
        val read = zip.read(chunk)
        if (read <= 0) break
        buffer.write(chunk, 0, read)
        if (buffer.size() > limit) return null
    }
    return buffer.toByteArray()
}

/** 跳过目录条目并按上限计费，防止目录条目藏匿超大压缩炸弹绕过总字节限制。 */
private fun skipEntryBounded(zip: ZipInputStream, limit: Long): Long? {
    if (limit < 0) return null
    val chunk = ByteArray(8 * 1024)
    var skipped = 0L
    while (true) {
        val read = zip.read(chunk)
        if (read <= 0) break
        skipped += read
        if (skipped > limit) return null
    }
    return skipped
}

/**
 * 把一个技能的资源落盘到应用私有目录，返回「包内路径 → 设备绝对路径」。
 *
 * 为什么必须落盘：技能正文里的 `sh tools/skills/<name>/xxx.sh` 是**仓库**里的相对路径，
 * 而设备上的工作区是另一个目录、SAF 工作区甚至没有真实路径。脚本若只存在技能 JSON 里，
 * 模型没法执行它。落到 `filesDir/skills/<技能名>/` 后，正文可以指向一个真实存在的路径。
 *
 * 技能名会被用作目录名，必须消毒：技能名来自 SKILL.md 的 frontmatter，属于不可信输入，
 * `../` 会写到私有目录之外。这里只保留字母数字与 `-_.`，其余替换为 `_`，并把
 * `.` / `..` 这两种危险名换成固定值。
 */
fun sanitizeSkillDirName(name: String): String {
    val cleaned = name.trim().map { ch ->
        if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') ch else '_'
    }.joinToString("")
    val trimmed = cleaned.trim('.', ' ')
    return trimmed.ifBlank { "skill" }
}
