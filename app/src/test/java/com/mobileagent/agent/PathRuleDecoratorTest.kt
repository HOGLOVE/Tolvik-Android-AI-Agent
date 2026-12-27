package com.mobileagent.agent

import com.mobileagent.model.ToolResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 路径规则装饰器与装饰器链的测试（1.23.105）。
 *
 * 重点锁三件事，都是「错了不会编译报错、只会在真机上表现为诡异行为」的地方：
 * 1. 空链必须返回**同一引用**（零开销契约，也是「不传时行为不变」的保证）；
 * 2. 装饰器抛异常必须保留原结果（一条烂 glob 不能让所有文件读写失效）；
 * 3. 同一规则每会话只注入一次（否则每读一个文件就重复贴一遍规则，白烧 token）。
 */
class PathRuleDecoratorTest {

    private fun rule(
        id: String,
        title: String = id,
        patterns: List<String>,
        body: String = "规则正文-$id"
    ) = PathRuleDecorator.PathRule(id = id, title = title, patterns = patterns, body = body)

    private fun ctx(
        toolName: String = "read_file",
        argsJson: String = """{"path":"app/src/main/java/Foo.kt"}""",
        already: MutableSet<String> = mutableSetOf()
    ) = DecoratorContext(toolName, argsJson, sessionId = 1L, alreadyInjected = already)

    private val ok = ToolResult.ok("文件内容")

    // ---------- 基本命中 ----------

    @Test
    fun `路径命中时把规则正文追加到结果末尾`() = runBlocking {
        val decorator = PathRuleDecorator { listOf(rule("db", patterns = listOf("app/src/**"))) }
        val out = decorator.decorate(ctx(), ok)
        assertTrue(out.text.startsWith("文件内容"))
        assertTrue(out.text.contains("规则正文-db"))
    }

    @Test
    fun `路径不命中时原样返回同一引用`() = runBlocking {
        val decorator = PathRuleDecorator { listOf(rule("db", patterns = listOf("lib/**"))) }
        val out = decorator.decorate(ctx(), ok)
        assertSame(ok, out)
    }

    @Test
    fun `没有规则时原样返回同一引用`() = runBlocking {
        val decorator = PathRuleDecorator { emptyList() }
        assertSame(ok, decorator.decorate(ctx(), ok))
    }

    // ---------- 幂等：每会话只注入一次 ----------

    @Test
    fun `同一规则在同一会话内只注入一次`() = runBlocking {
        val decorator = PathRuleDecorator { listOf(rule("db", patterns = listOf("app/src/**"))) }
        val shared = mutableSetOf<String>()
        val first = decorator.decorate(ctx(already = shared), ok)
        assertTrue(first.text.contains("规则正文-db"))

        val second = decorator.decorate(ctx(already = shared), ok)
        assertSame("第二次不该再注入", ok, second)
    }

    @Test
    fun `换一个会话集合会重新注入`() = runBlocking {
        val decorator = PathRuleDecorator { listOf(rule("db", patterns = listOf("app/src/**"))) }
        decorator.decorate(ctx(already = mutableSetOf()), ok)
        val fresh = decorator.decorate(ctx(already = mutableSetOf()), ok)
        assertTrue("新会话应重新注入", fresh.text.contains("规则正文-db"))
    }

    // ---------- 不该注入的情况 ----------

    @Test
    fun `错误结果不注入规则`() = runBlocking {
        val decorator = PathRuleDecorator { listOf(rule("db", patterns = listOf("app/src/**"))) }
        val err = ToolResult.error("读取失败")
        assertSame(err, decorator.decorate(ctx(), err))
    }

    @Test
    fun `参数里没有路径时不注入`() = runBlocking {
        val decorator = PathRuleDecorator { listOf(rule("db", patterns = listOf("**/*.kt"))) }
        val noPath = ToolResult.ok("输出")
        assertSame(noPath, decorator.decorate(ctx(argsJson = """{"query":"搜索词"}"""), noPath))
    }

    @Test
    fun `参数 JSON 坏掉时不注入且不抛`() = runBlocking {
        val decorator = PathRuleDecorator { listOf(rule("db", patterns = listOf("**"))) }
        assertSame(ok, decorator.decorate(ctx(argsJson = "{不是合法json"), ok))
    }

    // ---------- 参数名白名单 ----------

    @Test
    fun `file_path 参数也能识别`() = runBlocking {
        val decorator = PathRuleDecorator { listOf(rule("db", patterns = listOf("app/**"))) }
        val out = decorator.decorate(ctx(argsJson = """{"file_path":"app/Main.kt"}"""), ok)
        assertTrue(out.text.contains("规则正文-db"))
    }

    // ---------- 超长正文截断 ----------

    @Test
    fun `超长规则正文被截断并显式标注`() = runBlocking {
        val long = "x".repeat(5_000)
        val decorator = PathRuleDecorator {
            listOf(rule("big", patterns = listOf("**"), body = long))
        }
        val out = decorator.decorate(ctx(), ok)
        assertTrue(out.text.contains("已截断"))
        assertFalse("不该把 5000 字全塞进去", out.text.length > 3_000)
    }

    // ---------- 装饰器链 ----------

    @Test
    fun `空链返回同一引用`() = runBlocking {
        val chain = emptyList<ToolResultDecorator>()
        assertSame(ok, chain.decorateSafely(ctx(), ok))
    }

    @Test
    fun `链上装饰器抛异常时保留原结果并回调错误`() = runBlocking {
        val boom = ToolResultDecorator { _, _ -> error("glob 写错了") }
        val errors = mutableListOf<String>()
        val out = listOf(boom).decorateSafely(ctx(), ok) { id, _ -> errors += id }
        assertSame(ok, out)
        assertEquals(1, errors.size)
    }

    @Test
    fun `链上多个装饰器按顺序叠加`() = runBlocking {
        val a = ToolResultDecorator { _, r -> r.copy(text = r.text + "-A") }
        val b = ToolResultDecorator { _, r -> r.copy(text = r.text + "-B") }
        val out = listOf(a, b).decorateSafely(ctx(), ok)
        assertEquals("文件内容-A-B", out.text)
    }

    @Test
    fun `前一个装饰器失败不影响后一个生效`() = runBlocking {
        val boom = ToolResultDecorator { _, _ -> error("坏了") }
        val good = ToolResultDecorator { _, r -> r.copy(text = r.text + "-OK") }
        val out = listOf(boom, good).decorateSafely(ctx(), ok)
        assertEquals("文件内容-OK", out.text)
    }
}
