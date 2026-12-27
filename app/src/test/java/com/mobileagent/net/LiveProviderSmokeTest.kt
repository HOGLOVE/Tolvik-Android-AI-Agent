package com.mobileagent.net

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 可选执行的真实供应商协议冒烟测试（默认跳过，不进常规离线验收门禁）。
 *
 * 仅当环境变量 [ENV_KEY] 非空时运行；密钥只从环境变量读取，绝不写进源码、
 * 资源文件或提交记录。默认端点与模型为本轮验收指定的供应商，可用
 * [ENV_BASE_URL] / [ENV_MODEL] 覆盖。
 *
 * 运行方式：
 * ```
 * TOLVIK_TEST_API_KEY=sk-... ./gradlew :app:testDebugUnitTest \
 *   --tests com.mobileagent.net.LiveProviderSmokeTest
 * ```
 */
class LiveProviderSmokeTest {

    @Test
    fun `真实供应商非流式对话返回非空正文`() {
        val client = configuredClient() ?: return
        val response = client.chat(
            ChatRequest(
                model = envOr(ENV_MODEL, DEFAULT_MODEL),
                messages = listOf(WireMessage(role = "user", content = JsonPrimitive("Reply with OK"))),
                temperature = null,
                maxTokens = 32
            )
        )
        val choice = response.choices.firstOrNull()
        assertNotNull("供应商未返回 choices", choice)
        val text = textOf(choice!!.message.content)
        assertTrue("供应商返回空正文：finishReason=${choice.finishReason}", text.isNotBlank())
    }

    @Test
    fun `真实供应商流式对话返回正文与完成事件`() = runBlocking {
        val client = configuredClient() ?: return@runBlocking
        val events = client.stream(
            ChatRequest(
                model = envOr(ENV_MODEL, DEFAULT_MODEL),
                messages = listOf(WireMessage(role = "user", content = JsonPrimitive("Reply with OK"))),
                temperature = null,
                maxTokens = 32,
                stream = true
            )
        ).toList()
        val content = events.filterIsInstance<StreamEvent.Content>().joinToString("") { it.text }
        assertTrue("流式对话未收到正文，事件数=${events.size}", content.isNotBlank())
        assertTrue("流式对话未收到 Completed 事件", events.any { it is StreamEvent.Completed })
    }

    private fun configuredClient(): OpenAiClient? {
        val key = System.getenv(ENV_KEY).orEmpty().trim()
        assumeTrue("未设置 $ENV_KEY，跳过真实 API 冒烟测试", key.isNotEmpty())
        return OpenAiClient(
            baseUrl = envOr(ENV_BASE_URL, DEFAULT_BASE_URL),
            apiKey = key
        )
    }

    private fun envOr(name: String, fallback: String): String =
        System.getenv(name)?.takeIf { it.isNotBlank() }?.trim() ?: fallback

    private fun textOf(element: JsonElement?): String = when (element) {
        is JsonPrimitive -> element.content
        is JsonArray -> element.joinToString("") { textOf(it) }
        else -> element?.toString().orEmpty()
    }

    private companion object {
        const val ENV_KEY = "TOLVIK_TEST_API_KEY"
        const val ENV_BASE_URL = "TOLVIK_TEST_BASE_URL"
        const val ENV_MODEL = "TOLVIK_TEST_MODEL"
        const val DEFAULT_BASE_URL = "https://ai.onyxaxis.org/v1"
        const val DEFAULT_MODEL = "gpt-6.1-sol"
    }
}
