package com.mobileagent.data.workspace

import com.mobileagent.model.LocalWorkspace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceBindingTest {

    // ---- parseWorkspaceBinding ----

    @Test
    fun `blank string parses as internal`() {
        assertEquals(WorkspaceBinding.Internal, parseWorkspaceBinding(""))
        assertEquals(WorkspaceBinding.Internal, parseWorkspaceBinding("   "))
    }

    @Test
    fun `local prefix without id parses as internal`() {
        assertEquals(WorkspaceBinding.Internal, parseWorkspaceBinding("local:"))
    }

    @Test
    fun `local prefix with id parses as local workspace`() {
        assertEquals(WorkspaceBinding.Local("wabc123"), parseWorkspaceBinding("local:wabc123"))
    }

    @Test
    fun `local prefix with blank id parses as internal`() {
        assertEquals(WorkspaceBinding.Internal, parseWorkspaceBinding("local:  "))
    }

    @Test
    fun `content and file uris keep external semantics`() {
        val tree = "content://com.android.externalstorage.documents/tree/primary%3Awork"
        assertEquals(WorkspaceBinding.External(tree), parseWorkspaceBinding(tree))
        assertEquals(WorkspaceBinding.External("file:///sdcard/notes"), parseWorkspaceBinding("file:///sdcard/notes"))
    }

    @Test
    fun `similar prefix is not treated as local`() {
        assertEquals(WorkspaceBinding.External("localx:1"), parseWorkspaceBinding("localx:1"))
    }

    // ---- canonicalWorkspaceBinding ----

    @Test
    fun `canonical form maps both internal spellings to local prefix`() {
        assertEquals(LOCAL_WORKSPACE_BINDING_PREFIX, canonicalWorkspaceBinding(""))
        assertEquals(LOCAL_WORKSPACE_BINDING_PREFIX, canonicalWorkspaceBinding("local:"))
    }

    @Test
    fun `canonical form keeps local id and external uri`() {
        assertEquals("local:w1", canonicalWorkspaceBinding("local:w1"))
        assertEquals("content://x", canonicalWorkspaceBinding("content://x"))
    }

    // ---- resolveLocalWorkspaceBinding ----

    private val locals = listOf(
        LocalWorkspace(id = "w1", name = "笔记", dirName = "ws_w1"),
        LocalWorkspace(id = "w2", name = "代码", dirName = "ws_w2")
    )

    @Test
    fun `resolves existing local id to entry`() {
        assertEquals(locals[1], resolveLocalWorkspaceBinding("local:w2", locals))
    }

    @Test
    fun `unknown local id resolves to null`() {
        assertNull(resolveLocalWorkspaceBinding("local:wnope", locals))
    }

    @Test
    fun `deleted local id resolves to null`() {
        val afterDeletion = locals.filterNot { it.id == "w1" }
        assertNull(resolveLocalWorkspaceBinding("local:w1", afterDeletion))
    }

    @Test
    fun `internal and external bindings are not local entries`() {
        assertNull(resolveLocalWorkspaceBinding("", locals))
        assertNull(resolveLocalWorkspaceBinding("local:", locals))
        assertNull(resolveLocalWorkspaceBinding("content://x", locals))
    }
}
