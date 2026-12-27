package com.mobileagent.data.workspace

import com.mobileagent.util.renderUnifiedDiff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 恢复一条快照时对目标文件做的事。界面据此给出「会删除 / 会重建 / 会覆盖」的提示，
 * 用户在二次确认框里看到的就是这个动作，而不是一句笼统的「恢复」。
 */
enum class RestoreAction {
    /** 改动前文件不存在 → 恢复即删除该文件。 */
    DELETE_FILE,

    /** 改动是删除 → 恢复即重建原内容。 */
    RECREATE_FILE,

    /** 改动是覆盖写 → 恢复即写回旧内容。 */
    OVERWRITE_FILE;

    companion object {
        fun of(before: String?, after: String?): RestoreAction = when {
            before == null -> DELETE_FILE
            after == null -> RECREATE_FILE
            else -> OVERWRITE_FILE
        }
    }
}

/**
 * 恢复结果。做成显式类型而不是 `Result<Unit>`：界面要区分「记录已被清理」「属于别的工作区」
 * 「写盘失败」三种情况给不同提示，只靠异常消息无法稳定区分。
 */
sealed interface RestoreOutcome {
    /** 恢复成功；该条记录已从历史移除（避免同一步被反复横跳）。 */
    data class Restored(val entry: WorkspaceSnapshots.Entry, val action: RestoreAction) : RestoreOutcome

    /** 记录不在队列里（已被回滚、删除或进程重启后重新载入时被淘汰）。 */
    data object NotFound : RestoreOutcome

    /** 记录属于另一个工作区：跨工作区回滚会写进错误目录，必须拒绝。 */
    data class WorkspaceMismatch(val expected: String) : RestoreOutcome

    /** 写盘/删除失败，[reason] 直接给界面展示。 */
    data class Failed(
        val entry: WorkspaceSnapshots.Entry,
        val action: RestoreAction,
        val reason: String
    ) : RestoreOutcome
}

/**
 * 工作区写盘快照 / 回滚（1.19.3）。
 *
 * 解决的是「AI 改坏文件，用户只能自己去翻」这个具体问题，**不是版本控制**：
 * - 粒度是「一次写工具调用」，不是一次对话：用户回滚时想看的是「刚才那一步」；
 * - 只记**文本文件**且只记被写过/删过/编辑过的路径，不为整个工作区做全量镜像
 *   （全量镜像在手机上会把存储吃光，而且用户真正在意的往往只有那几个文件）；
 * - 保留最近 [MAX_ENTRIES] 条，超出后丢最旧的。
 *
 * 存放位置在 App 私有目录（不进用户工作区）：放工作区里会被 AI 自己再次写坏，
 * 也会污染用户的 list_files 结果。
 */
class WorkspaceSnapshots(private val storeDir: File) {

    /** 一次写操作的快照。 */
    data class Entry(
        val id: Long,
        /** 工作区展示名：多工作区时用于区分，回滚只作用于同名工作区。 */
        val workspaceName: String,
        /** 被改动的相对路径。 */
        val path: String,
        /** 改动前的内容；null = 改动前文件不存在（回滚即删除）。 */
        val before: String?,
        /** 改动后的内容；null = 改动后文件不存在（回滚即重建）。 */
        val after: String?,
        val toolName: String,
        val createdAt: Long,
        /** 工作区唯一标识（本地根路径或 SAF URI）；空串表示旧内存记录，回退按 workspaceName 校验。 */
        val workspaceKey: String = ""
    ) {
        /** 这次改动产生的 diff（给界面预览用）；任一侧缺失时按空文件比较。 */
        fun diff(): String = runCatching {
            renderUnifiedDiff(before.orEmpty(), after.orEmpty(), path, path)
        }.getOrElse { "" }
    }

    private val mutex = Mutex()
    /** 只护 [seq] 的自增 + 落盘这一对操作，见 [nextId]。 */
    private val counterMutex = Mutex()
    private val seq = AtomicLong(0)
    private val entries = ArrayDeque<Entry>()
    private var totalChars: Long = 0L

    private fun entryChars(e: Entry): Long = (e.before?.length ?: 0).toLong() + (e.after?.length ?: 0).toLong()
    private val counterFile = File(storeDir, "seq.txt")

    /**
     * 持久化的 seq 是否已经读回内存。
     *
     * 改成惰性是因为原来的 `init` 里要做 `mkdirs()` + `readText()`：构造函数在主线程跑时
     * 就是一次同步磁盘 IO。现在构造只初始化字段，读盘推迟到第一次真正用到列表，
     * 且**由本类自己保证在 IO 线程**——不在依赖调用方记得切线程。
     */
    private val counterLoaded = AtomicBoolean(false)

    /**
     * 恢复持久化的 seq。幂等，可重复调用；任何读写 [entries] / [seq] 的公开方法前置一次。
     *
     * 注意：内部会拿 [mutex]，所以调用方**不能**在持有 [mutex] 时调用它（Mutex 不可重入）。
     */
    private suspend fun ensureLoaded() {
        if (counterLoaded.get()) return
        mutex.withLock {
            // 双重检查：并发首访时只加载一次，否则两个协程会各自把 seq 覆盖回文件里的旧值
            if (counterLoaded.get()) return@withLock
            withContext(Dispatchers.IO) {
                storeDir.mkdirs()
                // id 跨进程单调递增：进程重启后若从 0 开始，界面里已有条目的 key 会撞车
                seq.set(runCatching { counterFile.readText().trim().toLong() }.getOrDefault(0L))
            }
            counterLoaded.set(true)
        }
    }

    /** 当前快照列表（旧 → 新）。界面直接渲染；首次调用会读一次盘（在 IO 线程）。 */
    suspend fun list(): List<Entry> {
        ensureLoaded()
        return mutex.withLock { entries.toList() }
    }

    /**
     * 记录一次写操作。只在工具**真正写盘成功之后**调用（写失败没有可回滚的东西）。
     *
     * @param before 写之前的内容；null 表示之前不存在
     * @param after 写之后的内容；null 表示写之后不存在（删除）
     */
    suspend fun record(
        workspaceName: String,
        path: String,
        before: String?,
        after: String?,
        toolName: String,
        now: Long = System.currentTimeMillis(),
        workspaceKey: String = ""
    ): Entry? {
        // 内容没变就不记：AI 常把同一份内容重写一遍，记下来只会把真实改动挤出队列
        if (before == after) return null
        ensureLoaded()
        val id = nextId()
        val entry = Entry(id, workspaceName, path, before, after, toolName, now, workspaceKey)
        mutex.withLock {
            entries.addLast(entry)
            totalChars += entryChars(entry)
            while (entries.size > MAX_ENTRIES) {
                totalChars -= entryChars(entries.removeFirst())
            }
            while (entries.size > 1 && totalChars > MAX_TOTAL_CHARS) {
                totalChars -= entryChars(entries.removeFirst())
            }
        }
        return entry
    }

    /** 取某条快照（回滚前需要它的 before 内容）。 */
    suspend fun find(id: Long): Entry? {
        ensureLoaded()
        return mutex.withLock { entries.firstOrNull { it.id == id } }
    }

    /** 回滚后把该条从队列里去掉：避免用户重复回滚同一步导致内容反复横跳。 */
    suspend fun drop(id: Long) {
        ensureLoaded()
        mutex.withLock {
            val it = entries.iterator()
            while (it.hasNext()) {
                val cur = it.next()
                if (cur.id == id) {
                    totalChars = (totalChars - entryChars(cur)).coerceAtLeast(0L)
                    it.remove()
                }
            }
        }
    }

    /**
     * 只从历史里删掉一条记录，**不动工作区文件**（界面上的「删除记录」）。
     *
     * 与 [drop] 的差别只在返回值：界面需要知道这条到底还在不在，才能区分
     * 「已删除」与「已被回滚/清理」。内容写回请用 [restore]。
     */
    suspend fun delete(id: Long): Boolean {
        ensureLoaded()
        return mutex.withLock { entries.removeAll { it.id == id } }
    }

    /**
     * 把某条快照写回 [workspace]（界面的「恢复」）。
     *
     * 三条分支与 [SnapshotRecorder.rollback] 一致：before 为 null 删文件、after 为 null 重建、
     * 其余覆盖回旧内容。区别是本方法**返回结构化结果**而不是 `Result<Unit>`，
     * 且自带工作区名校验——跨工作区写回会把内容写进错误目录，比不恢复更糟。
     *
     * 成功后调用 [drop]：同一步不能被恢复两次，否则用户看到的是内容来回横跳。
     * 磁盘操作都在 IO 线程完成，调用方（ViewModel）可以直接在主线程调用。
     */
    suspend fun restore(workspace: Workspace, id: Long): RestoreOutcome {
        val entry = find(id) ?: return RestoreOutcome.NotFound
        // displayName / workspaceKey 对 SAF 可能是跨进程查询，必须在 IO 上取
        val (name, currentKey) = withContext(Dispatchers.IO) {
            val n = runCatching { workspace.displayName }.getOrDefault("")
            val k = runCatching { workspace.workspaceKey }.getOrDefault("")
            n to k
        }
        if (entry.workspaceKey.isNotBlank() && currentKey.isNotBlank()) {
            if (currentKey != entry.workspaceKey) return RestoreOutcome.WorkspaceMismatch(entry.workspaceName)
        } else if (name != entry.workspaceName) {
            return RestoreOutcome.WorkspaceMismatch(entry.workspaceName)
        }

        val action = RestoreAction.of(entry.before, entry.after)
        val write = withContext(Dispatchers.IO) {
            runCatching {
                val before = entry.before
                if (before == null) {
                    workspace.delete(entry.path).getOrThrow()
                } else {
                    workspace.write(entry.path, before).getOrThrow()
                }
            }
        }
        return if (write.isSuccess) {
            drop(id)
            RestoreOutcome.Restored(entry, action)
        } else {
            val cause = write.exceptionOrNull()
            RestoreOutcome.Failed(
                entry = entry,
                action = action,
                reason = cause?.message ?: cause?.javaClass?.simpleName ?: "unknown"
            )
        }
    }

    suspend fun clear() {
        ensureLoaded()
        mutex.withLock {
            entries.clear()
            totalChars = 0L
        }
    }

    /** 分配下一个 id。写盘在 IO 线程，避免调用方所在线程被同步写拖住。 */
    private suspend fun nextId(): Long {
        // 递增与落盘必须成对串行：否则并发 record 时可能「先分配 2、后写文件 1」，
        // 文件里留下较小的值，进程重启后已用过的 id 会被重新分配（与「跨实例单调递增」相违）。
        // 用独立锁而不是 [mutex]：保留 record 里「先取 id、后入队」的现有结构。
        return counterMutex.withLock {
            val value = seq.incrementAndGet()
            withContext(Dispatchers.IO) {
                // 必须原子落盘：`writeText` 是「先截断、再写入」，另一个实例此刻并发首访
                // 会读到**空文件**，`toLong()` 解析失败后兜底 0，于是它把 id 从 1 重新开始分配
                // （实测在 `两个新实例并发首访都继承已有 seq` 上偶发失败）。
                // 先写同目录临时文件再 rename：同分区 rename 是原子的，读方只会看到旧值或新值。
                runCatching {
                    val tmp = File.createTempFile("seq", ".tmp", storeDir)
                    tmp.writeText(value.toString())
                    if (!tmp.renameTo(counterFile)) {
                        // rename 失败（极少数文件系统/权限情形）退回直写，至少不丢本次值
                        counterFile.writeText(value.toString())
                        tmp.delete()
                    }
                }
            }
            value
        }
    }

    companion object {
        /**
         * 最多保留多少条最近写操作。
         *
         * 取 50：一条对话里 AI 连续改十几个文件是常态，太少会让「刚才那步」被冲掉；
         * 每条只存一份文本内容（工作区文件通常几十 KB），50 条量级可接受。
         */
        const val MAX_ENTRIES = 50
        /** 所有快照正文合计字符预算上限（约 16 MB UTF-16），防止连续改大文件撑爆堆内存。 */
        const val MAX_TOTAL_CHARS = 8L * 1024L * 1024L
    }
}
