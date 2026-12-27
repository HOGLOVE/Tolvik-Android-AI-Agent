package com.mobileagent.util

import com.mobileagent.model.Attachment
import com.mobileagent.model.encodeAttachments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AttachmentCleanerTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun file(parent: File, name: String, bytes: Int): File =
        File(parent, name).apply { parentFile?.mkdirs(); writeBytes(ByteArray(bytes) { 1 }) }

    private fun json(vararg paths: String): String =
        encodeAttachments(paths.map { Attachment(it, it.substringAfterLast('/'), "image/png", Attachment.KIND_IMAGE) })!!

    @Test
    fun collectsReferencesFromAllMessages() {
        val refs = AttachmentCleaner.referencedPaths(
            listOf(json("/a/attachments/u1_p.png", "/a/attachments/u2_q.png"), null, "", json("/a/attachments/u3_r.png"))
        )

        assertEquals(setOf("/a/attachments/u1_p.png", "/a/attachments/u2_q.png", "/a/attachments/u3_r.png"), refs)
    }

    @Test
    fun malformedJsonIsSkippedNotFatal() {
        val refs = AttachmentCleaner.referencedPaths(listOf("not-json{", json("/a/attachments/keep.png")))

        assertEquals(setOf("/a/attachments/keep.png"), refs)
    }

    @Test
    fun orphansKeepsReferencedDeletesRest() {
        val dir = folder.newFolder("attachments")
        val keep = file(dir, "uuid1_keep.png", 100)
        val orphan = file(dir, "uuid2_orphan.png", 40).apply { setLastModified(1_000L) }
        val keepOld = keep.apply { setLastModified(1_000L) }

        val result = AttachmentCleaner.orphans(
            AttachmentCleaner.filesIn(dir),
            setOf(keepOld.absolutePath),
            now = 10_000_000L
        )

        assertEquals(listOf(orphan), result)
    }

    @Test
    fun freshFilesAreNeverDeleted() {
        // 刚选好、还没点发送的附件没有任何消息引用，但绝不是垃圾
        val dir = folder.newFolder("attachments")
        val fresh = file(dir, "uuid_fresh.png", 10)

        val result = AttachmentCleaner.orphans(
            AttachmentCleaner.filesIn(dir),
            setOf("/elsewhere/other.png"),
            now = fresh.lastModified() + 1000L
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun oldUnreferencedFileIsOrphan() {
        val dir = folder.newFolder("attachments")
        val old = file(dir, "uuid_old.png", 10).apply { setLastModified(1_000L) }

        val result = AttachmentCleaner.orphans(
            AttachmentCleaner.filesIn(dir),
            setOf("/elsewhere/other.png"),
            now = 10_000_000L
        )

        assertEquals(listOf(old), result)
    }

    @Test
    fun matchesByFileNameWhenPathPrefixDiffers() {
        // 换 ROM / 迁移后绝对路径前缀可能不同，文件名兜底避免把在用附件当孤儿删掉
        val dir = folder.newFolder("attachments")
        val keep = file(dir, "uuid1_keep.png", 10).apply { setLastModified(1_000L) }

        val result = AttachmentCleaner.orphans(
            AttachmentCleaner.filesIn(dir),
            setOf("/data/user/0/other.pkg/files/attachments/uuid1_keep.png"),
            now = 10_000_000L
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun emptyReferenceSetDeletesNothing() {
        // 引用集合为空通常意味着读取失败，此时绝不能删光整个附件目录
        val dir = folder.newFolder("attachments")
        file(dir, "uuid1_a.png", 10).apply { setLastModified(1_000L) }

        assertTrue(
            AttachmentCleaner.orphans(AttachmentCleaner.filesIn(dir), emptySet(), now = 10_000_000L).isEmpty()
        )
    }

    @Test
    fun deleteReturnsActualFreedBytes() {
        val dir = folder.newFolder("attachments")
        val a = file(dir, "orphan_a.png", 60)
        val b = file(dir, "orphan_b.png", 40)

        assertEquals(100L, AttachmentCleaner.delete(listOf(a, b)))
        assertFalse(a.exists())
        assertFalse(b.exists())
        assertEquals(0L, AttachmentCleaner.delete(listOf(a, b)))
    }

    @Test
    fun nestedAndMissingDirHandled() {
        val dir = folder.newFolder("attachments")
        file(dir, "sub/orphan.png", 25)

        assertEquals(1, AttachmentCleaner.filesIn(dir).size)
        assertEquals(0, AttachmentCleaner.filesIn(File(folder.root, "nope")).size)
        assertEquals(0, AttachmentCleaner.filesIn(null).size)
        assertEquals(25L, AttachmentCleaner.totalBytes(AttachmentCleaner.filesIn(dir)))
    }
}
