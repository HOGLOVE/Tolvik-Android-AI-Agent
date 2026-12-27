package com.mobileagent.data.db

import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.SESSION_KIND_USER
import com.mobileagent.model.SessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 会话种类（DB v37）的纯 JVM 断言（1.23.108，批次 B-2）。
 *
 * 真实 SQLite 上的迁移行为由 [MigrationSqliteTest] 覆盖（它按
 * `AGENT_DATABASE_VERSION` 跑全链并与 schema JSON 比对）。这里只钉住两件
 * 容易在重构中失守的事：
 *
 * 1. **默认值必须是 `user`**——既有行升级后全部落进用户会话，抽屉内容不变。
 *    写成 subagent 会让所有老会话从抽屉里消失（用户视角=数据丢失）。
 * 2. **两个常量的字面值不能相同**——同值的话过滤条件会同时命中/排除两类会话。
 */
class SessionKindTest {

    @Test
    fun `SessionEntity 默认 kind 是用户会话`() {
        val session = SessionEntity(title = "t", createdAt = 1L, updatedAt = 1L)
        assertEquals(SESSION_KIND_USER, session.kind)
    }

    @Test
    fun `显式构造可标记为子代理会话`() {
        val session = SessionEntity(
            title = "子代理", createdAt = 0L, updatedAt = 0L, kind = SESSION_KIND_SUBAGENT
        )
        assertEquals(SESSION_KIND_SUBAGENT, session.kind)
    }

    @Test
    fun `两种会话的字面值必须不同`() {
        assertNotEquals(SESSION_KIND_USER, SESSION_KIND_SUBAGENT)
    }

    @Test
    fun `子代理会话不会被误判为用户会话`() {
        val sub = SessionEntity(
            title = "子代理", createdAt = 0L, updatedAt = 0L, kind = SESSION_KIND_SUBAGENT
        )
        // 抽屉查询用 kind = 'user' 过滤，这里等价验证
        assertEquals(false, sub.kind == SESSION_KIND_USER)
    }

    // ------------------------------- 父会话归属（DB v38，批次 B-4）

    @Test
    fun `parentSessionId 默认是 null 表示用户主会话`() {
        // 既有行升级后 parentSessionId 补成 NULL，语义就是「不属于任何父会话」。
        // 若迁移写成 DEFAULT 0，所有老会话都会看起来挂在 id=0 名下，删 0 号会话时被连带删掉。
        val session = SessionEntity(title = "t", createdAt = 1L, updatedAt = 1L)
        assertNull(session.parentSessionId)
    }

    @Test
    fun `子代理会话可以记录父会话归属`() {
        val sub = SessionEntity(
            title = "子代理", createdAt = 0L, updatedAt = 0L,
            kind = SESSION_KIND_SUBAGENT, parentSessionId = 42L
        )
        assertEquals(42L, sub.parentSessionId)
        // kind 与 parentSessionId 是两件事：前者说「这是子代理会话」，
        // 后者说「属于哪次对话」。只有 kind 的话，删父会话无法反查子会话。
        assertEquals(SESSION_KIND_SUBAGENT, sub.kind)
    }
}
