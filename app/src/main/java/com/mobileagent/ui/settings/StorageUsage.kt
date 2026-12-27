package com.mobileagent.ui.settings

import android.app.Application
import com.mobileagent.ServiceLocator
import com.mobileagent.util.AttachmentCleaner
import com.mobileagent.util.CacheCleaner
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * 缓存 / 未引用附件两个「占用字节数」状态的持有者。
 *
 * 从 [SettingsViewModel] 里整块搬出（原文件 1263 行，按领域拆分的第 1 步）：
 * 状态流、方法名、线程切换与返回值语义全部保持不变，ViewModel 侧只做转发。
 *
 * 之所以单独成类而不是继续留在 ViewModel 里：这块只依赖 Application 与两个纯工具类，
 * 与设置项读写、设备自查、Linux 环境等其余领域零耦合。
 */
class StorageUsage(private val app: Application) {

    private val _cacheSize = MutableStateFlow(0L)
    val cacheSize: StateFlow<Long> = _cacheSize.asStateFlow()

    private val _attachBytes = MutableStateFlow(0L)
    val attachBytes: StateFlow<Long> = _attachBytes.asStateFlow()

    private val locator = ServiceLocator.from(app)
    private val reclaimMutex = Mutex()

    suspend fun refreshCacheSize() {
        _cacheSize.value = withContext(Dispatchers.IO) { computeCacheSize() }
    }

    /** 清空可清理的应用缓存目录（见 [CacheCleaner]），保留数据库、设置、工作区与 Linux 环境。
     * 返回实际清理的字节数。 */
    suspend fun clearCache(): Long = withContext(Dispatchers.IO) {
        val freed = CacheCleaner.clear(cacheRoots())
        _cacheSize.value = computeCacheSize()
        freed
    }

    /** 回收聊天附件目录里不再被任何消息引用的文件（见 [AttachmentCleaner]），返回释放字节数。 */
    suspend fun reclaimOrphanAttachments(): Long = reclaimMutex.withLock {
        withContext(Dispatchers.IO) {
            val reused = locateOrphans()
            val freed = AttachmentCleaner.delete(reused)
            _attachBytes.value = computeOrphanAttachmentBytes()
            freed
        }
    }

    suspend fun refreshAttachmentBytes() {
        _attachBytes.value = withContext(Dispatchers.IO) { computeOrphanAttachmentBytes() }
    }

    private suspend fun computeOrphanAttachmentBytes(): Long =
        AttachmentCleaner.totalBytes(locateOrphans())

    private suspend fun locateOrphans(): List<File> {
        val rawList = locator.chatRepository.allAttachmentsJson()
        // Fail-closed：若存在损坏的附件 JSON，中止孤儿判定与删除，避免误删仍在使用的附件。
        if (hasCorruptAttachmentJson(rawList)) return emptyList()
        val referenced = AttachmentCleaner.referencedPaths(rawList)
        val dir = File(app.filesDir, AttachmentCleaner.DIR_NAME)
        return AttachmentCleaner.orphans(AttachmentCleaner.filesIn(dir), referenced)
    }

    private fun hasCorruptAttachmentJson(rawList: List<String?>): Boolean =
        rawList.any { raw ->
            !raw.isNullOrBlank() && runCatching { Json.parseToJsonElement(raw) }.isFailure
        }

    private fun computeCacheSize(): Long = CacheCleaner.totalBytes(cacheRoots())

    /** 可清理的缓存目录（见 [CacheCleaner]）；不含 `filesDir/logs`，错误日志由日志页单独管理。 */
    private fun cacheRoots(): List<File> = CacheCleaner.roots(
        app.cacheDir,
        app.externalCacheDir,
        app.codeCacheDir
    )
}
