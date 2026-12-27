package com.mobileagent.agent.plugin.js

import org.junit.Assert.assertEquals

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 插件桥接超时取消的契约：
 *
 * JS 调用是同步的，脚本阻塞在 `host.http` 上时 Rhino 的墙钟观察点不会被执行，
 * `evalBounded` 只能「返回超时」而不能「让脚本停下」。所以约定是——判定超时后
 * 立刻回调 [HostBridge.abortInFlight]，由实现去 cancel 在途请求，让阻塞的调用
 * 以 IOException 自行结束，那个 daemon 线程才不会陪着网络一起挂着。
 */
class HostBridgeAbortTest {

    private class CountingBridge : HostBridge {
        val aborts = AtomicInteger(0)
        var started: CountDownLatch = CountDownLatch(0)
        override fun log(message: String) = Unit
        override fun kvGet(key: String): String? = null
        override fun kvSet(key: String, value: String) = Unit
        override fun kvDel(key: String) = Unit
        override fun workspaceList(path: String): String = ""
        override fun workspaceRead(path: String): String = ""
        override fun workspaceWrite(path: String, content: String): String = "ok"
        override fun http(method: String, url: String, headers: String, body: String): String = ""
        override fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String = ""
        override fun abortInFlight() {
            aborts.incrementAndGet()
        }
    }

    @Test
    fun defaultAbortInFlightIsNoOp() {
        // 接口给了默认空实现：所有既有假实现与嵌入方不必被迫改代码
        val minimal = object : HostBridge {
            override fun log(message: String) = Unit
            override fun kvGet(key: String): String? = null
            override fun kvSet(key: String, value: String) = Unit
            override fun kvDel(key: String) = Unit
            override fun workspaceList(path: String): String = ""
            override fun workspaceRead(path: String): String = ""
            override fun workspaceWrite(path: String, content: String): String = "ok"
            override fun http(method: String, url: String, headers: String, body: String): String = ""
            override fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String = ""
        }
        minimal.abortInFlight() // 不抛即通过
    }

    @Test
    fun onTimeoutCallbackFiresWhenDeadlineHits() {
        val bridge = CountingBridge()
        val result = JsRuntime.evalBounded(timeoutMs = 50, onTimeout = { bridge.abortInFlight() }) {
            // 模拟阻塞在网络 IO 上：不响应 interrupt，只能等它自己结束
            Thread.sleep(2_000)
            "done"
        }

        assertTrue(result is JsRuntime.EvalResult.Timeout)
        assertEquals("超时后必须回调中止在途请求", 1, bridge.aborts.get())
    }

    @Test
    fun onTimeoutNotCalledWhenBlockFinishesInTime() {
        val bridge = CountingBridge()
        val result = JsRuntime.evalBounded(timeoutMs = 2_000, onTimeout = { bridge.abortInFlight() }) {
            "done"
        }

        assertTrue(result is JsRuntime.EvalResult.Ok)
        assertEquals(0, bridge.aborts.get())
    }

    @Test
    fun throwingOnTimeoutDoesNotMaskTimeoutResult() {
        // 中止逻辑本身出错（如连接已关闭）不能把「超时」变成别的结果
        val result = JsRuntime.evalBounded(timeoutMs = 50, onTimeout = { error("cancel 失败") }) {
            Thread.sleep(1_000)
            "done"
        }

        assertTrue(result is JsRuntime.EvalResult.Timeout)
    }

    @Test
    fun timeoutReturnsPromptlyRatherThanWaitingForBlock() {
        val started = CountDownLatch(1)
        val began = System.currentTimeMillis()
        val result = JsRuntime.evalBounded<String>(timeoutMs = 60) {
            started.countDown()
            Thread.sleep(3_000)
            "done"
        }
        val elapsed = System.currentTimeMillis() - began

        assertTrue(started.await(1, TimeUnit.SECONDS))
        assertTrue(result is JsRuntime.EvalResult.Timeout)
        // 关键：调用方不被那条阻塞线程拖住
        assertTrue("超时应立刻返回，实际等了 ${elapsed}ms", elapsed < 1_500)
    }

    @Test
    fun loadAbortsActiveBridgeOnTimeout() {
        // load() 把 bridge 记成 active，超时后应打到它身上
        val bridge = CountingBridge()
        val slowScript = """
            function tools() { return [] }
            while (true) { }
        """.trimIndent()
        // 纯 CPU 死循环靠指令观察点中止，这里只需确认 abort 被调用
        val scope = JsRuntime.load(slowScript, bridge, timeoutMs = 50)
        assertTrue("超时应返回 null", scope == null)
        assertEquals(1, bridge.aborts.get())
    }
}
