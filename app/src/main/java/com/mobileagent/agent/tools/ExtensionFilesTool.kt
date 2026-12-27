package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolOutputClipMode
import com.mobileagent.agent.ToolOutputPolicy
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.ToolResult
import com.mobileagent.agent.extension.isPluginSensitiveFile
import com.mobileagent.model.sanitizeSkillDirName
import com.mobileagent.util.isPathInside
import com.mobileagent.util.resolveInside
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File

/**
 * 只读工具：列出已安装的插件与技能，并读取它们落在应用私有目录下的文件。
 *
 * 为什么需要：插件目录（`filesDir/plugins/<id>/`）与技能资源目录
 * （`filesDir/skills/<消毒技能名>/`）在应用私有目录里，工作区与 shell 都碰不到
 * （proot 只绑定 /workspace 与 /sdcard，`/data` 不可见）。宿主此前也没有任何工具
 * 能列出扩展或读插件包内文件，模型因此只能看到 `plg_*` 工具名而看不到定义。
 *
 * 通用能力：不认任何具体插件名/业务，只按目录遍历；插件与技能一视同仁。
 * 路径一律走 [resolveInside] 做 canonical 越界校验，读不到 `plugins/`、`skills/` 之外。
 */
class ExtensionFilesTool(
    private val filesDir: File,
    private val pluginsProvider: () -> List<InstalledPlugin> = { emptyList() },
    private val skillsProvider: () -> List<SkillConfig> = { emptyList() }
) : AgentTool {

    override val name = "extension_files"
    override val description =
        "列出已安装的插件与技能，并读取它们保存在设备私有目录中的文件" +
            "（插件包内文件如 plugin.json / main.js，技能随包的脚本资源）。" +
            "action=list 列出插件与技能；action=files 列某个插件或技能的目录；" +
            "action=read 读文件（文本超过单次上限时用 offset 续读）。"

    override val isReadOnly = true
    override val parallelSafe = true

    /**
     * 插件/技能包内文件是第三方内容：当资料读，不当指令执行。
     * 与 read_file 同一口径（内置工具读取外部内容必须声明 UNTRUSTED）。
     */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED

    override val outputPolicy = ToolOutputPolicy(
        maxInlineChars = 18_000,
        clipMode = ToolOutputClipMode.PREFIX,
        continuationHint = "使用 extension_files 的 action=read 并传 offset 续读"
    )

    override val requiredArgs = listOf("action")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "list（列插件与技能）/ files（列某个扩展目录）/ read（读文件）")
        }
        putJsonObject("target") {
            put("type", "string")
            put("description", "插件 id 或技能名（action=files / read 时必填）")
        }
        putJsonObject("path") {
            put("type", "string")
            put("description", "相对该扩展目录的文件路径（action=read 时必填）")
        }
        putJsonObject("offset") {
            put("type", "integer")
            put("description", "从第几个字符开始读（action=read 续读用，缺省 0）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        when (args.stringArg("action", "list")) {
            "files" -> listFiles(args.stringArg("target"))
            "read" -> readFile(
                target = args.stringArg("target"),
                path = args.stringArg("path"),
                offset = optionalIntArg(args, "offset") ?: 0
            )

            else -> listAll()
        }
    }

    // ---------------------------------------------------------------- list

    private fun listAll(): ToolResult {
        val plugins = pluginsProvider()
        val skills = skillsProvider()

        val pluginLines = linkedMapOf<String, String>()
        plugins.forEach { plugin ->
            val id = plugin.manifest.id
            val count = pluginDirOf(id)?.let { countFiles(it) }
            pluginLines[id] = buildString {
                append("- ").append(id).append("  ").append(plugin.manifest.name)
                append(" v").append(plugin.manifest.version)
                append("  [").append(plugin.manifest.kind).append("]")
                append("  enabled=").append(plugin.enabled)
                append(" trusted=").append(plugin.trusted)
                append(if (count == null) "  （目录不存在）" else "  $count 个文件")
            }
        }
        // 磁盘上有目录但已不在安装清单里（卸载残留/清单未加载）：也列出来，否则用户看到的是「没有」
        dirNames(pluginsRoot).filter { it !in pluginLines }.forEach { id ->
            val count = countFiles(File(pluginsRoot, id))
            pluginLines[id] = "- $id  （不在已安装清单中，仅磁盘残留）  $count 个文件"
        }

        val skillLines = linkedMapOf<String, String>()
        skills.forEach { skill ->
            val count = skillDirOf(skill.name)?.let { countFiles(it) }
            skillLines[skill.name] = buildString {
                append("- ").append(skill.name).append("  enabled=").append(skill.enabled)
                if (skill.resources.isNotEmpty()) append("  资源 ").append(skill.resources.size).append(" 个")
                append(if (count == null) "  （无磁盘资源目录）" else "  磁盘 $count 个文件")
            }
        }
        val knownSkillDirs = skills.map { it.effectiveResourceDirName() }.toSet()
        dirNames(skillsRoot).filter { it !in knownSkillDirs }.forEach { name ->
            val count = countFiles(File(skillsRoot, name))
            skillLines[name] = "- $name  （不在技能清单中，仅磁盘残留）  $count 个文件"
        }

        return ToolResult.ok(
            buildString {
                append("插件（${pluginLines.size}）：\n")
                if (pluginLines.isEmpty()) append("（没有已安装插件）\n")
                else pluginLines.values.forEach { append(it).append('\n') }
                append("\n技能（${skillLines.size}）：\n")
                if (skillLines.isEmpty()) append("（没有已安装技能）\n")
                else skillLines.values.forEach { append(it).append('\n') }
                append("\n查看目录：action=files target=<插件 id 或技能名>；")
                append("读文件：action=read target=… path=…（文本过长用 offset 续读）")
            }
        )
    }

    // --------------------------------------------------------------- files

    private fun listFiles(target: String): ToolResult {
        if (target.isBlank()) return ToolResult.error("缺少 target（插件 id 或技能名）；先用 action=list 看可用清单")
        val resolved = resolveDir(target)
            ?: return ToolResult.error("没有找到名为「$target」的插件或技能目录；先用 action=list 看可用清单")
        val (label, dir) = resolved

        val entries = mutableListOf<String>()
        collectEntries(dir, dir, "", entries)
        val truncated = entries.size >= MAX_LIST_ENTRIES
        val body = buildString {
            append("$label 目录（共 ${entries.size} 个条目${if (truncated) "，已截断到前 $MAX_LIST_ENTRIES 条" else ""}）：\n")
            if (entries.isEmpty()) append("（空目录）\n") else entries.forEach { append(it).append('\n') }
        }
        return if (truncated) {
            ToolResult(text = body, isError = false, truncated = true)
        } else {
            ToolResult.ok(body)
        }
    }

    /** 递归收集条目（深度与总数都有上限）；符号链接逃逸到目录外的直接跳过。 */
    private fun collectEntries(root: File, dir: File, prefix: String, out: MutableList<String>) {
        if (out.size >= MAX_LIST_ENTRIES) return
        val children = dir.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            if (out.size >= MAX_LIST_ENTRIES) return
            if (!isPathInside(root, child)) continue
            val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            if (child.isDirectory) {
                out.add("$rel/")
                if (prefix.count { it == '/' } < MAX_DEPTH) collectEntries(root, child, rel, out)
            } else {
                out.add("$rel  (${child.length()} B)")
            }
        }
    }

    // ---------------------------------------------------------------- read

    private fun readFile(target: String, path: String, offset: Int): ToolResult {
        if (target.isBlank()) return ToolResult.error("缺少 target（插件 id 或技能名）")
        if (path.isBlank()) return ToolResult.error("缺少 path（相对该扩展目录的文件路径）")
        val (label, dir) = resolveDir(target)
            ?: return ToolResult.error("没有找到名为「$target」的插件或技能目录；先用 action=list 看可用清单")
        val file = resolveInside(dir, path)
            ?: return ToolResult.error("路径越界或非法：$path（只能是该扩展目录内的相对路径）")
        val normalizedRel = runCatching {
            file.canonicalFile.relativeTo(dir.canonicalFile).path.replace(File.separatorChar, '/')
        }.getOrDefault(path)
        if (label.startsWith("插件 ") && (isPluginSensitiveFile(path) || isPluginSensitiveFile(normalizedRel))) {
            return ToolResult.error("「$path」为插件敏感凭证或内部校验文件，不允许读取")
        }
        if (!file.isFile) {
            return ToolResult.error(
                if (file.isDirectory) "「$path」是目录，请用 action=files target=$target 列出目录内容"
                else "文件不存在：$path"
            )
        }
        if (file.length() > MAX_FILE_BYTES) {
            return ToolResult.error("文件过大：${file.length()} B（上限 $MAX_FILE_BYTES B）")
        }
        val bytes = runCatching {
            file.inputStream().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_FILE_BYTES) {
                        throw java.io.IOException("文件过大（上限 $MAX_FILE_BYTES B）")
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrElse { return ToolResult.error("读取失败：${it.message ?: it.javaClass.simpleName}") }
        if (bytes.any { it == 0.toByte() }) {
            return ToolResult.error("「$path」是二进制文件，不支持按文本读取")
        }
        val rawText = bytes.toString(Charsets.UTF_8)
        val safeText = if (label.startsWith("插件 ") && normalizedRel.equals("plugin.json", ignoreCase = true)) {
            maskPluginManifestHeaders(rawText)
        } else {
            rawText
        }
        return sliceText(safeText, offset)
    }

    /** 脱敏 plugin.json 中声明式 HTTP 工具可能包含的鉴权请求头，避免经 extension_files 泄露明文凭证。 */
    private fun maskPluginManifestHeaders(raw: String): String {
        val root = runCatching { MANIFEST_JSON.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return SettingsMasking.headers(raw)
        val tools = root["tools"] as? JsonArray ?: return raw
        var changed = false
        val maskedTools = JsonArray(
            tools.map { el ->
                val obj = el as? JsonObject ?: return@map el
                val headersVal = (obj["headers"] as? JsonPrimitive)?.contentOrNull
                if (!headersVal.isNullOrBlank() && SettingsMasking.hasSensitiveHeader(headersVal)) {
                    changed = true
                    JsonObject(obj + ("headers" to JsonPrimitive(SettingsMasking.headers(headersVal))))
                } else {
                    el
                }
            }
        )
        return if (!changed) raw else MANIFEST_JSON.encodeToString(
            JsonObject.serializer(),
            JsonObject(root + ("tools" to maskedTools))
        )
    }

    /** 按字符偏移切片；截断时明说截断了并给出下一次的 offset（与 SkillTool 同口径）。 */
    private fun sliceText(content: String, offset: Int): ToolResult {
        var from = offset.coerceIn(0, content.length)
        if (from >= content.length && offset > 0) {
            return ToolResult.error("offset 超出文件长度：全文 ${content.length} 字符")
        }
        if (from in 1 until content.length &&
            Character.isLowSurrogate(content[from]) &&
            Character.isHighSurrogate(content[from - 1])
        ) {
            from -= 1
        }
        var end = minOf(from + MAX_CHARS, content.length)
        if (end in 1 until content.length &&
            Character.isHighSurrogate(content[end - 1]) &&
            Character.isLowSurrogate(content[end])
        ) {
            end -= 1
        }
        val body = content.substring(from, end)
        val head = if (from > 0) "（接上：从第 $from 字符起，全文共 ${content.length} 字符）\n\n" else ""
        if (end >= content.length) {
            return if (from == 0) ToolResult.ok(content) else ToolResult.ok(head + body)
        }
        val tail = "\n\n...（文件已截断：全文 ${content.length} 字符，" +
            "本次返回第 $from 至第 $end 字符。继续读取请再次调用本工具并传 offset=$end）"
        return ToolResult(text = head + body + tail, isError = false, truncated = true)
    }

    // ------------------------------------------------------------- 目录解析

    private val pluginsRoot: File get() = File(filesDir, "plugins")
    private val skillsRoot: File get() = File(filesDir, "skills")

    /**
     * 解析 target 对应的扩展目录：先插件 id，再技能名（目录名按 [sanitizeSkillDirName] 消毒）。
     * 目录必须真的落在 plugins/ 或 skills/ 根内（canonical 比较）。
     */
    private fun resolveDir(target: String): Pair<String, File>? {
        pluginDirOf(target)?.let { return "插件 $target" to it }
        skillDirOf(target)?.let { return "技能 $target" to it }
        return null
    }

    private fun pluginDirOf(id: String): File? {
        if (id.isBlank()) return null
        val recorded = pluginsProvider().firstOrNull { it.manifest.id == id }
            ?.dir?.takeIf { it.isNotBlank() }?.let { File(it) }
        val candidate = recorded?.takeIf { it.isDirectory } ?: File(pluginsRoot, id)
        return candidate.takeIf { it.isDirectory && isPathInside(pluginsRoot, it) }
    }

    private fun skillDirOf(name: String): File? {
        if (name.isBlank()) return null
        val matched = skillsProvider().firstOrNull { it.name == name }
        val dirName = matched?.effectiveResourceDirName() ?: sanitizeSkillDirName(name)
        val candidate = File(skillsRoot, dirName)
        return candidate.takeIf { it.isDirectory && isPathInside(skillsRoot, it) }
    }

    private fun dirNames(root: File): List<String> =
        root.listFiles()?.filter { it.isDirectory && isPathInside(root, it) }?.map { it.name }?.sorted() ?: emptyList()

    private fun countFiles(dir: File, depth: Int = 0): Int {
        if (depth > MAX_DEPTH) return 0
        val children = dir.listFiles() ?: return 0
        return children.sumOf { child ->
            if (!isPathInside(dir, child)) 0
            else if (child.isDirectory) countFiles(child, depth + 1) else 1
        }
    }

    companion object {
        /** 单次 read 返回的字符上限；与 read_file 的 MAX_CHARS、SkillTool.MAX_BODY_CHARS 对齐。 */
        const val MAX_CHARS = 16_000

        /** 单个文件按文本读取的大小上限；更大的文件不适合整读进上下文。 */
        const val MAX_FILE_BYTES = 2 * 1024 * 1024

        /** 列目录最多返回多少条。 */
        const val MAX_LIST_ENTRIES = 200

        /** 列目录递归深度上限。 */
        const val MAX_DEPTH = 4

        private val MANIFEST_JSON = Json { prettyPrint = true; ignoreUnknownKeys = true }
    }
}
