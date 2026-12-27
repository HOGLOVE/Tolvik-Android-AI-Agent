package com.mobileagent.ui.workspace

import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.StoredWorkspace
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceOptionsTest {

    private val locals = listOf(LocalWorkspace(id = "w1", name = "笔记", dirName = "ws_w1"))
    private val externals = listOf(StoredWorkspace(uri = "content://tree/a", name = "文档"))

    @Test
    fun `internal comes first then locals then externals`() {
        val options = buildWorkspaceOptions("内置目录", locals, externals)
        assertEquals(listOf("local:", "local:w1", "content://tree/a"), options.map { it.binding })
        assertEquals(listOf("内置目录", "笔记", "文档"), options.map { it.name })
        assertEquals(listOf(true, true, false), options.map { it.isLocal })
    }

    @Test
    fun `without locals and externals keeps internal only`() {
        val options = buildWorkspaceOptions("内置目录", emptyList(), emptyList())
        assertEquals(1, options.size)
        assertEquals("local:", options.single().binding)
    }

    @Test
    fun `active binding prefers external then local then internal`() {
        assertEquals("content://tree/a", activeWorkspaceBinding("content://tree/a", "w1"))
        assertEquals("local:w1", activeWorkspaceBinding("", "w1"))
        assertEquals("local:", activeWorkspaceBinding("", ""))
    }
}
