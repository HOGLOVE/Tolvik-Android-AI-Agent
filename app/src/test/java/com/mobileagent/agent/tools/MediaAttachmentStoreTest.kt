package com.mobileagent.agent.tools

import com.mobileagent.data.workspace.Workspace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MediaAttachmentStoreTest {

    private class StubWorkspace(private val resolvedLocal: String?) : Workspace {
        override val workspaceKey: String = "stub"
        override val displayName: String = "stub"
        override val writable: Boolean = true
        override fun list(relativePath: String) = Result.success(emptyList<Workspace.Entry>())
        override fun read(relativePath: String) = Result.failure<String>(UnsupportedOperationException())
        override fun readBytes(relativePath: String) = Result.failure<ByteArray>(UnsupportedOperationException())
        override fun write(relativePath: String, content: String) = Result.success(Unit)
        override fun writeBytes(relativePath: String, bytes: ByteArray) = Result.success(Unit)
        override fun createDir(relativePath: String) = Result.success(Unit)
        override fun delete(relativePath: String) = Result.success(Unit)
        override fun localPath(relativePath: String): String? = resolvedLocal
    }

    @Test
    fun reusesInternalWorkspaceFileWithoutCopying() {
        val fakeFilesDir = Files.createTempDirectory("tolvik_files_").toFile()
        try {
            val wsDir = File(fakeFilesDir, "workspace/images").apply { mkdirs() }
            val imgFile = File(wsDir, "1-100.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val attachmentsDir = File(fakeFilesDir, "attachments")

            val resolved = resolveChatMediaAttachmentPath(
                workspace = StubWorkspace(imgFile.absolutePath),
                relativePath = "images/1-100.png",
                bytes = byteArrayOf(1, 2, 3),
                attachmentsDir = attachmentsDir
            )
            assertEquals(imgFile.canonicalPath, resolved)
            assertTrue("不应在 attachmentsDir 里额外复制", !attachmentsDir.exists() || attachmentsDir.listFiles().isNullOrEmpty())
        } finally {
            fakeFilesDir.deleteRecursively()
        }
    }

    @Test
    fun copiesToAttachmentsDirWhenWorkspaceIsSafOrExternal() {
        val fakeFilesDir = Files.createTempDirectory("tolvik_files_").toFile()
        val externalDir = Files.createTempDirectory("tolvik_ext_").toFile()
        try {
            val attachmentsDir = File(fakeFilesDir, "attachments")
            val payload = byteArrayOf(10, 20, 30, 40)

            // SAF 无法反解路径（localPath == null）
            val fromNull = resolveChatMediaAttachmentPath(
                workspace = StubWorkspace(null),
                relativePath = "videos/1-200.mp4",
                bytes = payload,
                attachmentsDir = attachmentsDir
            )
            assertNotNull(fromNull)
            val copied1 = File(fromNull!!)
            assertTrue(copied1.isFile)
            assertTrue(copied1.absolutePath.startsWith(attachmentsDir.absolutePath))
            assertEquals(payload.toList(), copied1.readBytes().toList())

            // SAF 反解到外部存储（不在 filesDir 内）
            val extFile = File(externalDir, "1-300.mp4").apply { writeBytes(payload) }
            val fromExternal = resolveChatMediaAttachmentPath(
                workspace = StubWorkspace(extFile.absolutePath),
                relativePath = "videos/1-300.mp4",
                bytes = payload,
                attachmentsDir = attachmentsDir
            )
            assertNotNull(fromExternal)
            val copied2 = File(fromExternal!!)
            assertTrue(copied2.isFile)
            assertTrue(copied2.absolutePath.startsWith(attachmentsDir.absolutePath))
        } finally {
            fakeFilesDir.deleteRecursively()
            externalDir.deleteRecursively()
        }
    }
}
