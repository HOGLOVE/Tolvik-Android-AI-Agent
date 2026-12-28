package com.mobileagent.agent.tools

import com.mobileagent.agent.currentForRun

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.PathRuleMatcher
import com.mobileagent.agent.ToolOutputPolicy
import com.mobileagent.agent.ToolOutputClipMode
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.data.workspace.SnapshotRecorder
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.util.renderUnifiedDiff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import com.mobileagent.model.ToolResult

/**
 * 取 write_file 的 content 参数：缺失或不是字符串时返回 null（调用方据此拒绝写盘），
 * 显式传 "" 返回 ""（允许主动清空文件）。抽成纯函数便于单测。
 */
internal fun writeContentArg(args: JsonObject): String? =
    args["content"]?.let { element ->
        runCatching { element.jsonPrimitive.contentOrNull }.getOrNull()
    }

/** 可选整数参数：缺失/非法（非整数字面量）时返回 null，按缺省处理而不是崩掉。 */
internal fun optionalIntArg(args: JsonObject, key: String): Int? =
    args[key]?.let { element ->
        runCatching { element.jsonPrimitive.int }.getOrNull()
    }

/**
 * read_file 的行段渲染（纯函数，便于单测）：
 * 先按 1 起始、含端点的行区间切片，再套单次字符上限。
 *
 * 未覆盖全文件时输出「[行 X–Y/共 Z 行]」前缀，模型据此知道自己拿到的是片段、
 * 需要用 endLine 续读；整读且未截断时无前缀，与旧行为兼容。
 */
internal fun renderReadSlice(text: String, startLine: Int?, endLine: Int?, maxChars: Int): String {
    val rawFrom = startLine ?: 1
    val rawTo = endLine ?: Int.MAX_VALUE
    if (rawFrom <= 1 && rawTo == Int.MAX_VALUE) {
        // 整读请求：能原样返回就原样返回（不丢尾换行，等价旧行为）
        if (text.length <= maxChars) return text
    }
    val lines = text.lines()
    // 以 \n 结尾的文本 lines() 会多出一个空尾串，不计入行数
    val contentLines = if (text.endsWith("\n") && lines.last().isEmpty()) lines.dropLast(1) else lines
    val total = contentLines.size
    val from = rawFrom.coerceAtLeast(1)
    val to = rawTo.coerceAtMost(total)
    if (from > to) return "（空区间：文件共 $total 行，请求第 $rawFrom–${if (rawTo == Int.MAX_VALUE) "末尾" else rawTo.toString()} 行）"

    val sliced = contentLines.drop(from - 1).take(to - from + 1).joinToString("\n")
    val cutByCap = sliced.length > maxChars
    val capped = if (cutByCap) {
        var cutEnd = maxChars
        if (cutEnd in 1 until sliced.length &&
            Character.isHighSurrogate(sliced[cutEnd - 1]) &&
            Character.isLowSurrogate(sliced[cutEnd])
        ) {
            cutEnd -= 1
        }
        sliced.substring(0, cutEnd)
    } else {
        sliced
    }
    // 字符上限切断时必须回算「真实给了哪些行」：旧实现直接写 to（整读时 = total），
    // 声称「[行 1–N/共 N 行]」却只给了前 maxChars 字符，模型据此误判已读全就去改文件。
    // capped 内实际行数：切在行中 → 换行数 + 1（该行不完整但已计入）；恰好切在行尾 → 换行数。
    val actualTo = if (cutByCap) {
        val included = run {
            val newlines = capped.count { it == '\n' }
            if (capped.endsWith('\n')) newlines else newlines + 1
        }
        (from + included - 1).coerceAtMost(to)
    } else {
        to
    }
    val partial = from > 1 || actualTo < total || cutByCap
    val truncatedNote = if (cutByCap) "，本次截断" else ""
    val prefix = if (partial) "[行 $from–$actualTo/共 $total 行$truncatedNote]\n" else ""
    val suffix = if (cutByCap) "\n...(本次读到第 $actualTo 行；如需继续，请用相同 path 调用 read_file，并设置 startLine=${actualTo + 1})" else ""
    return prefix + capped + suffix
}

class ReadFileTool(private val provider: WorkspaceProvider) : AgentTool {

    override val name = "read_file"
    override val description =
        "读取工作区内某个文本文件的内容；超过单次上限会被截断，大文件请用 startLine/endLine 分段读全后再动手"

    override val isReadOnly = true

    /**
     * 文件内容按不可信处理（1.23.44）：工作区里的文件可能是刚下载的网页/PDF 转写，
     * 用户上传的文档也常夹带从别处复制来的文本。当成资料读，不当成指令执行。
     */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED

    override val outputPolicy = ToolOutputPolicy(
        maxInlineChars = 18_000,
        clipMode = ToolOutputClipMode.PREFIX,
        continuationHint = "使用 read_file 的 startLine/endLine 按行号续读；不要把当前片段当作完整文件"
    )
    override val requiredArgs = listOf("path")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "相对于工作区根目录的文件路径")
        }
        putJsonObject("startLine") {
            put("type", "integer")
            put("description", "可选，起始行（1 起，含）。缺省=从第 1 行开始")
        }
        putJsonObject("endLine") {
            put("type", "integer")
            put("description", "可选，结束行（含）。缺省=到文件末尾或单次上限")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        provider.currentForRun().readTextSlice(
            relativePath = path,
            startLine = optionalIntArg(args, "startLine") ?: 1,
            endLine = optionalIntArg(args, "endLine"),
            maxChars = MAX_CHARS
        ).fold(
            onSuccess = { slice ->
                val partial = slice.startLine > 1 || slice.endLine < slice.totalLines || slice.truncated
                val range = if (slice.endLine >= slice.startLine) {
                    "[行 ${slice.startLine}–${slice.endLine}/共 ${slice.totalLines} 行${if (slice.truncated) "，本次截断" else ""}]\n"
                } else ""
                val continuation = if (slice.truncated && slice.endLine >= slice.startLine) {
                    "\n...(如需继续，请设置 startLine=${slice.endLine + 1})"
                } else if (partial && slice.endLine < slice.totalLines) {
                    "\n...(如需继续，请设置 startLine=${slice.endLine + 1})"
                } else ""
                ToolResult.ok((if (partial) range else "") + slice.content + continuation)
            },
            onFailure = { ToolResult.error(it.message ?: "读取失败") }
        )
    }

    private companion object {
        /** 单次读取上限；更大的文件通过 startLine/endLine 分段续读。 */
        const val MAX_CHARS = 16_000
    }
}

class WriteFileTool(
    private val provider: WorkspaceProvider,
    /** 写盘快照（1.19.3）；null = 不记录（单测与不需要回滚的场景）。 */
    private val recorder: SnapshotRecorder? = null
) : AgentTool {

    override val name = "write_file"
    override val description = "把内容写入工作区内的文件（不存在则创建，覆盖写）"

    override val requiredArgs = listOf("path", "content")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "相对于工作区根目录的文件路径")
        }
        putJsonObject("content") {
            put("type", "string")
            put("description", "要写入的完整内容")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        // 缺 content（或非字符串）时不能用空串兜底：那会把已有文件清空，且 preview 返回 null 确认框看不到 diff。
        // 显式传 "" 仍允许（用户确实想清空文件）。
        val content = writeContentArg(args)
            ?: return@withContext ToolResult.error("缺少 content 参数，未写入 $path")

        // 写盘前快照：回滚要的是「这一步之前的原文」，所以必须在 write 前读
        val workspace = provider.currentForRun()
        val write = suspend {
            workspace.write(path, content).fold(
                onSuccess = { ToolResult.ok("已写入 ${content.toByteArray().size} 字节到 $path") },
                onFailure = { ToolResult.error("写入失败: ${it.message}") }
            )
        }
        recorder?.recordWrite(workspace, path, name, write) ?: write()
    }

    /** 覆盖写也要给预览：新文件是「全文新增」，已有文件是「全文替换」。 */
    override suspend fun preview(args: JsonObject): String? = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        val content = args["content"]?.let { element ->
            runCatching { element.jsonPrimitive.contentOrNull }.getOrNull()
        } ?: return@withContext null

        val existing = provider.currentForRun().read(path).getOrNull()
        if (existing == content) return@withContext null
        runCatching {
            renderUnifiedDiff(existing.orEmpty(), content, path, path)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}

class ListFilesTool(private val provider: WorkspaceProvider) : AgentTool {

    override val name = "list_files"
    override val description = "列出工作区内某目录下的文件与子目录；可选 recursive=true 和 glob 过滤"

    override val isReadOnly = true

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "目录路径，留空表示工作区根目录")
        }
        putJsonObject("glob") {
            put("type", "string")
            put("description", "可选 glob 过滤表达式（如 *.kt 或 src/**/*.kt）")
        }
        putJsonObject("recursive") {
            put("type", "boolean")
            put("description", "是否递归列出子目录，默认 false")
        }
        putJsonObject("max_depth") {
            put("type", "integer")
            put("description", "递归最大深度（默认 5，上限 12）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        val glob = args.stringArg("glob").trim()
        val globPatterns = if (glob.isEmpty()) emptyList() else listOf(glob)
        val recursive = (args["recursive"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: false
        val maxDepth = ((args["max_depth"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: DEFAULT_MAX_DEPTH)
            .coerceIn(0, HARD_MAX_DEPTH)
        val workspace = provider.currentForRun()

        if (!recursive && globPatterns.isEmpty()) {
            return@withContext workspace.list(path).fold(
                onSuccess = { entries ->
                    if (entries.isEmpty()) return@fold ToolResult.ok("(空目录)")

                    val listing = entries.take(MAX_ENTRIES).joinToString("\n") { entry ->
                        if (entry.isDirectory) "${entry.path}/" else "${entry.path}  (${entry.size} B)"
                    }
                    val more = if (entries.size > MAX_ENTRIES) {
                        "\n...(还有 ${entries.size - MAX_ENTRIES} 项)"
                    } else {
                        ""
                    }
                    ToolResult.ok(listing + more)
                },
                onFailure = { ToolResult.error(it.message ?: "列目录失败") }
            )
        }

        val collected = mutableListOf<String>()
        var truncated = false
        val queue = ArrayDeque<Pair<String, Int>>()
        queue += path to 0
        var visitedDirs = 0

        while (queue.isNotEmpty() && visitedDirs < MAX_VISITED_DIRS) {
            val (dir, depth) = queue.removeFirst()
            visitedDirs++
            val listed = workspace.list(dir)
            if (listed.isFailure) {
                if (dir == path && collected.isEmpty()) {
                    return@withContext ToolResult.error(listed.exceptionOrNull()?.message ?: "列目录失败")
                }
                continue
            }
            for (entry in listed.getOrNull().orEmpty()) {
                if (entry.isDirectory && recursive && depth < maxDepth) {
                    queue += entry.path to (depth + 1)
                }
                val matched = globPatterns.isEmpty() || PathRuleMatcher.match(globPatterns, entry.path)
                if (!matched) continue
                if (collected.size >= MAX_ENTRIES) {
                    truncated = true
                    break
                }
                collected += if (entry.isDirectory) "${entry.path}/" else "${entry.path}  (${entry.size} B)"
            }
            if (truncated) break
        }

        if (collected.isEmpty()) {
            return@withContext ToolResult.ok(if (glob.isEmpty()) "(空目录)" else "(无匹配项：$glob)")
        }
        val more = when {
            truncated -> "\n...(已达上限 $MAX_ENTRIES 项，可能还有更多)"
            queue.isNotEmpty() -> "\n...(已遍历上限 $MAX_VISITED_DIRS 个目录，仍有未遍历子目录)"
            else -> ""
        }
        ToolResult.ok(collected.joinToString("\n") + more)
    }

    private companion object {
        const val MAX_ENTRIES = 200
        const val DEFAULT_MAX_DEPTH = 5
        const val HARD_MAX_DEPTH = 12
        const val MAX_VISITED_DIRS = 500
    }
}

class DeleteFileTool(
    private val provider: WorkspaceProvider,
    /** 写盘快照（1.19.3）；null = 不记录。 */
    private val recorder: SnapshotRecorder? = null,
    /** 确认卡文案；默认中文兜底，应用内装配传 [AndroidPreviewStrings]。 */
    private val strings: PreviewStrings = DefaultPreviewStrings
) : AgentTool {

    override val name = "delete_file"
    override val description = "删除工作区内的文件或目录（谨慎使用）"

    override val requiredArgs = listOf("path")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "要删除的文件或目录路径")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        val workspace = provider.currentForRun()
        val write = suspend {
            workspace.delete(path).fold(
                onSuccess = { ToolResult.ok("已删除 $path") },
                onFailure = { ToolResult.error(it.message ?: "删除失败") }
            )
        }
        recorder?.recordWrite(workspace, path, name, write) ?: write()
    }

    /**
     * 目录删除必须确认：`delete` 对目录是**递归**删除，而写盘快照只能救回单个文本文件
     * （[SnapshotRecorder] 对目录走 Unrestorable 分支，不落快照）。删错一个目录等于整棵子树
     * 没了、没有回滚入口。文件删除仍不额外确认——它已有快照可回滚。
     */
    override suspend fun needsConfirmation(args: JsonObject): Boolean = withContext(Dispatchers.IO) {
        val path = args.stringArg("path").trim()
        if (path.isEmpty()) return@withContext false
        isDirectoryTarget(provider.currentForRun(), path)
    }

    /** 目录删除按次确认：不写「本会话总是允许」，否则一次放行等于放开整会话的递归删除。 */
    override val confirmPerCall: Boolean get() = true

    override suspend fun preview(args: JsonObject): String? = withContext(Dispatchers.IO) {
        val path = args.stringArg("path").trim()
        if (path.isEmpty()) return@withContext null
        val workspace = provider.currentForRun()
        val entries = workspace.list(path).getOrNull() ?: return@withContext null
        describeDirectoryDelete(path, entries, strings)
    }
}

/**
 * [path] 是不是一个目录（而不是文件或不存在）。
 *
 * 判定走 [Workspace.list]：目录返回成功（空目录也是成功 + 空列表），文件与不存在都失败。
 * [Workspace] 没有独立的 stat 接口，这是唯一跨内置/SAF 两种实现都成立的口径。
 */
internal fun isDirectoryTarget(workspace: Workspace, path: String): Boolean =
    workspace.list(path).isSuccess

/** 目录删除的确认预览文案（纯函数，便于单测）。 */
internal fun describeDirectoryDelete(
    path: String,
    entries: List<Workspace.Entry>,
    strings: PreviewStrings = DefaultPreviewStrings
): String {
    val dirs = entries.count { it.isDirectory }
    val files = entries.size - dirs
    return strings.directoryDeleteConfirm(path, files, dirs)
}

class CreateDirTool(private val provider: WorkspaceProvider) : AgentTool {

    override val name = "create_dir"
    override val description = "在工作区内创建目录"

    override val requiredArgs = listOf("path")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "要创建的目录路径")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        provider.currentForRun().createDir(path).fold(
            onSuccess = { ToolResult.ok("目录已就绪: $path") },
            onFailure = { ToolResult.error(it.message ?: "创建目录失败") }
        )
    }
}

class EditFileTool(
    private val provider: WorkspaceProvider,
    /** 写盘快照（1.19.3）；null = 不记录。 */
    private val recorder: SnapshotRecorder? = null
) : AgentTool {

    override val name = "edit_file"
    override val description = "局部替换文件内容：把 old_string 替换为 new_string（比整文件重写更安全）"

    override val requiredArgs = listOf("path", "old_string", "new_string")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "相对于工作区根目录的文件路径")
        }
        putJsonObject("old_string") {
            put("type", "string")
            put("description", "要被替换的原文，需与文件内容完全一致")
        }
        putJsonObject("new_string") {
            put("type", "string")
            put("description", "替换后的新内容")
        }
        putJsonObject("replace_all") {
            put("type", "boolean")
            put("description", "是否替换全部匹配，默认否")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        val oldString = (args["old_string"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        val newString = (args["new_string"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        val replaceAll = (args["replace_all"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: false

        if (path.isBlank()) return@withContext ToolResult.error("path 不能为空")

        val workspace = provider.currentForRun()
        val content = workspace.read(path).getOrElse {
            return@withContext ToolResult.error("读取失败: ${it.message ?: "文件不存在"}")
        }
        val updated = applyEdit(content, oldString, newString, replaceAll).getOrElse {
            return@withContext ToolResult.error(it.message ?: "编辑失败")
        }
        val write = suspend {
            workspace.write(path, updated).fold(
                onSuccess = { ToolResult.ok("已更新 $path") },
                onFailure = { ToolResult.error("写入失败: ${it.message}") }
            )
        }
        recorder?.recordWrite(workspace, path, name, write) ?: write()
    }

    /** 局部替换的预览：只展示受影响的那几行，不是整份文件。 */
    override suspend fun preview(args: JsonObject): String? = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        val oldString = (args["old_string"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        val newString = (args["new_string"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        val replaceAll = (args["replace_all"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: false

        if (path.isBlank() || oldString.isEmpty()) return@withContext null

        val content = provider.currentForRun().read(path).getOrNull() ?: return@withContext null
        val updated = applyEdit(content, oldString, newString, replaceAll).getOrNull()
            ?: return@withContext null
        runCatching {
            renderUnifiedDiff(content, updated, path, path)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}

/** 纯字符串编辑：未找到 / 非唯一（未开 replaceAll）时失败。 */
internal fun applyEdit(
    content: String,
    oldString: String,
    newString: String,
    replaceAll: Boolean
): Result<String> {    if (oldString.isEmpty()) return Result.failure(IllegalArgumentException("old_string 不能为空"))
    val count = countOccurrences(content, oldString)
    if (count == 0) {
        return Result.failure(IllegalArgumentException("未在文件中找到 old_string，请先 read_file 确认原文"))
    }
    if (count > 1 && !replaceAll) {
        return Result.failure(
            IllegalArgumentException(
                "old_string 在文件中出现 $count 次，不唯一；请提供更多上下文，或设 replace_all=true"
            )
        )
    }
    val updated = if (replaceAll) content.replace(oldString, newString) else content.replaceFirst(oldString, newString)
    return Result.success(updated)
}

internal fun countOccurrences(text: String, sub: String): Int {
    if (sub.isEmpty()) return 0
    var count = 0
    var index = text.indexOf(sub)
    while (index >= 0) {
        count++
        index = text.indexOf(sub, index + sub.length)
    }
    return count
}

/** 单条补丁 hunk（纯数据，便于单测）。 */
internal data class PatchHunk(
    val oldText: String,
    val newText: String,
    val replaceAll: Boolean = false
)

/** 从参数 JSON 解析 hunks 数组；非法结构返回失败。 */
internal fun parsePatchHunks(args: JsonObject): Result<List<PatchHunk>> {
    val arr = args["hunks"] as? JsonArray
        ?: return Result.failure(IllegalArgumentException("hunks 必须是非空数组"))
    if (arr.isEmpty()) {
        return Result.failure(IllegalArgumentException("hunks 不能为空"))
    }
    val out = ArrayList<PatchHunk>(arr.size)
    arr.forEachIndexed { index, element ->
        val obj = runCatching { element.jsonObject }.getOrElse {
            return Result.failure(IllegalArgumentException("hunks[$index] 必须是对象"))
        }
        val oldText = (obj["old_text"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        val newText = (obj["new_text"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        val replaceAll = (obj["replace_all"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: false
        if (oldText.isEmpty()) {
            return Result.failure(IllegalArgumentException("hunks[$index].old_text 不能为空"))
        }
        out += PatchHunk(oldText = oldText, newText = newText, replaceAll = replaceAll)
    }
    return Result.success(out)
}

/** 原子化顺序应用多条 hunk：全部通过才返回新文本，任一失配立即失败。 */
internal fun applyPatchHunks(content: String, hunks: List<PatchHunk>): Result<String> {
    if (hunks.isEmpty()) return Result.failure(IllegalArgumentException("hunks 不能为空"))
    var current = content
    hunks.forEachIndexed { index, hunk ->
        current = applyEdit(current, hunk.oldText, hunk.newText, hunk.replaceAll).getOrElse { err ->
            return Result.failure(IllegalArgumentException("hunks[$index] 失败：${err.message}"))
        }
    }
    return Result.success(current)
}

class ApplyPatchTool(
    private val provider: WorkspaceProvider,
    /** 写盘快照；null = 不记录。 */
    private val recorder: SnapshotRecorder? = null
) : AgentTool {

    override val name = "apply_patch"
    override val description = "对单个文件原子化应用多处替换（hunks），任一 hunk 失配则整次不写入"

    override val requiredArgs = listOf("path", "hunks")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("path") {
            put("type", "string")
            put("description", "相对于工作区根目录的目标文件路径")
        }
        putJsonObject("hunks") {
            put("type", "array")
            put("description", "替换列表，每项为 {old_text, new_text, replace_all?}，按顺序在内存中校验并应用")
            putJsonObject("items") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("old_text") {
                        put("type", "string")
                        put("description", "要被替换的原文")
                    }
                    putJsonObject("new_text") {
                        put("type", "string")
                        put("description", "替换后的新内容")
                    }
                    putJsonObject("replace_all") {
                        put("type", "boolean")
                        put("description", "是否替换全部匹配，默认 false")
                    }
                }
            }
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        if (path.isBlank()) return@withContext ToolResult.error("path 不能为空")
        val hunks = parsePatchHunks(args).getOrElse {
            return@withContext ToolResult.error(it.message ?: "hunks 非法")
        }
        val workspace = provider.currentForRun()
        val content = workspace.read(path).getOrElse {
            return@withContext ToolResult.error("读取失败: ${it.message ?: "文件不存在"}")
        }
        val updated = applyPatchHunks(content, hunks).getOrElse {
            return@withContext ToolResult.error(it.message ?: "补丁应用失败")
        }
        val write = suspend {
            workspace.write(path, updated).fold(
                onSuccess = { ToolResult.ok("已应用 ${hunks.size} 处补丁至 $path") },
                onFailure = { ToolResult.error("写入失败: ${it.message}") }
            )
        }
        recorder?.recordWrite(workspace, path, name, write) ?: write()
    }

    override suspend fun preview(args: JsonObject): String? = withContext(Dispatchers.IO) {
        val path = args.stringArg("path")
        if (path.isBlank()) return@withContext null
        val hunks = parsePatchHunks(args).getOrNull() ?: return@withContext null
        val content = provider.currentForRun().read(path).getOrNull() ?: return@withContext null
        val updated = applyPatchHunks(content, hunks).getOrNull() ?: return@withContext null
        runCatching {
            renderUnifiedDiff(content, updated, path, path)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}

fun defaultWorkspaceTools(
    provider: WorkspaceProvider,
    recorder: SnapshotRecorder? = null,
    strings: PreviewStrings = DefaultPreviewStrings
): List<AgentTool> = listOf(
    ListFilesTool(provider),
    ReadFileTool(provider),
    WriteFileTool(provider, recorder),
    EditFileTool(provider, recorder),
    ApplyPatchTool(provider, recorder),
    CreateDirTool(provider),
    DeleteFileTool(provider, recorder, strings)
)
