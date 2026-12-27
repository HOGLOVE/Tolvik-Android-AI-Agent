package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CacheCleanerTest {

    @get:Rule
    val folder = TemporaryFolder()

    /** 建文件并自动补建父目录；[bytes] 为写入的长度。 */
    private fun file(parent: File, name: String, bytes: Int): File =
        File(parent, name).apply { parentFile?.mkdirs(); writeBytes(ByteArray(bytes) { 1 }) }

    private fun roots(cache: File?, external: File?, code: File?): List<File> =
        CacheCleaner.roots(cache, external, code)

    @Test
    fun countsNestedFilesAcrossAllRoots() {
        val cache = folder.newFolder("cache")
        file(cache, "voice/a.m4a", 100)
        val external = folder.newFolder("ext")
        file(external, "blob.bin", 50)
        val code = folder.newFolder("code")
        file(code, "plugins/demo/base.vdex", 30)

        // 三个根目录合计 180，而不是只统计 cacheDir
        assertEquals(180L, CacheCleaner.totalBytes(roots(cache, external, code)))
    }

    @Test
    fun emptyRootsCountZero() {
        val cache = folder.newFolder("empty-cache")
        val external = folder.newFolder("empty-ext")

        assertEquals(0L, CacheCleaner.totalBytes(roots(cache, external, null)))
    }

    @Test
    fun nullRootsAreSkipped() {
        val cache = folder.newFolder("cache")
        file(cache, "a.bin", 7)

        // externalCacheDir 在外部存储卸载时为 null，不能因此崩
        assertEquals(7L, CacheCleaner.totalBytes(roots(cache, null, null)))
    }

    @Test
    fun onlyPluginsSubdirOfCodeCacheIsTargeted() {
        val code = folder.newFolder("code")
        file(code, "plugins/demo/base.vdex", 40)
        // 与 plugins 同级的内容不属于可清理范围
        file(code, "webview-shader.bin", 20)

        val roots = roots(folder.newFolder("unused"), null, code)

        assertEquals(40L, CacheCleaner.totalBytes(roots))
    }

    @Test
    fun clearDeletesChildrenButKeepsRoots() {
        val cache = folder.newFolder("cache")
        file(cache, "voice/a.m4a", 100)
        file(cache, "plugin-install-1.zip", 20)
        val code = folder.newFolder("code")
        file(code, "plugins/demo/base.vdex", 30)

        val freed = CacheCleaner.clear(roots(cache, null, code))

        assertEquals(150L, freed)
        assertTrue("缓存根目录本身应保留", cache.isDirectory)
        assertTrue("插件优化目录根应保留", code.isDirectory)
        assertFalse(File(cache, "voice").exists())
        assertFalse(File(cache, "plugin-install-1.zip").exists())
        assertFalse(File(code, "plugins/demo").exists())
    }

    @Test
    fun clearReturnsActualFreedNotPreDeleteTotal() {
        // 删不掉的项不计入 freed：早先实现返回「删前总量」，删除失败会虚报。
        // 用「根本身是普通文件」的 root 模拟删不掉：listFiles() 返回 null。
        val undeletable = File(folder.newFolder("holder"), "not-a-dir").apply {
            writeBytes(ByteArray(50) { 1 })
        }
        val roots = listOf(undeletable)

        assertEquals(50L, CacheCleaner.totalBytes(roots))
        assertEquals(0L, CacheCleaner.clear(roots))
        assertTrue(undeletable.isFile)
    }

    @Test
    fun clearIsIdempotent() {
        val cache = folder.newFolder("cache")
        file(cache, "a.bin", 10)

        assertEquals(10L, CacheCleaner.clear(roots(cache, null, null)))
        assertEquals(0L, CacheCleaner.clear(roots(cache, null, null)))
    }

    @Test
    fun missingRootsDoNotThrow() {
        // 目录不存在是常态（没录过音、没装过动态插件），不能抛
        val cache = folder.newFolder("cache")
        val missing = File(folder.root, "does-not-exist")

        assertEquals(0L, CacheCleaner.totalBytes(roots(cache, missing, missing)))
        assertEquals(0L, CacheCleaner.clear(roots(cache, missing, missing)))
    }

    @Test
    fun logsDirIsNotPartOfCacheRoots() {
        val cache = folder.newFolder("cache")
        val files = folder.newFolder("files")
        val logs = File(files, "logs").apply { mkdirs() }
        file(logs, "error/system-2025-01-01.log", 64)

        // 清理缓存的目标只有 cacheDir / externalCacheDir / codeCacheDir 三项；
        // filesDir/logs 由日志页的清空与保留期管理，不参与「清理缓存」。
        val roots = roots(cache, null, null)

        assertEquals(1, roots.size)
        assertFalse("logs 不能被计入缓存根目录", logs in roots)
        assertEquals(0L, CacheCleaner.totalBytes(roots))
        // 反向确认统计逻辑本身没坏：显式把 logs 当根传入才计入这 64 字节
        assertEquals(64L, CacheCleaner.totalBytes(listOf(logs)))
    }

    @Test
    fun clearDoesNotTouchLogsDir() {
        val cache = folder.newFolder("cache")
        file(cache, "voice/a.m4a", 100)
        val files = folder.newFolder("files")
        val logs = File(files, "logs").apply { mkdirs() }
        file(logs, "error/system-2025-01-01.log", 200)
        file(logs, "trace/trace-2025-01-01.log", 100)

        val freed = CacheCleaner.clear(roots(cache, null, null))

        assertEquals(100L, freed)
        assertTrue("logs 目录本身应保留", logs.isDirectory)
        assertTrue("错误日志不应被清缓存删掉", File(logs, "error/system-2025-01-01.log").isFile)
        assertTrue("trace 日志不应被清缓存删掉", File(logs, "trace/trace-2025-01-01.log").isFile)
    }
}
