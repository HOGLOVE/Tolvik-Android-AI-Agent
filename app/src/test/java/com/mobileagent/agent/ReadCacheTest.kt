package com.mobileagent.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ReadCache 与 readCacheKey 的失效语义。
 *
 * 1.23.95 起技能正文（skill 的 load）也进读缓存，这里补上它的键规则与失效路径：
 * 键的第 [1] 段对 skill 来说是技能名而不是路径，[ReadCache.invalidateByWrite]
 * 按路径前缀匹配认不出，必须由 [ReadCache.invalidateSkill] 专门处理。
 */
class ReadCacheTest {

    private fun args(vararg pairs: Pair<String, Any?>): JsonObject =
        JsonObject(pairs.filter { it.second != null }.associate { (k, v) ->
            k to when (v) {
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        })

    private fun skillArgs(action: String, name: String? = null, offset: Int? = null): JsonObject =
        args("action" to action, "name" to name, "offset" to offset)

    // ---------- readCacheKey：skill ----------

    /** 不同 offset 是两次不同的下发，键必须不同——否则续读会被当成重复读吃掉。 */
    @Test
    fun `skill 的 offset 不同则键不同`() {
        val head = readCacheKey("skill", skillArgs("load", "a", 0))
        val tail = readCacheKey("skill", skillArgs("load", "a", 16_000))
        assertNotNull(head)
        assertNotNull(tail)
        assertNotEquals("offset 必须入键，否则截断后永远读不到后文", head, tail)
    }

    /** 不同技能名键不同，不能互相顶掉。 */
    @Test
    fun `skill 不同技能名键不同`() {
        val a = readCacheKey("skill", skillArgs("load", "a"))
        val b = readCacheKey("skill", skillArgs("load", "b"))
        assertNotEquals(a, b)
    }

    /** list 是轻量目录，每次现取更安全，不登记缓存。 */
    @Test
    fun `skill 的 list 不登记缓存`() {
        assertNull(readCacheKey("skill", skillArgs("list")))
        assertNull(readCacheKey("skill", skillArgs("list", "a")))
    }

    /** action 缺省按 list 处理，同样不登记。 */
    @Test
    fun `skill 缺省 action 不登记缓存`() {
        assertNull(readCacheKey("skill", args("name" to "a")))
    }

    /** load 但没给名字，键无从构造。 */
    @Test
    fun `skill load 缺名字不登记缓存`() {
        assertNull(readCacheKey("skill", skillArgs("load", name = null)))
        assertNull(readCacheKey("skill", skillArgs("load", name = "   ")))
    }

    /** 同名同 offset 的键必须稳定，否则缓存永远不命中。 */
    @Test
    fun `skill 同名同 offset 键稳定`() {
        val first = readCacheKey("skill", skillArgs("load", "a", 0))
        val second = readCacheKey("skill", skillArgs("load", "a", 0))
        assertEquals(first, second)
    }

    @Test
    fun `skill 纳入可缓存工具`() {
        assertTrue(isReadCacheableTool("skill"))
        assertTrue(isReadCacheableTool("read_file"))
        assertTrue(isReadCacheableTool("search"))
        assertFalse(isReadCacheableTool("write_file"))
    }

    // ---------- ReadCache 行为 ----------

    @Test
    fun `已下发过的 skill 再次调用被识别为重复`() {
        val cache = ReadCache()
        val a = skillArgs("load", "a", 0)
        assertFalse(cache.alreadyDelivered("skill", a))
        cache.markDelivered("skill", a)
        assertTrue(cache.alreadyDelivered("skill", a))
        // 换 offset 是新的下发，不算重复
        assertFalse(cache.alreadyDelivered("skill", skillArgs("load", "a", 16_000)))
    }

    /** invalidateSkill 只清 skill 键，不能连带清掉 read_file 的缓存。 */
    @Test
    fun `invalidateSkill 只清技能键`() {
        val cache = ReadCache()
        cache.markDelivered("skill", skillArgs("load", "a", 0))
        cache.markDelivered("read_file", args("path" to "src/a.kt"))
        assertEquals(2, cache.size())

        val cleared = cache.invalidateSkill()
        assertEquals("只应清掉 1 个技能键", 1, cleared)
        assertEquals(1, cache.size())
        assertFalse(cache.alreadyDelivered("skill", skillArgs("load", "a", 0)))
        assertTrue(
            "read_file 缓存不能被技能失效连带清掉",
            cache.alreadyDelivered("read_file", args("path" to "src/a.kt"))
        )
    }

    /** 没有任何技能缓存时，失效是空操作，不能报错也不能误清。 */
    @Test
    fun `invalidateSkill 无技能键时返回 0`() {
        val cache = ReadCache()
        cache.markDelivered("read_file", args("path" to "a.kt"))
        assertEquals(0, cache.invalidateSkill())
        assertEquals(1, cache.size())
    }

    /** 写类调用按路径失效时，不应该把技能键当成路径误删。 */
    @Test
    fun `invalidateByWrite 不影响技能键`() {
        val cache = ReadCache()
        cache.markDelivered("skill", skillArgs("load", "a", 0))
        cache.invalidateByWrite("write_file", args("path" to "src"))
        assertTrue(cache.alreadyDelivered("skill", skillArgs("load", "a", 0)))
    }

    // ---------- 占位文案 ----------

    /**
     * 占位文案给的续读办法必须真能执行。
     *
     * 早先写的是「请直接重新 <tool> 该路径读取确认」，但同参重读仍然命中缓存、
     * 仍然返回占位，模型会原地重试到把轮次耗光。
     */
    @Test
    fun `重复读提示不给出不可执行的指引`() {
        val notice = repeatedReadNotice("skill", "某技能")
        assertFalse("不得让模型原地重试同参调用", notice.contains("直接重新"))
        assertTrue("要说明内容已在上面", notice.contains("已下发过"))
        assertTrue("要给出真正能绕开缓存的参数", notice.contains("offset"))
    }

    @Test
    fun `重复读提示带上目标名`() {
        assertTrue(repeatedReadNotice("skill", "某技能").contains("某技能"))
        assertTrue(repeatedReadNotice("read_file", "src/a.kt").contains("src/a.kt"))
    }
}
