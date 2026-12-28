package com.mobileagent.agent.tools

import com.mobileagent.agent.ToolSchemaGroups
import com.mobileagent.data.workspace.InternalWorkspace
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.data.workspace.copyStreamCapped
import com.mobileagent.model.Attachment
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile

class AttachAndShareFileToolTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun attachFile_zeroCopiesInternalWorkspaceVideoAndSetsVideoKind() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val wsRoot = File(filesDir, "workspaces/demo").apply { mkdirs() }
        val attachmentsDir = File(filesDir, "attachments").apply { mkdirs() }
        val video = File(wsRoot, "videos/demo.mp4").apply {
            parentFile?.mkdirs()
            RandomAccessFile(this, "rw").use { it.setLength(18L * 1024L * 1024L) }
        }
        val ws = InternalWorkspace(wsRoot, "demo")
        val tool = AttachFileTool(workspaceResolver = { ws }, attachmentsDir = attachmentsDir)

        val result = tool.invoke(buildJsonObject { put("path", "videos/demo.mp4") })

        assertFalse("expected ok: ${result.text}", result.isError)
        assertEquals(1, result.attachments.size)
        val att = result.attachments.single()
        assertEquals(video.canonicalPath, File(att.path).canonicalPath)
        assertEquals("demo.mp4", att.name)
        assertEquals("video/mp4", att.mime)
        assertEquals(Attachment.KIND_VIDEO, att.kind)
        // 内部工作区应零拷贝复用，不往 attachmentsDir 写冗余副本
        assertEquals(0, attachmentsDir.listFiles()?.size ?: 0)
    }

    @Test
    fun attachFile_infersImageAndDocumentKinds() = runBlocking {
        val filesDir = tempFolder.newFolder("files_kinds")
        val wsRoot = File(filesDir, "workspace").apply { mkdirs() }
        val attachmentsDir = File(filesDir, "attachments").apply { mkdirs() }
        File(wsRoot, "preview.gif").writeBytes(byteArrayOf(0x47, 0x49, 0x46))
        File(wsRoot, "report.pdf").writeBytes(byteArrayOf(0x25, 0x50, 0x44, 0x46))

        val ws = InternalWorkspace(wsRoot, "default")
        val tool = AttachFileTool(workspaceResolver = { ws }, attachmentsDir = attachmentsDir)

        val gifRes = tool.invoke(buildJsonObject { put("path", "preview.gif") })
        assertFalse(gifRes.isError)
        assertEquals(Attachment.KIND_IMAGE, gifRes.attachments.single().kind)
        assertEquals("image/gif", gifRes.attachments.single().mime)

        val pdfRes = tool.invoke(buildJsonObject { put("path", "report.pdf") })
        assertFalse(pdfRes.isError)
        assertEquals(Attachment.KIND_OTHER, pdfRes.attachments.single().kind)
        assertEquals("application/pdf", pdfRes.attachments.single().mime)
    }

    @Test
    fun attachFile_streamsSafWorkspaceFileIntoAttachmentsDir() = runBlocking {
        val filesDir = tempFolder.newFolder("files_saf")
        val attachmentsDir = File(filesDir, "attachments").apply { mkdirs() }
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val safStub = object : Workspace {
            override val displayName = "SAF"
            override val writable = true
            override fun list(relativePath: String) = Result.success(emptyList<Workspace.Entry>())
            override fun read(relativePath: String) = Result.failure<String>(UnsupportedOperationException())
            override fun readBytes(relativePath: String) = Result.failure<ByteArray>(UnsupportedOperationException())
            override fun write(relativePath: String, content: String) = Result.success(Unit)
            override fun writeBytes(relativePath: String, bytes: ByteArray) = Result.success(Unit)
            override fun createDir(relativePath: String) = Result.success(Unit)
            override fun delete(relativePath: String) = Result.success(Unit)
            override fun localPath(relativePath: String): String? = null
            override fun copyTo(relativePath: String, target: File, maxBytes: Long): Result<Long> = runCatching {
                copyStreamCapped(ByteArrayInputStream(payload), target, relativePath, maxBytes)
            }
        }
        val tool = AttachFileTool(workspaceResolver = { safStub }, attachmentsDir = attachmentsDir)

        val result = tool.invoke(buildJsonObject { put("path", "clip.mp4") })

        assertFalse(result.isError)
        val att = result.attachments.single()
        val copied = File(att.path)
        assertTrue(copied.isFile)
        assertEquals(attachmentsDir.canonicalPath, copied.parentFile?.canonicalPath)
        assertEquals(payload.size.toLong(), copied.length())
        assertEquals(Attachment.KIND_VIDEO, att.kind)
    }

    @Test
    fun attachFile_rejectsTraversalAndOversize() = runBlocking {
        val filesDir = tempFolder.newFolder("files_err")
        val wsRoot = File(filesDir, "workspace").apply { mkdirs() }
        val attachmentsDir = File(filesDir, "attachments").apply { mkdirs() }
        File(wsRoot, "big.mp4").writeBytes(ByteArray(2048))

        val ws = InternalWorkspace(wsRoot, "default")
        val tool = AttachFileTool(
            workspaceResolver = { ws },
            attachmentsDir = attachmentsDir,
            maxBytes = 512L
        )

        val traversal = tool.invoke(buildJsonObject { put("path", "../evil.mp4") })
        assertTrue(traversal.isError)
        assertTrue(traversal.attachments.isEmpty())

        val oversize = tool.invoke(buildJsonObject { put("path", "big.mp4") })
        assertTrue(oversize.isError)
        assertTrue(oversize.attachments.isEmpty())
    }

    @Test
    fun prepareSharedFile_handles18MbFileAndCleansUpOnFailure() {
        val wsRoot = tempFolder.newFolder("ws_share")
        val sharedRoot = tempFolder.newFolder("shared_cache")
        val eighteenMb = 18L * 1024L * 1024L
        val video = File(wsRoot, "final.mp4")
        RandomAccessFile(video, "rw").use { it.setLength(eighteenMb) }

        val ws = InternalWorkspace(wsRoot, "share")
        val prepared = prepareSharedFile(ws, "final.mp4", sharedRoot, MAX_SHARE_BYTES).getOrThrow()
        assertEquals(eighteenMb, prepared.sizeBytes)
        assertEquals(eighteenMb, prepared.file.length())
        assertEquals("final.mp4", prepared.file.name)

        // 超出上限时应失败且清理临时子目录
        val beforeCount = sharedRoot.listFiles()?.size ?: 0
        val rejected = prepareSharedFile(ws, "final.mp4", sharedRoot, maxBytes = 1024L)
        assertTrue(rejected.isFailure)
        assertEquals(beforeCount, sharedRoot.listFiles()?.size ?: 0)
    }

    @Test
    fun attachFileTool_isInCoreSchemaGroup() {
        assertEquals(ToolSchemaGroups.GROUP_CORE, ToolSchemaGroups.groupOf("attach_file"))
    }
}
