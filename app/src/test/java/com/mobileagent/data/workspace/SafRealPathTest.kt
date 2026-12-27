package com.mobileagent.data.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * SAF tree URI → 真实路径的反解规则。
 *
 * 这是「外部目录能不能被 Linux / 终端直接访问」的唯一判据，误判会让用户以为
 * 命令跑在授权目录里、实际跑在别处，所以每条拒绝条件都要单独钉住。
 */
class SafRealPathTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val authority = SafRealPath.AUTHORITY_EXTERNAL_STORAGE

    /** 造一个「共享存储根」：把临时目录当成 /storage/emulated/0。 */
    private fun storageRoot(): File = tmp.newFolder("emulated0")

    private fun realPath(
        documentId: String?,
        root: File,
        readable: (File) -> Boolean = { true }
    ): String? = SafRealPath.realPath(
        authority = authority,
        documentId = documentId,
        storageRoot = root.absolutePath,
        readable = readable
    )

    @Test
    fun `primary volume with nested path maps under storage root`() {
        val root = storageRoot()
        val expected = File(root, "Download/proj").apply { mkdirs() }.canonicalPath

        assertEquals(expected, realPath("primary:Download/proj", root))
    }

    @Test
    fun `primary volume without relative path maps to storage root itself`() {
        val root = storageRoot()

        assertEquals(root.canonicalPath, realPath("primary:", root))
    }

    @Test
    fun `trailing and leading slashes are trimmed`() {
        val root = storageRoot()
        val expected = File(root, "Documents").apply { mkdirs() }.canonicalPath

        assertEquals(expected, realPath("primary:/Documents/", root))
    }

    @Test
    fun `non primary volume maps under storage mount base`() {
        // 可移除卡：卷名是 UUID，挂载点固定为 /storage/<卷名>。
        // 该路径在测试机上不存在，所以这里只验「拼出来的路径正确」，用 readable 放行绕过存在性检查。
        val root = storageRoot()
        val resolved = SafRealPath.realPath(
            authority = authority,
            documentId = "1A2B-3C4D:Music",
            storageRoot = root.absolutePath,
            readable = { it.path == "/storage/1A2B-3C4D/Music" }
        )

        assertEquals("/storage/1A2B-3C4D/Music", resolved)
    }

    @Test
    fun `other providers are rejected`() {
        val root = storageRoot()

        assertNull(
            SafRealPath.realPath(
                authority = "com.google.android.apps.docs.storage",
                documentId = "primary:Download",
                storageRoot = root.absolutePath
            )
        )
        assertNull(
            SafRealPath.realPath(
                authority = "com.android.providers.downloads.documents",
                documentId = "primary:Download",
                storageRoot = root.absolutePath
            )
        )
    }

    @Test
    fun `document id without volume separator is rejected`() {
        val root = storageRoot()

        assertNull(realPath("Download/proj", root))
        assertNull(realPath("", root))
        assertNull(realPath(null, root))
    }

    @Test
    fun `empty volume name is rejected`() {
        val root = storageRoot()

        assertNull(realPath(":Download", root))
    }

    @Test
    fun `dot dot segments are rejected`() {
        val root = storageRoot()

        assertNull(realPath("primary:Download/../../etc", root))
        assertNull(realPath("primary:..", root))
        assertNull(realPath("primary:Download/./x", root))
        assertNull(realPath("primary:Download//x", root))
    }

    @Test
    fun `unsafe volume names are rejected before path building`() {
        val root = storageRoot()

        // 卷名带分隔符会让卷根跑出 /storage；必须在拼路径前拒掉，
        // 否则 canonical 校验会拿跑偏的卷根当基准、反而放行
        assertNull(realPath("../data/local:tmp", root))
        assertNull(realPath("..:tmp", root))
        assertNull(realPath(".:tmp", root))
        assertNull(realPath("/storage/emulated/0:tmp", root))
    }

    @Test
    fun `primary volume without storage root is rejected`() {
        assertNull(
            SafRealPath.realPath(
                authority = authority,
                documentId = "primary:Download",
                storageRoot = null
            )
        )
        assertNull(
            SafRealPath.realPath(
                authority = authority,
                documentId = "primary:Download",
                storageRoot = "   "
            )
        )
    }

    @Test
    fun `symlink escaping the volume root is rejected`() {
        val root = storageRoot()
        val outside = tmp.newFolder("outside")
        File(outside, "secret.txt").writeText("x")
        // 授权目录里藏一个指向外部的软链：段里没有 ..，但 canonical 后会跑出卷根
        val link = File(root, "escape")
        runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath()) }
            .onFailure { return } // 文件系统不支持软链时跳过（不把环境限制当成失败）

        assertNull(realPath("primary:escape", root))
    }

    @Test
    fun `unreadable directory is rejected even when path is valid`() {
        val root = storageRoot()
        File(root, "Android/data").mkdirs()

        // 共享存储上 Android/data 这类目录存在但会被 FUSE 拒绝；
        // 只靠 canonical 校验挡不住，必须由可读性探针兜底
        val resolved = realPath("primary:Android/data", root, readable = { false })

        assertNull(resolved)
    }

    @Test
    fun `readable probe receives the canonical target`() {
        val root = storageRoot()
        File(root, "Download").mkdirs()
        var seen: File? = null

        realPath("primary:Download", root, readable = { seen = it; true })

        assertEquals(File(root, "Download").canonicalPath, seen?.path)
    }

    // ---- 失败原因（真机诊断用）----
    // realPath() 只回 null，看不出是哪一条拒绝的；resolve() 要能逐条说清。
    // 这些断言同时锁住「resolve 与 realPath 判定完全一致」，防止两条路径漂移。

    private fun resolve(
        authority: String? = this.authority,
        documentId: String?,
        storageRoot: String?,
        readable: (File) -> Boolean = { true }
    ): SafRealPath.Resolution = SafRealPath.resolve(
        authority = authority,
        documentId = documentId,
        storageRoot = storageRoot,
        readable = readable
    )

    @Test
    fun `success carries path and no failure`() {
        val root = storageRoot()
        File(root, "Download").mkdirs()

        val result = resolve(documentId = "primary:Download", storageRoot = root.absolutePath)

        assertEquals(File(root, "Download").canonicalPath, result.path)
        assertNull(result.failure)
        assertTrue(result.ok)
    }

    @Test
    fun `unsupported provider is reported as such`() {
        val root = storageRoot()

        val result = resolve(
            authority = "com.google.android.apps.docs.storage",
            documentId = "primary:Download",
            storageRoot = root.absolutePath
        )

        assertNull(result.path)
        assertEquals(SafRealPath.Failure.UNSUPPORTED_PROVIDER, result.failure)
    }

    @Test
    fun `malformed document id is distinguished from other rejections`() {
        val root = storageRoot()

        assertEquals(
            SafRealPath.Failure.MALFORMED_DOCUMENT_ID,
            resolve(documentId = "Download/proj", storageRoot = root.absolutePath).failure
        )
        assertEquals(
            SafRealPath.Failure.MALFORMED_DOCUMENT_ID,
            resolve(documentId = "", storageRoot = root.absolutePath).failure
        )
        assertEquals(
            SafRealPath.Failure.MALFORMED_DOCUMENT_ID,
            resolve(documentId = ":Download", storageRoot = root.absolutePath).failure
        )
    }

    @Test
    fun `unsafe volume is reported separately from malformed id`() {
        val root = storageRoot()

        // 卷名带分隔符：形状合法（有冒号）但卷名不可信，必须报 UNSAFE_VOLUME 而非 MALFORMED
        assertEquals(
            SafRealPath.Failure.UNSAFE_VOLUME,
            resolve(documentId = "../data/local:tmp", storageRoot = root.absolutePath).failure
        )
        assertEquals(
            SafRealPath.Failure.UNSAFE_VOLUME,
            resolve(documentId = "..:tmp", storageRoot = root.absolutePath).failure
        )
    }

    @Test
    fun `missing storage root is reported separately`() {
        assertEquals(
            SafRealPath.Failure.NO_STORAGE_ROOT,
            resolve(documentId = "primary:Download", storageRoot = null).failure
        )
        assertEquals(
            SafRealPath.Failure.NO_STORAGE_ROOT,
            resolve(documentId = "primary:Download", storageRoot = "  ").failure
        )
    }

    @Test
    fun `dot dot and empty segments are reported as escaping root`() {
        val root = storageRoot()

        assertEquals(
            SafRealPath.Failure.PATH_ESCAPES_ROOT,
            resolve(documentId = "primary:Download/../../etc", storageRoot = root.absolutePath).failure
        )
        assertEquals(
            SafRealPath.Failure.PATH_ESCAPES_ROOT,
            resolve(documentId = "primary:Download//x", storageRoot = root.absolutePath).failure
        )
    }

    @Test
    fun `unreadable directory is reported as not readable not escaping`() {
        val root = storageRoot()
        File(root, "Android/data").mkdirs()

        // 关键区分：路径完全合法、只是被 FUSE 拒读。若误报成 PATH_ESCAPES_ROOT，
        // 真机上会引导人去查软链，而实际该做的是换目录。
        assertEquals(
            SafRealPath.Failure.NOT_READABLE,
            resolve(
                documentId = "primary:Android/data",
                storageRoot = root.absolutePath,
                readable = { false }
            ).failure
        )
    }

    @Test
    fun `resolve and realPath agree on every rejection`() {
        val root = storageRoot()
        val cases = listOf(
            Triple(authority, "primary:Download/../../etc", root.absolutePath),
            Triple("com.google.android.apps.docs.storage", "primary:Download", root.absolutePath),
            Triple(authority, "Download", root.absolutePath),
            Triple(authority, ":Download", root.absolutePath),
            Triple(authority, "../data/local:tmp", root.absolutePath),
            Triple(authority, "primary:Download", null as String?)
        )
        for ((auth, id, storage) in cases) {
            val wrapped = SafRealPath.realPath(auth, id, storage)
            val resolved = SafRealPath.resolve(auth, id, storage)
            assertEquals("realPath 与 resolve 判定不一致：id=$id", wrapped, resolved.path)
            // 这些用例全部是拒绝路径，必须带回原因，否则真机上仍无法定位
            assertNotNull("拒绝时必须带回原因：id=$id", resolved.failure)
        }
    }
}
