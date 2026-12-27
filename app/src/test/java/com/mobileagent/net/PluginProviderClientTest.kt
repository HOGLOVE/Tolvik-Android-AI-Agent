package com.mobileagent.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PluginProviderClientTest {

    private fun client(raw: (name: String) -> String?): PluginProviderClient =
        PluginProviderClient(
            providerId = "plugin:wb.hub",
            displayName = "WorkBuddy",
            spec = com.mobileagent.model.PluginProviderSpec(
                displayName = "WorkBuddy",
                defaultModel = "default-model",
                requiresApiKey = false
            ),
            callJs = { name, _, _ -> raw(name) }
        )

    @Test
    fun chat_parses_openai_response() {
        val c = client { name ->
            if (name == "providerChat") {
                """{"choices":[{"index":0,"message":{"role":"assistant","content":"pong"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1}}"""
            } else null
        }
        val resp = c.chat(
            ChatRequest(
                model = "default-model",
                messages = listOf(WireMessage(role = "user", content = kotlinx.serialization.json.JsonPrimitive("ping")))
            )
        )
        assertEquals("pong", (resp.choices.first().message.content as? kotlinx.serialization.json.JsonPrimitive)?.content)
        assertEquals("stop", resp.choices.first().finishReason)
        assertEquals(1, resp.usage?.promptTokens)
    }

    @Test
    fun chat_error_json_throws() {
        val c = client { name ->
            if (name == "providerChat") """{"error":"没有可用账号"}""" else null
        }
        var thrown: Throwable? = null
        try {
            c.chat(
                ChatRequest(
                    model = "m",
                    messages = listOf(WireMessage(role = "user", content = kotlinx.serialization.json.JsonPrimitive("x")))
                )
            )
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue(thrown is IOException)
        assertTrue(thrown!!.message!!.contains("没有可用账号"))
    }

    @Test
    fun list_models_accepts_array_and_object() {
        val a = client { name ->
            if (name == "providerModels") """["b","a"]""" else null
        }
        assertEquals(listOf("a", "b"), a.listModels())
        val b = client { name ->
            if (name == "providerModels") """{"models":[{"id":"m1"},{"id":"m2"}]}""" else null
        }
        assertEquals(listOf("m1", "m2"), b.listModels())
    }

    @Test
    fun missing_function_throws_io() {
        val c = client { null }
        var thrown: Throwable? = null
        try {
            c.listModels()
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue(thrown is IOException)
    }
    @Test
    fun stream_emits_incremental_content_and_completed_usage() = runBlocking {
        val client = PluginProviderClient(
            providerId = "plugin:wb.hub",
            displayName = "WorkBuddy",
            spec = com.mobileagent.model.PluginProviderSpec(displayName = "WorkBuddy"),
            callJs = { _, _, _ -> null },
            callJsStreaming = { name, _, _, onEvent ->
                assertEquals("providerStream", name)
                onEvent("""{"type":"content","text":"hello"}""")
                onEvent("""{"type":"content","text":" world"}""")
                onEvent("""{"type":"response","response":{"choices":[{"index":0,"message":{"role":"assistant","content":"hello world"},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":2}}}""")
                """{"ok":true}"""
            }
        )
        val events = client.stream(
            ChatRequest(
                model = "m",
                messages = listOf(WireMessage(role = "user", content = kotlinx.serialization.json.JsonPrimitive("hi")))
            )
        ).toList()
        assertEquals("hello", (events[0] as StreamEvent.Content).text)
        assertEquals(" world", (events[1] as StreamEvent.Content).text)
        val completed = events.last() as StreamEvent.Completed
        assertEquals("hello world", completed.content)
        assertEquals(3, completed.usage?.promptTokens)
    }

    @Test
    fun stream_falls_back_for_plugins_without_provider_stream() = runBlocking {
        val client = PluginProviderClient(
            providerId = "plugin:legacy",
            displayName = "Legacy",
            spec = com.mobileagent.model.PluginProviderSpec(),
            callJs = { name, _, _ ->
                if (name == "providerChat") """{"choices":[{"message":{"role":"assistant","content":"buffered"},"finish_reason":"stop"}]}""" else null
            },
            callJsStreaming = { _, _, _, _ -> null }
        )
        val events = client.stream(
            ChatRequest(
                model = "m",
                messages = listOf(WireMessage(role = "user", content = kotlinx.serialization.json.JsonPrimitive("hi")))
            )
        ).toList()
        assertTrue(events.any { it is StreamEvent.Content && it.text == "buffered" })
        assertTrue(events.last() is StreamEvent.Completed)
    }

    @Test
    fun chat_cancellation_aborts_the_plugin_http_call() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val aborts = AtomicInteger(0)
        val c = PluginProviderClient(
            providerId = "plugin:wb.hub",
            displayName = "WorkBuddy",
            spec = com.mobileagent.model.PluginProviderSpec(displayName = "WorkBuddy"),
            callJs = { _, _, _ ->
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                """{"choices":[{"message":{"role":"assistant","content":"late"}}]}"""
            },
            cancelJsCall = {
                aborts.incrementAndGet()
                release.countDown()
            }
        )
        // runBlocking 是单线程事件循环：阻塞式 await 会占住该线程，launch 必须换到 IO
        val job = launch(kotlinx.coroutines.Dispatchers.IO) {
            c.chatCancellable(
                ChatRequest(
                    model = "m",
                    messages = listOf(WireMessage(role = "user", content = kotlinx.serialization.json.JsonPrimitive("hi")))
                )
            )
        }
        assertTrue("请求应已进入插件桥", started.await(2, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertEquals("取消应触发一次底层请求中止", 1, aborts.get())
    }

}
