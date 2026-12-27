package com.mobileagent.data.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [Workspace.realPath] 与 [directoryOr] 的接缝。
 *
 * 这两者是「工作区能否被 proot 挂进 /workspace」的唯一判据：判错会让终端与 run_shell
 * 看到不同目录（一个挂 A、一个挂 B），比直接不可用更难排查。
 */
class WorkspaceRealPathTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `internal workspace reports canonical root as real path`() {
        val root = tmp.newFolder("ws")
        val sut = InternalWorkspace(root)

        assertEquals(root.canonicalPath, sut.realPath())
    }

    @Test
    fun `internal workspace local path resolves inside root`() {
        val root = tmp.newFolder("ws")
        val sut = InternalWorkspace(root)
        sut.createDir("sub").getOrThrow()

        assertEquals(
            File(root, "sub").canonicalPath,
            sut.localPath("sub")
        )
    }

    @Test
    fun `directoryOr prefers real path`() {
        val root = tmp.newFolder("ws")
        val fallback = File(root, "fallback")

        assertEquals(File(root.canonicalPath), InternalWorkspace(root).directoryOr(fallback))
    }

    @Test
    fun `directoryOr falls back when real path is unavailable`() {
        val fallback = tmp.newFolder("fallback")

        // 模拟 SAF 反解不出（云盘 / 第三方选择器）：realPath() 为 null
        assertEquals(fallback, NoRealPathWorkspace().directoryOr(fallback))
    }

    @Test
    fun `workspace without real path keeps local path null`() {
        assertNull(NoRealPathWorkspace().realPath())
    }

    @Test
    fun `diagnostic defaults to null when nothing to explain`() {
        // 内置工作区总有真实路径，没有需要解释的失败；默认实现必须是 null，
        // 否则 ShellTool 会把一句无意义的「原因：」拼进正常错误里。
        assertNull(InternalWorkspace(tmp.newFolder("ws")).realPathDiagnostic())

        // 接口默认实现同样是 null：不为「有路径的实现」强加诊断义务
        assertNull(NoRealPathWorkspace().realPathDiagnostic())
    }

    /** 只有 SAF 才会出现「拿不到真实路径」；这里用最小实现复现该契约。 */
    private class NoRealPathWorkspace : Workspace {
        override val displayName: String = "外部目录"
        override val writable: Boolean = false

        override fun list(relativePath: String) = Result.success(emptyList<Workspace.Entry>())
        override fun read(relativePath: String) = Result.failure<String>(UnsupportedOperationException())
        override fun readBytes(relativePath: String) = Result.failure<ByteArray>(UnsupportedOperationException())
        override fun write(relativePath: String, content: String) = Result.failure<Unit>(UnsupportedOperationException())
        override fun writeBytes(relativePath: String, bytes: ByteArray) = Result.failure<Unit>(UnsupportedOperationException())
        override fun createDir(relativePath: String) = Result.failure<Unit>(UnsupportedOperationException())
        override fun delete(relativePath: String) = Result.failure<Unit>(UnsupportedOperationException())
    }
}
