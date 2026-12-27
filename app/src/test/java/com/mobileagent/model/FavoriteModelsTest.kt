package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** 常用模型收藏的解析 / 编码 / 切换纯函数（1.23.74 竞态修复的边界覆盖）。 */
class FavoriteModelsTest {

    @Test
    fun `decode 空值与空串都得到空列表`() {
        assertEquals(emptyList<String>(), FavoriteModels.decode(null))
        assertEquals(emptyList<String>(), FavoriteModels.decode(""))
        assertEquals(emptyList<String>(), FavoriteModels.decode("   "))
        assertEquals(emptyList<String>(), FavoriteModels.decode(",,,"))
    }

    @Test
    fun `decode 去首尾空白并丢空项`() {
        assertEquals(
            listOf("openai|gpt-4o", "deepseek|deepseek-chat"),
            FavoriteModels.decode(" openai|gpt-4o , deepseek|deepseek-chat ,, ")
        )
    }

    @Test
    fun `encode 与 decode 往返一致`() {
        val ids = listOf("provider-a|model-1", "provider-b|model-2")
        val raw = FavoriteModels.encode(ids)
        assertEquals("provider-a|model-1,provider-b|model-2", raw)
        assertEquals(ids, FavoriteModels.decode(raw))
    }

    @Test
    fun `toggle 不存在则追加并保持既有顺序`() {
        assertEquals(listOf("a", "b"), FavoriteModels.toggle(listOf("a"), "b"))
        assertEquals(listOf("b", "a", "c"), FavoriteModels.toggle(listOf("b", "a"), "c"))
    }

    @Test
    fun `toggle 已存在则移除`() {
        assertEquals(listOf("b"), FavoriteModels.toggle(listOf("a", "b"), "a"))
        assertEquals(emptyList<String>(), FavoriteModels.toggle(listOf("a"), "a"))
    }

    @Test
    fun `toggle 同一 id 连点两次回到原值`() {
        val once = FavoriteModels.toggle(emptyList(), "x|y")
        val twice = FavoriteModels.toggle(once, "x|y")
        assertEquals(listOf("x|y"), once)
        assertEquals(emptyList<String>(), twice)
    }

    @Test
    fun `toggle 空 id 不写脏数据`() {
        val ids = listOf("a")
        assertEquals(ids, FavoriteModels.toggle(ids, ""))
        assertEquals(ids, FavoriteModels.toggle(ids, "   "))
    }

    @Test
    fun `toggle 对带空白的 id 先 trim 再匹配`() {
        assertEquals(listOf("b"), FavoriteModels.toggle(listOf("a", "b"), " a "))
        assertEquals(listOf("a", "b"), FavoriteModels.toggle(listOf("a"), " b "))
    }

    @Test
    fun `toggle 不引入重复项`() {
        val ids = listOf("a", "b")
        val after = FavoriteModels.toggle(ids, "c")
        assertEquals(after.size, after.distinct().size)
    }
}