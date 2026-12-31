package com.mobileagent.agent.tools

import com.mobileagent.agent.currentForRun

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.stringArg
import com.mobileagent.agent.extension.ExtensionRepository
import com.mobileagent.agent.extension.allocateUniqueSkillDirName
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.data.workspace.WorkspaceReadLimit
import com.mobileagent.model.Attachment
import com.mobileagent.model.MAX_SKILL_RESOURCES
import com.mobileagent.model.MAX_SKILL_RESOURCE_BYTES
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillOrigin
import com.mobileagent.model.SkillResource
import com.mobileagent.model.isSkillResource
import com.mobileagent.model.parseSkillMarkdown
import com.mobileagent.model.parseSkillPaths
import com.mobileagent.model.parseSkillPackage
import com.mobileagent.model.readSkillZip
import com.mobileagent.model.sanitizeSkillDirName
import com.mobileagent.model.MAX_SKILL_ZIP_BYTES
import com.mobileagent.model.MAX_SKILL_ZIP_ENTRIES
import com.mobileagent.util.ZipWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream
import com.mobileagent.model.ToolResult

/** 把工作区目录打成 zip（导出，或做成插件包再安装）。 */
class ZipDirTool(private val provider: WorkspaceProvider) : AgentTool {

    override val name = "zip_dir"
    override val description = "把工作区内的某个目录打包成 zip 文件（默认输出到同名的 <目录>.zip）"
    override val requiredArgs = listOf("path")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") { put("type", "string"); put("description", "要打包的工作区目录（相对路径）") }
        putJsonObject("output") { put("type", "string"); put("description", "输出 zip 路径（留空=与目录同名）") }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val dir = args.stringArg("path").trim().trim('/')
        if (dir.isBlank()) return@withContext ToolResult.error("zip_dir 需要 path")
        val workspace = provider.currentForRun()

        val entries = collectZipEntries(workspace, dir)
            ?: return@withContext ToolResult.error("目录内容超过打包上限（$MAX_FILES 个文件 / ${MAX_BYTES / 1024 / 1024} MB）")
        if (entries.isEmpty()) return@withContext ToolResult.error("目录为空或不存在：$dir")

        val out = args.stringArg("output").trim().trim('/').ifBlank { "$dir.zip" }
        val bytes = ZipWriter.build(entries)
        workspace.writeBytes(out, bytes).fold(
            onSuccess = { ToolResult.ok("已打包 ${entries.size} 个文件到 $out（${bytes.size / 1024} KB）") },
            onFailure = { ToolResult.error("写入失败：${it.message}") }
        )
    }
}

/**
 * 递归读取目录下所有文件，条目名相对 [root]。文件数/深度/字节总量都有上限；
 * 超出上限时返回 null（调用方报错，而不是把超大文件整个读进内存或产出不完整的包）。
 */
internal fun collectZipEntries(workspace: Workspace, root: String): List<Pair<String, ByteArray>>? {
    val out = mutableListOf<Pair<String, ByteArray>>()
    var totalBytes = 0L
    var overflow = false

    fun walk(dir: String, depth: Int) {
        if (overflow || depth > MAX_DEPTH || out.size >= MAX_FILES) return
        val entries = workspace.list(dir).getOrNull() ?: return
        entries.forEach { entry ->
            if (overflow || out.size >= MAX_FILES) return@forEach
            if (entry.isDirectory) {
                walk(entry.path, depth + 1)
                return@forEach
            }
            // 先按声明的大小预判：单个超大文件也会把内存打爆，不能等 readBytes 之后再算
            val remaining = MAX_BYTES - totalBytes
            if (remaining <= 0L || entry.size > remaining) {
                overflow = true
                return@forEach
            }
            val cappedRes = workspace.readBytesCapped(entry.path, remaining)
            if (cappedRes.isFailure) {
                val msg = cappedRes.exceptionOrNull()?.message.orEmpty()
                if (msg.contains("上限") || msg.contains("超过") || msg.contains("大")) {
                    overflow = true
                }
                return@forEach
            }
            val bytes = cappedRes.getOrNull() ?: return@forEach
            totalBytes += bytes.size
            if (totalBytes > MAX_BYTES) {
                overflow = true
                return@forEach
            }
            out += entry.path.removePrefix("$root/") to bytes
        }
    }
    walk(root, 0)
    return out.takeIf { !overflow }
}

/** 解压安全条目规范化：拒绝绝对路径、反斜杠穿越、空段与 `..`。 */
internal fun sanitizeZipEntryPath(rawName: String): String? {
    if (rawName.any { it < ' ' || it == '\u007F' }) return null
    val normalized = rawName.replace('\\', '/').trimStart()
    if (normalized.isEmpty() || normalized.startsWith("/") || normalized.contains(':')) return null
    val parts = normalized.split('/')
    val clean = mutableListOf<String>()
    for (part in parts) {
        if (part.isEmpty() || part == ".") continue
        if (part == "..") return null
        clean += part
    }
    if (clean.isEmpty()) return null
    return clean.joinToString("/")
}

/** 从 zip 字节流安全解包（带条目数与累计字节上限，防 zip-slip / zip-bomb）。 */
internal fun readSafeZipEntries(
    zipBytes: ByteArray,
    maxFiles: Int = MAX_FILES,
    maxTotalBytes: Long = MAX_BYTES,
    include: (String) -> Boolean = { true }
): Result<List<Pair<String, ByteArray>>> {
    val out = mutableListOf<Pair<String, ByteArray>>()
    var total = 0L
    var entryCount = 0
    val maxEntries = (maxFiles.toLong() * 10L).coerceIn(maxFiles.toLong(), 10_000L).toInt()
    val buf = ByteArray(8 * 1024)
    return runCatching {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (++entryCount > maxEntries) {
                    throw IllegalArgumentException("压缩包总条目数超过上限（$maxEntries）")
                }
                if (entry.isDirectory) {
                    while (true) {
                        val read = zis.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > maxTotalBytes) {
                            throw IllegalArgumentException("解压总大小超过上限（${maxTotalBytes / 1024 / 1024} MB）")
                        }
                    }
                    zis.closeEntry()
                    continue
                }
                val safeRel = sanitizeZipEntryPath(entry.name)
                    ?: throw IllegalArgumentException("检测到非法压缩条目路径：${entry.name}")
                if (!include(safeRel)) {
                    while (true) {
                        val read = zis.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > maxTotalBytes) {
                            throw IllegalArgumentException("解压总大小超过上限（${maxTotalBytes / 1024 / 1024} MB）")
                        }
                    }
                    zis.closeEntry()
                    continue
                }
                if (out.size >= maxFiles) {
                    throw IllegalArgumentException("压缩包文件数超过上限（$maxFiles）")
                }
                val bos = ByteArrayOutputStream()
                while (true) {
                    val read = zis.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > maxTotalBytes) {
                        throw IllegalArgumentException("解压总大小超过上限（${maxTotalBytes / 1024 / 1024} MB）")
                    }
                    bos.write(buf, 0, read)
                }
                out += safeRel to bos.toByteArray()
                zis.closeEntry()
            }
        }
        if (out.isEmpty()) {
            throw IllegalArgumentException("压缩包为空或不是有效的 zip 文件")
        }
        out
    }
}

/** 把工作区内的 zip 文件安全解压到指定目录（补齐 zip_dir 对称能力）。 */
class UnzipTool(private val provider: WorkspaceProvider) : AgentTool {

    override val name = "unzip"
    override val description = "把工作区内的 zip 文件安全解压到目标目录（自动拦截路径穿越并限制条目数与总大小）"
    override val requiredArgs = listOf("path")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") { put("type", "string"); put("description", "工作区内的 zip 文件路径") }
        putJsonObject("output") { put("type", "string"); put("description", "解压目标目录（留空=同名去掉 .zip 后缀）") }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val zipPath = args.stringArg("path").trim().trim('/')
        if (zipPath.isBlank()) return@withContext ToolResult.error("unzip 需要 path")
        val rawOut = args.stringArg("output").trim().trim('/')
            .ifBlank { zipPath.removeSuffix(".zip").ifBlank { "${zipPath}_unzipped" } }
        val safeOut = sanitizeZipEntryPath(rawOut)
            ?: return@withContext ToolResult.error("非法解压目标目录：$rawOut")

        val workspace = provider.currentForRun()
        val zipReadLimit = WorkspaceReadLimit.MAX_BINARY_BYTES
        workspace.localPath(zipPath)?.let { lp ->
            val f = File(lp)
            if (f.isFile && f.length() > zipReadLimit) {
                return@withContext ToolResult.error("zip 文件超过读取上限（${zipReadLimit / 1024 / 1024} MB）")
            }
        }
        val zipBytes = workspace.readBytesCapped(zipPath, zipReadLimit).getOrElse {
            return@withContext ToolResult.error("读取 zip 失败：${it.message}")
        }
        val entries = readSafeZipEntries(zipBytes).getOrElse {
            return@withContext ToolResult.error(it.message ?: "解压失败")
        }
        var written = 0
        for ((rel, bytes) in entries) {
            val target = "$safeOut/$rel"
            workspace.writeBytes(target, bytes).getOrElse {
                return@withContext ToolResult.error("写入 $target 失败：${it.message}")
            }
            written++
        }
        ToolResult.ok("已解压 $written 个文件到 $safeOut")
    }
}

/**
 * 把工作区内的视频、图片或文件作为附件直接发送到当前聊天会话中展示/播放。
 * 仅在应用内展示，不离开沙箱，因此无需逐次确认弹窗；内部工作区零拷贝，SAF 工作区流式复制。
 */
class AttachFileTool internal constructor(
    private val workspaceResolver: suspend () -> Workspace,
    private val attachmentsDir: File?,
    private val maxBytes: Long = WorkspaceReadLimit.MAX_STREAM_COPY_BYTES
) : AgentTool {

    constructor(
        provider: WorkspaceProvider,
        attachmentsDir: File?
    ) : this(
        workspaceResolver = { provider.currentForRun() },
        attachmentsDir = attachmentsDir
    )

    override val name = "attach_file"
    override val description =
        "把工作区内的视频、图片或文件直接作为附件发到当前聊天会话中内联展示或播放（例如把生成的 MP4 视频直接发进会话页观看，" +
            "支持最大 ${WorkspaceReadLimit.MAX_STREAM_COPY_BYTES / 1024 / 1024}MB，仅在应用内展示）。如需导出给其他应用请用 share_file。"
    override val requiredArgs = listOf("path")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") { put("type", "string"); put("description", "工作区内的相对文件路径，例如 demo.mp4 或 images/out.png") }
        putJsonObject("mime") { put("type", "string"); put("description", "可选 MIME 类型（默认按文件扩展名自动识别）") }
        putJsonObject("name") { put("type", "string"); put("description", "可选展示文件名（默认使用原文件名）") }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val rawPath = args.stringArg("path").trim().trim('/')
        val safePath = sanitizeZipEntryPath(rawPath)
            ?: return@withContext ToolResult.error("非法文件路径：$rawPath")

        val workspace = workspaceResolver()
        val resolved = resolveChatMediaAttachmentFile(
            workspace = workspace,
            relativePath = safePath,
            attachmentsDir = attachmentsDir,
            maxBytes = maxBytes
        ).getOrElse {
            return@withContext ToolResult.error("准备会话附件失败：${it.message}")
        }

        val defaultName = safePath.substringAfterLast('/')
        val displayName = args.stringArg("name").trim().ifBlank { defaultName }
        val mime = args.stringArg("mime").trim().ifBlank { inferAttachmentMime(defaultName) }
        val kind = when {
            mime.startsWith("video/") -> Attachment.KIND_VIDEO
            mime.startsWith("image/") -> Attachment.KIND_IMAGE
            mime.startsWith("text/") || mime == "application/json" -> Attachment.KIND_TEXT
            else -> Attachment.KIND_OTHER
        }
        val attachment = Attachment(
            path = resolved.path,
            name = displayName,
            mime = mime,
            kind = kind
        )
        ToolResult.ok(
            text = "已将文件附到当前会话：$safePath（${formatAttachmentSize(resolved.sizeBytes)}，$mime）",
            attachments = listOf(attachment)
        )
    }
}

/**
 * 通过系统分享面板向外分享工作区文件（统一流式复制至 cacheDir/shared/ 再经 FileProvider 授权，
 * 兼容内置、本地与 SAF 三类工作区，不暴露真实目录，无需改动 file_paths.xml）。
 */
class ShareFileTool(
    private val provider: WorkspaceProvider,
    private val context: Context,
    private val strings: PreviewStrings = DefaultPreviewStrings
) : AgentTool {

    override val name = "share_file"
    override val description =
        "调用系统分享面板将工作区内的单个文件导出/分享给其他应用（支持最大 ${MAX_SHARE_BYTES / 1024 / 1024}MB，需逐次确认）。" +
            "如仅需在当前聊天页内直接观看视频或查看图片，请改用 attach_file。"
    override val requiredArgs = listOf("path")
    override val confirmPerCall: Boolean = true

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") { put("type", "string"); put("description", "工作区内的相对文件路径") }
        putJsonObject("title") { put("type", "string"); put("description", "可选分享面板标题") }
    }

    override suspend fun needsConfirmation(args: JsonObject): Boolean = true

    override suspend fun preview(args: JsonObject): String? {
        val path = args.stringArg("path").trim().trim('/')
        return if (path.isEmpty()) null else strings.shareFileConfirm(path)
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val rawPath = args.stringArg("path").trim().trim('/')
        val safePath = sanitizeZipEntryPath(rawPath)
            ?: return@withContext ToolResult.error("非法文件路径：$rawPath")

        val workspace = provider.currentForRun()
        val sharedRoot = File(context.cacheDir, "shared")
        val prepared = prepareSharedFile(workspace, safePath, sharedRoot, MAX_SHARE_BYTES).getOrElse {
            return@withContext ToolResult.error("准备分享文件失败：${it.message}")
        }
        val shareDir = prepared.file.parentFile
        val fileName = prepared.file.name
        val mime = inferAttachmentMime(fileName, fallback = "*/*")
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", prepared.file)
        }.getOrElse {
            runCatching { shareDir?.deleteRecursively() }
            return@withContext ToolResult.error("生成 FileProvider URI 失败：${it.message}")
        }

        val title = args.stringArg("title").trim().ifBlank { fileName }
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, title).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        withContext(Dispatchers.Main) {
            runCatching {
                context.startActivity(chooser)
            }.fold(
                onSuccess = { ToolResult.ok("已打开系统分享面板：$safePath（${formatAttachmentSize(prepared.sizeBytes)}）") },
                onFailure = { ToolResult.error("无法拉起分享面板：${it.message}") }
            )
        }
    }
}

internal data class PreparedSharedFile(
    val file: File,
    val sizeBytes: Long
)

/**
 * 将工作区文件流式拷贝到 `cacheDir/shared/<uuid>/` 用于 FileProvider 分享，
 * 并顺手清理 1 小时以前的旧缓存，避免大视频反复分享堆积缓存。
 */
internal fun prepareSharedFile(
    workspace: Workspace,
    safePath: String,
    sharedRoot: File,
    maxBytes: Long = MAX_SHARE_BYTES
): Result<PreparedSharedFile> {
    val expireBefore = System.currentTimeMillis() - 60L * 60L * 1000L
    sharedRoot.listFiles()?.forEach { child ->
        if (child.lastModified() < expireBefore) runCatching { child.deleteRecursively() }
    }
    val shareDir = File(sharedRoot, UUID.randomUUID().toString()).apply { mkdirs() }
    val fileName = safePath.substringAfterLast('/')
    val tempFile = File(shareDir, fileName)
    return workspace.copyTo(safePath, tempFile, maxBytes).map { copiedBytes ->
        PreparedSharedFile(tempFile, copiedBytes)
    }.onFailure {
        runCatching { shareDir.deleteRecursively() }
    }
}

internal fun inferAttachmentMime(
    fileName: String,
    fallback: String = "application/octet-stream"
): String {
    val ext = fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase(java.util.Locale.ROOT)
    if (ext.isEmpty()) return fallback
    val builtIn = when (ext) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "avi" -> "video/x-msvideo"
        "3gp" -> "video/3gpp"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "svg" -> "image/svg+xml"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "m4a" -> "audio/mp4"
        "pdf" -> "application/pdf"
        "txt", "log", "csv", "md" -> "text/plain"
        "json" -> "application/json"
        "zip" -> "application/zip"
        else -> null
    }
    if (builtIn != null) return builtIn
    return runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }.getOrNull() ?: fallback
}

internal fun formatAttachmentSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "${bytes / 1024L} KB"
    else -> "$bytes B"
}

/** 工作区目录打包/安装工具共用的上限。 */
private const val MAX_FILES = 500
private const val MAX_BYTES = 32L * 1024 * 1024
internal const val MAX_SHARE_BYTES = WorkspaceReadLimit.MAX_STREAM_COPY_BYTES
private const val MAX_DEPTH = 12

/**
 * 把工作区里的插件装进应用：`path` 指向含 plugin.json 的目录，或一个 .zip 插件包。
 * 声明式插件装完即生效；JS/动态插件仍需用户在 扩展 → 插件 里确认信任（安全边界，不自动信任）。
 */
class InstallPluginTool(
    private val provider: WorkspaceProvider,
    private val repository: ExtensionRepository,
    private val context: Context
) : AgentTool {

    override val name = "install_plugin"
    override val description =
        "把工作区里的插件安装进应用：path 指向一个含 plugin.json 的目录，或一个 .zip 插件包。" +
            "声明式插件装完即可用；JS/动态插件装完后需要用户在 扩展 → 插件 里点「信任」才会加载其代码。"
    override val requiredArgs = listOf("path")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "工作区内的插件目录或 .zip 路径（相对路径）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path").trim().trim('/')
        if (path.isBlank()) return@withContext ToolResult.error("install_plugin 需要 path")

        val workspace = provider.currentForRun()
        val temp = File.createTempFile("plugin-install-", ".zip", context.cacheDir)
        try {
            val isDir = workspace.list(path).isSuccess
            if (isDir) {
                val entries = collectZipEntries(workspace, path)
                    ?: return@withContext ToolResult.error(
                        "目录内容超过插件包上限（$MAX_FILES 个文件 / ${MAX_BYTES / 1024 / 1024} MB）"
                    )
                if (entries.isEmpty()) return@withContext ToolResult.error("目录为空：$path")
                temp.writeBytes(ZipWriter.build(entries))
            } else {
                workspace.copyTo(path, temp, MAX_BYTES).getOrElse {
                    return@withContext ToolResult.error("读取失败：${it.message}")
                }
            }

            repository.installPlugin(Uri.fromFile(temp)).fold(
                onSuccess = { name ->
                    ToolResult.ok(
                        "已安装插件「$name」。声明式插件可立即使用；若是 JS/动态插件，" +
                            "请在 扩展 → 插件 里点「信任」后才会加载。"
                    )
                },
                onFailure = { ToolResult.error("安装失败：${it.message ?: it::class.simpleName}") }
            )
        } finally {
            temp.delete()
        }
    }

}

/**
 * 从工作区导入技能（SKILL.md）。技能存全局 DataStore，导入后所有工作区、所有对话都可用，
 * 与 install_plugin 一样无需用户在设置页手动选文件。
 *
 * 支持三种 `path`：
 * 1. 单个 `.md`：只导正文，退化情形；
 * 2. 目录：目录及其子目录里找 SKILL.md，同目录下的脚本/配置一并导入；
 * 3. `.zip` 技能包：包内找 SKILL.md（根目录优先，否则取层级最浅的），同目录资源一并导入。
 *
 * 资源为什么要落盘：正文里通常写着 `sh tools/skills/<name>/xxx.sh`，那是**仓库**里的相对路径；
 * 设备上的工作区是另一个目录，SAF 工作区甚至没有真实路径，脚本若只存在技能 JSON 里，
 * 模型照着跑只会拿到 No such file。落盘到 `filesDir/skills/<技能名>/` 后，导入时
 * 在正文尾部补一段「本技能的资源已落盘到以下路径」，把可执行路径真正给到模型。
 */
class InstallSkillTool(
    private val provider: WorkspaceProvider,
    private val repository: ExtensionRepository,
    private val context: Context
) : AgentTool {

    override val name = "install_skill"
    override val description =
        "把工作区里的技能安装进应用：path 指向一个 SKILL.md 文件、一个技能目录，或一个 .zip 技能包。" +
            "技能包里的 .sh/.py 等脚本会随技能落到设备私有目录，正文会自动补上可执行路径。" +
            "技能是全局的，导入后所有工作区和对话都能用；重复导入同名技能会覆盖旧版本。"
    override val requiredArgs = listOf("path")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "工作区内的 SKILL.md 路径、技能目录，或 .zip 技能包（相对路径）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path").trim().trim('/')
        if (path.isBlank()) return@withContext ToolResult.error("install_skill 需要 path")

        val workspace = provider.currentForRun()
        // 目录优先判断：list 成功说明是目录，否则当文件读。
        val isDir = workspace.list(path).isSuccess
        val entries: Map<String, ByteArray>? = if (isDir) {
            readSkillDir(workspace, path)
        } else {
            val localSize = workspace.localPath(path)?.let { File(it).takeIf(File::isFile)?.length() }
            if (localSize != null && localSize > MAX_SKILL_ZIP_BYTES) {
                return@withContext ToolResult.error("文件超过技能包上限（$MAX_SKILL_ZIP_BYTES 字节）：$path")
            }
            val bytes = workspace.readBytesCapped(path, MAX_SKILL_ZIP_BYTES.toLong()).getOrElse {
                return@withContext ToolResult.error("读取失败：${it.message ?: it::class.simpleName}")
            }
            if (path.endsWith(".zip", ignoreCase = true)) {
                readSkillZip(bytes)
                    ?: return@withContext ToolResult.error(
                        "zip 无法解析（可能超过 $MAX_SKILL_ZIP_BYTES 字节或含非法路径）：$path"
                    )
            } else {
                mapOf(path.substringAfterLast('/') to bytes)
            }
        }

        if (entries.isNullOrEmpty()) {
            return@withContext ToolResult.error("没有可导入的内容：$path")
        }

        val pkg = parseSkillPackage(entries)
            ?: return@withContext ToolResult.error("包内没有可用的 SKILL.md（或正文为空）：$path")

        val allExisting = repository.allSkills()
        val sameName = allExisting.firstOrNull { it.name == pkg.skill.name }
        if (sameName?.isReadOnlyOrigin == true) {
            return@withContext ToolResult.error(
                "已有同名的只读技能「${sameName.name}」（${sameName.origin.name}），无法通过导入覆盖。" +
                    "请先用 manage_skill action=duplicate 复制为本地副本或修改新技能名。"
            )
        }
        val others = allExisting.filter { it.id != sameName?.id }
        val newId = sameName?.id ?: UUID.randomUUID().toString()
        validateSkillResources(pkg.resources)?.let { err ->
            return@withContext ToolResult.error("保存技能失败：$err")
        }
        // 资源落盘：复用同名旧技能目录或分配不与其他技能碰撞的唯一消毒目录名。
        val dirName = sameName?.resourceDirName?.takeIf { it.isNotBlank() }
            ?: if (pkg.resources.isNotEmpty()) allocateUniqueSkillDirName(others, pkg.skill.name, newId) else ""
        val installed = if (dirName.isNotBlank()) {
            syncSkillResourcesOnDisk(context.filesDir, dirName, pkg.resources)
        } else {
            emptyMap()
        }

        val skill = pkg.skill.copy(
            id = newId,
            content = appendResourceIndex(pkg.skill.content, installed),
            resources = pkg.resources,
            origin = SkillOrigin.IMPORTED,
            sourceLabel = path,
            resourceDirName = if (pkg.resources.isNotEmpty()) dirName else ""
        )
        repository.saveSkillReplacingByNameChecked(skill).getOrElse {
            return@withContext ToolResult.error("保存技能失败：${it.message}")
        }

        val resourceNote = if (installed.isEmpty()) "" else "，并带 ${installed.size} 个脚本/资源文件"
        ToolResult.ok(
            "已导入技能「${skill.name}」$resourceNote。技能全局生效，所有工作区可用；" +
                "可在 扩展 → 技能 里查看或停用。"
        )
    }

    /**
     * 读目录里的技能包：递归收集文件，跳过明显的垃圾与超大文件。
     * 上限沿用 `readSkillZip` 的口径（条目数/字节数），避免目录里塞了大文件把内存打爆。
     */
    private fun readSkillDir(workspace: Workspace, root: String): Map<String, ByteArray>? {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        var exceeded = false

        fun walk(dir: String, depth: Int) {
            if (exceeded || depth > MAX_SKILL_DIR_DEPTH || out.size >= MAX_SKILL_ZIP_ENTRIES) return
            val children = workspace.list(dir).getOrNull() ?: return
            for (entry in children) {
                if (exceeded || out.size >= MAX_SKILL_ZIP_ENTRIES) return
                if (entry.isDirectory) {
                    walk(entry.path, depth + 1)
                    continue
                }
                if (entry.size > MAX_SKILL_DIR_FILE_BYTES) continue
                val remaining = (MAX_SKILL_ZIP_BYTES - total).toLong()
                if (remaining <= 0L) {
                    exceeded = true
                    return
                }
                val limit = minOf(MAX_SKILL_DIR_FILE_BYTES.toLong(), remaining)
                val cappedRes = workspace.readBytesCapped(entry.path, limit)
                if (cappedRes.isFailure) {
                    if (remaining < MAX_SKILL_DIR_FILE_BYTES.toLong()) {
                        exceeded = true
                        return
                    }
                    continue
                }
                val bytes = cappedRes.getOrNull() ?: continue
                total += bytes.size
                if (total > MAX_SKILL_ZIP_BYTES) {
                    exceeded = true
                    return
                }
                out[entry.path.removePrefix("$root/")] = bytes
            }
        }
        walk(root, 0)
        if (exceeded || out.size > MAX_SKILL_ZIP_ENTRIES) return null
        return out
    }
}

/** 目录导入的深度与单文件上限（技能包是浅目录 + 小脚本）。 */
private const val MAX_SKILL_DIR_DEPTH = 6
private const val MAX_SKILL_DIR_FILE_BYTES = 512 * 1024

/**
 * 解析 SKILL.md 并生成待保存的技能（id 为新 UUID）。
 * 同名覆盖由 ExtensionRepository.saveSkillReplacingByName（mergeSkillInto）负责，
 * 这里不查旧条目，保持纯函数。
 */
internal fun buildSkillFrom(raw: String): SkillConfig {
    val (name, description, content) = parseSkillMarkdown(raw)
    return SkillConfig(
        id = UUID.randomUUID().toString(),
        name = name,
        description = description,
        content = content,
        // 路径触发规则（1.23.107）：与 parseSkillMarkdown 读同一份 frontmatter。
        paths = parseSkillPaths(raw)
    )
}

/**
 * 把技能资源写到 `filesDir/skills/<消毒后的技能名>/<包内路径>`，返回「包内路径 → 绝对路径」。
 *
 * 覆盖导入时先清空旧目录：同名技能重装若残留上一版已删除的脚本，模型可能照着正文
 * 去跑一个过期脚本——宁可少一个文件也不要留幽灵。
 * 写失败不影响技能本体导入（正文仍有，只是脚本需要用户自行放到工作区），
 * 所以这里吞掉异常、静默降级为空映射。
 *
 * 抽成顶层函数是为了让「工具导入」与「设置页导入」共用同一套落盘与校验逻辑。
 */
internal fun installSkillResources(
    filesDir: File,
    resources: List<SkillResource>,
    skillName: String
): Map<String, String> {
    if (resources.isEmpty()) return emptyMap()
    return runCatching {
        val dir = File(File(filesDir, "skills"), sanitizeSkillDirName(skillName))
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        resources.mapNotNull { resource ->
            val target = File(dir, resource.path)
            // 包内路径已由 isSafeZipEntryName 挡过 `..`，但目录导入走的是 workspace 路径，
            // 这里再校验一次 canonical 父目录，确保写不出技能目录。
            if (!isInsideDir(dir, target)) return@mapNotNull null
            target.parentFile?.mkdirs()
            runCatching { target.writeText(resource.content) }.getOrNull()
                ?.let { resource.path to target.absolutePath }
        }.toMap()
    }.getOrDefault(emptyMap())
}

/**
 * 正文尾部补资源清单。不改动正文开头，避免破坏既有技能的前缀
 * （与 `SkillCatalog` 同理：固定前缀一变，历史消息的缓存前缀全失效）。
 *
 * 清单必须给**绝对路径**：正文里原写的 `tools/skills/<名称>/xxx.sh` 是仓库相对路径，
 * 设备上的工作区不是那个目录，照着跑只会 No such file。
 */
private const val RESOURCE_INDEX_MARKER = "\n\n---\n\n（本技能带 "
private const val RESOURCE_INDEX_SUFFIX = "正文里出现的 `tools/skills/<名称>/xxx.sh` 是仓库路径，在设备上请改用上面的绝对路径。）"

/** 移除由 [appendResourceIndex] 自动追加的尾部资源索引段落，不影响用户手写正文。 */
internal fun stripResourceIndex(content: String): String {
    val idx = content.lastIndexOf(RESOURCE_INDEX_MARKER)
    if (idx < 0) return content
    val tail = content.substring(idx)
    return if (tail.trimEnd().endsWith(RESOURCE_INDEX_SUFFIX)) content.substring(0, idx) else content
}

internal fun appendResourceIndex(content: String, installed: Map<String, String>): String {
    val base = stripResourceIndex(content)
    if (installed.isEmpty()) return base
    val list = installed.entries.joinToString("\n") { (path, abs) -> "- `$path` → `$abs`" }
    return base.trimEnd() + "\n\n---\n\n" +
        "（本技能带 ${installed.size} 个脚本/资源文件，已随技能保存到设备私有目录，" +
        "可直接执行：\n$list\n\n" +
        RESOURCE_INDEX_SUFFIX
}

/** 目标文件是否在 [dir] 内（canonical 比较，防 `..` 与符号链接逃逸）。 */
internal fun isInsideDir(dir: File, target: File): Boolean {
    val root = runCatching { dir.canonicalFile }.getOrNull() ?: return false
    val file = runCatching { target.canonicalFile }.getOrNull() ?: return false
    return file.path == root.path || file.path.startsWith(root.path + File.separator)
}

/**
 * 把一份技能包字节（.md 或 .zip）解析成待落库的技能，并落盘资源。
 *
 * 工具导入与设置页导入共用：两处若各写一套，迟早出现「工具导入能带脚本、界面导入不能」的偏差。
 *
 * @return 解析失败返回 null
 */
internal fun buildSkillPackageFromBytes(
    bytes: ByteArray,
    fileName: String,
    filesDir: File,
    existingSkills: List<SkillConfig> = emptyList()
): SkillConfig? = buildSkillPackageFromBytesChecked(bytes, fileName, filesDir, existingSkills).getOrNull()

internal fun buildSkillPackageFromBytesChecked(
    bytes: ByteArray,
    fileName: String,
    filesDir: File,
    existingSkills: List<SkillConfig> = emptyList()
): Result<SkillConfig> = runCatching {
    if (bytes.isEmpty()) error("文件内容为空")
    val entries: Map<String, ByteArray> = if (fileName.endsWith(".zip", ignoreCase = true)) {
        readSkillZip(bytes) ?: error("zip 无法解析（可能超限或含非法路径）")
    } else {
        mapOf(fileName.substringAfterLast('/') to bytes)
    }
    val pkg = parseSkillPackage(entries) ?: error("未找到可用的 SKILL.md（或正文为空）")
    val sameName = existingSkills.firstOrNull { it.name == pkg.skill.name }
    if (sameName?.isReadOnlyOrigin == true) {
        error("已有同名的只读技能「${sameName.name}」，无法通过导入覆盖")
    }
    validateSkillResources(pkg.resources)?.let { err -> error(err) }
    val others = existingSkills.filter { it.id != sameName?.id }
    val newId = sameName?.id ?: UUID.randomUUID().toString()
    val dirName = sameName?.resourceDirName?.takeIf { it.isNotBlank() }
        ?: if (pkg.resources.isNotEmpty()) allocateUniqueSkillDirName(others, pkg.skill.name, newId) else ""
    val installed = if (dirName.isNotBlank()) {
        syncSkillResourcesOnDisk(filesDir, dirName, pkg.resources)
    } else {
        emptyMap()
    }
    pkg.skill.copy(
        id = newId,
        content = appendResourceIndex(pkg.skill.content, installed),
        resources = pkg.resources,
        origin = SkillOrigin.IMPORTED,
        sourceLabel = fileName.substringAfterLast('/'),
        resourceDirName = if (pkg.resources.isNotEmpty()) dirName else ""
    )
}

/**
 * 校验在线编辑/AI 修改的技能附属资源列表。
 * 规范化相对路径，拦下越界路径、非法扩展名、超限大小或重名文件；返回错误文案或 null（合法）。
 */
internal fun validateSkillResources(resources: List<SkillResource>): String? {
    if (resources.size > MAX_SKILL_RESOURCES) {
        return "附属资源数量超过上限（最多 $MAX_SKILL_RESOURCES 个）"
    }
    val seen = HashSet<String>()
    for (res in resources) {
        val safe = sanitizeZipEntryPath(res.path)
            ?: return "附属资源路径非法：${res.path}"
        if (!isSkillResource(safe)) {
            return "不支持的附属资源文件类型：$safe（支持 sh/bash/py/js/txt/json/md/yaml/yml，且不能为 SKILL.md）"
        }
        val bytes = res.content.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_SKILL_RESOURCE_BYTES) {
            return "附属资源「$safe」超过单文件大小上限（${MAX_SKILL_RESOURCE_BYTES / 1024} KB）"
        }
        if (!seen.add(safe)) {
            return "附属资源路径重复：$safe"
        }
    }
    return null
}

/** 规范化技能附属资源路径并按路径升序排列。 */
internal fun normalizeSkillResources(resources: List<SkillResource>): List<SkillResource> =
    resources.mapNotNull { res ->
        val safe = sanitizeZipEntryPath(res.path) ?: return@mapNotNull null
        SkillResource(path = safe, content = res.content)
    }.sortedBy { it.path }

/**
 * 把在线编辑后的技能资源同步到 `filesDir/skills/<dirName>/`。
 * 若资源列表为空，清理该技能的旧资源目录（避免残留孤儿脚本）。
 */
internal fun syncSkillResourcesOnDisk(
    filesDir: File,
    dirName: String,
    resources: List<SkillResource>
): Map<String, String> {
    val safeDirName = sanitizeSkillDirName(dirName)
    val skillsRoot = File(filesDir, "skills")
    val dir = File(skillsRoot, safeDirName)
    if (resources.isEmpty()) {
        if (dir.exists() && isInsideDir(skillsRoot, dir) && dir.canonicalPath != skillsRoot.canonicalPath) {
            runCatching { dir.deleteRecursively() }
        }
        return emptyMap()
    }
    return installSkillResources(filesDir, resources, safeDirName)
}
