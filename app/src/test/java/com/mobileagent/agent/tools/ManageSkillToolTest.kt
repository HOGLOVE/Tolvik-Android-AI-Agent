package com.mobileagent.agent.tools

import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillOrigin
import com.mobileagent.model.SkillResource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageSkillToolTest {

    private class FakeBackend(initial: List<SkillConfig> = emptyList()) : SkillManagementBackend {
        val items = initial.toMutableList()
        var nextId = 100

        override fun allSkills(): List<SkillConfig> = items.toList()

        override suspend fun saveSkillWithResources(skill: SkillConfig): Result<SkillConfig> {
            val idx = items.indexOfFirst { it.id == skill.id }
            if (idx >= 0) items[idx] = skill else items += skill
            return Result.success(skill)
        }

        override suspend fun setSkillEnabled(skill: SkillConfig, enabled: Boolean) {
            val idx = items.indexOfFirst { it.id == skill.id }
            if (idx >= 0) items[idx] = skill.copy(enabled = enabled)
        }

        override suspend fun deleteSkill(id: String) {
            items.removeAll { it.id == id }
        }

        override suspend fun duplicateSkillAsLocal(id: String): SkillConfig? {
            val src = items.firstOrNull { it.id == id } ?: return null
            val copy = src.copy(
                id = "copy-${nextId++}",
                name = "${src.name} (副本)",
                origin = SkillOrigin.LOCAL
            )
            items += copy
            return copy
        }
    }

    @Test
    fun `needsConfirmation 仅对存在且可删目标的 delete 为 true`() = runBlocking {
        val backend = FakeBackend(
            listOf(
                SkillConfig(id = "s-local", name = "local-skill", origin = SkillOrigin.LOCAL),
                SkillConfig(id = "s-ro", name = "bundled-skill", origin = SkillOrigin.BUNDLED)
            )
        )
        val tool = ManageSkillTool(backend)
        assertTrue(tool.confirmPerCall)
        assertTrue(
            tool.needsConfirmation(
                buildJsonObject {
                    put("action", JsonPrimitive("delete"))
                    put("name", JsonPrimitive("local-skill"))
                }
            )
        )
        assertFalse(
            "只读技能不应弹确认卡",
            tool.needsConfirmation(
                buildJsonObject {
                    put("action", JsonPrimitive("delete"))
                    put("name", JsonPrimitive("bundled-skill"))
                }
            )
        )
        assertFalse(
            "不存在的技能不应弹确认卡",
            tool.needsConfirmation(
                buildJsonObject {
                    put("action", JsonPrimitive("delete"))
                    put("name", JsonPrimitive("missing"))
                }
            )
        )
        assertFalse(tool.needsConfirmation(buildJsonObject { put("action", JsonPrimitive("create")) }))
        assertFalse(tool.needsConfirmation(buildJsonObject { put("action", JsonPrimitive("update")) }))
        assertFalse(tool.needsConfirmation(buildJsonObject { put("action", JsonPrimitive("set_enabled")) }))
        assertFalse(tool.needsConfirmation(buildJsonObject { put("action", JsonPrimitive("duplicate")) }))
    }

    @Test
    fun `create 创建本地技能并保存附属脚本`() = runBlocking {
        val backend = FakeBackend()
        val tool = ManageSkillTool(backend)
        val res = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("create"))
                put("name", JsonPrimitive("git-check"))
                put("description", JsonPrimitive("提交前检查"))
                put("content", JsonPrimitive("运行 scripts/check.sh"))
                put(
                    "resources",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("path", JsonPrimitive("scripts/check.sh"))
                                put("content", JsonPrimitive("echo ok"))
                            }
                        )
                    )
                )
            }
        )
        assertFalse(res.isError)
        assertEquals(1, backend.items.size)
        val saved = backend.items.single()
        assertEquals("git-check", saved.name)
        assertEquals(SkillOrigin.LOCAL, saved.origin)
        assertEquals(1, saved.resources.size)
        assertEquals("scripts/check.sh", saved.resources.single().path)
    }

    @Test
    fun `update 拒绝修改只读内置或插件分发技能并提示 duplicate`() = runBlocking {
        val backend = FakeBackend(
            listOf(
                SkillConfig(
                    id = "s-ro",
                    name = "bundled-skill",
                    content = "orig",
                    origin = SkillOrigin.BUNDLED
                )
            )
        )
        val tool = ManageSkillTool(backend)
        val res = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("update"))
                put("name", JsonPrimitive("bundled-skill"))
                put("content", JsonPrimitive("modified"))
            }
        )
        assertTrue(res.isError)
        assertTrue(res.text.contains("duplicate"))
        assertEquals("orig", backend.items.single().content)
    }

    @Test
    fun `duplicate 可将只读技能复制为本地可编辑副本`() = runBlocking {
        val backend = FakeBackend(
            listOf(
                SkillConfig(
                    id = "s-plugin",
                    name = "plugin-skill",
                    content = "body",
                    origin = SkillOrigin.PLUGIN
                )
            )
        )
        val tool = ManageSkillTool(backend)
        val res = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("duplicate"))
                put("name", JsonPrimitive("plugin-skill"))
            }
        )
        assertFalse(res.isError)
        assertEquals(2, backend.items.size)
        assertEquals(SkillOrigin.LOCAL, backend.items[1].origin)
    }

    @Test
    fun `delete 与 preview 正常工作`() = runBlocking {
        val backend = FakeBackend(
            listOf(
                SkillConfig(
                    id = "s1",
                    name = "my-skill",
                    content = "body",
                    resources = listOf(SkillResource("a.sh", "echo 1"))
                )
            )
        )
        val tool = ManageSkillTool(backend)
        val preview = tool.preview(
            buildJsonObject {
                put("action", JsonPrimitive("delete"))
                put("name", JsonPrimitive("my-skill"))
            }
        )
        assertNotNull(preview)
        assertTrue(preview!!.contains("my-skill"))
        assertTrue(preview.contains("1"))

        assertNull(
            tool.preview(
                buildJsonObject {
                    put("action", JsonPrimitive("set_enabled"))
                    put("name", JsonPrimitive("my-skill"))
                    put("enabled", JsonPrimitive(false))
                }
            )
        )

        val del = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("delete"))
                put("name", JsonPrimitive("my-skill"))
            }
        )
        assertFalse(del.isError)
        assertTrue(backend.items.isEmpty())
    }

    @Test
    fun `update 拒绝将正文清空`() = runBlocking {
        val backend = FakeBackend(listOf(SkillConfig(id = "s1", name = "demo", content = "keep")))
        val tool = ManageSkillTool(backend)
        val res = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("update"))
                put("name", JsonPrimitive("demo"))
                put("content", JsonPrimitive("   "))
            }
        )
        assertTrue(res.isError)
        assertEquals("keep", backend.items.single().content)
    }
}
