package com.mobileagent.agent.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * URL 模板占位符替换的编码口径。
 *
 * 回归点：原始实现是裸 `replace("{key}", text)`，参数值含空格/中文就让 `java.net.URI`
 * 与 HttpUrl 双双解析失败，插件统一报「URL 格式不合法」——`plg_demo_search_repos`
 * （query = `kotlin compose`）与 `plg_demo_weather_now`（城市名）都栽在这。
 */
class DeclarativeHttpToolUrlTest {

    private fun substitute(template: String, vararg args: Pair<String, String>): String =
        substituteUrlTemplate(
            template,
            buildJsonObject { args.forEach { (k, v) -> put(k, v) } }
        )

    @Test
    fun `查询值含空格编码成 pct20 且可被 HttpUrl 解析`() {
        val url = substitute(
            "https://api.github.com/search/repositories?q={query}&per_page=3",
            "query" to "kotlin compose"
        )
        assertEquals(
            "https://api.github.com/search/repositories?q=kotlin%20compose&per_page=3",
            url
        )
        val parsed = url.toHttpUrlOrNull()
        assertNotNull(parsed)
        assertEquals("kotlin compose", parsed!!.queryParameter("q"))
        assertEquals("3", parsed.queryParameter("per_page"))
    }

    @Test
    fun `中文城市名编码后可解析`() {
        val url = substitute(
            "https://api.example.com/weather?city={city}",
            "city" to "北京"
        )
        assertTrue(url.contains("city=%E5%8C%97%E4%BA%AC"))
        assertEquals("北京", url.toHttpUrlOrNull()!!.queryParameter("city"))
    }

    @Test
    fun `值里的 & = # 被编码成不改变结构`() {
        val url = substitute("https://a.example.com/s?q={q}", "q" to "a&b=c#d")
        assertEquals("https://a.example.com/s?q=a%26b%3Dc%23d", url)
        val parsed = url.toHttpUrlOrNull()!!
        assertEquals("a&b=c#d", parsed.queryParameter("q"))
        assertNull(parsed.queryParameter("b"))
    }

    @Test
    fun `斜杠被编码 路径段数不因参数而变`() {
        val url = substitute(
            "https://api.example.com/v1/{name}/detail",
            "name" to "a/../../admin"
        )
        assertEquals("https://api.example.com/v1/a%2F..%2F..%2Fadmin/detail", url)
        val segments = url.toHttpUrlOrNull()!!.pathSegments
        assertEquals(listOf("v1", "a/../../admin", "detail"), segments)
    }

    @Test
    fun `同一参数多次出现全部替换`() {
        val url = substitute(
            "https://a.example.com/{id}/child/{id}?ref={id}",
            "id" to "x y"
        )
        assertEquals("https://a.example.com/x%20y/child/x%20y?ref=x%20y", url)
    }

    @Test
    fun `未传的参数保持原样 unreserved 字符不被编码`() {
        assertEquals(
            "https://a.example.com/{missing}?q=Kotlin-compose_1.0~",
            substitute("https://a.example.com/{missing}?q={q}", "q" to "Kotlin-compose_1.0~")
        )
        assertEquals(
            "https://a.example.com/{other}",
            substituteUrlTemplate("https://a.example.com/{other}", JsonObject(emptyMap()))
        )
    }
}
