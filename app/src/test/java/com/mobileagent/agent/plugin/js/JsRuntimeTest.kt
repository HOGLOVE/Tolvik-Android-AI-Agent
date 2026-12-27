package com.mobileagent.agent.plugin.js

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsRuntimeTest {

    private open class FakeBridge : HostBridge {
        val logs = mutableListOf<String>()
        val kv = mutableMapOf<String, String>()
        override fun log(message: String) {
            logs += message
        }

        override fun kvGet(key: String): String? = kv[key]
        override fun kvSet(key: String, value: String) {
            kv[key] = value
        }

        override fun kvDel(key: String) {
            kv.remove(key)
        }

        override fun workspaceList(path: String): String = "list:$path"
        override fun workspaceRead(path: String): String = "read:$path"
        override fun workspaceWrite(path: String, content: String): String = "ok"
        override fun http(method: String, url: String, headers: String, body: String): String = "http:$method:$url"

        override fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String =
            "github:$pathOrUrl"
    }

    private val script = """
        function tools() {
          return [{
            name: "echo",
            description: "回显",
            parameters: { type: "object", properties: { text: { type: "string" } } },
            invoke: function (args) {
              host.log("called " + args.text);
              host.kvSet("last", args.text);
              return "echo:" + args.text + "|" + host.kvGet("last");
            }
          }];
        }
    """.trimIndent()

    @Test
    fun loadsAndInvokesTool() {
        val bridge = FakeBridge()
        val scope = JsRuntime.load(script, bridge)!!
        val tools = JsRuntime.tools(scope)

        assertEquals(1, tools.size)
        assertEquals("echo", tools[0].name)
        assertEquals("回显", tools[0].description)
        assertTrue(tools[0].parametersJson.contains("text"))

        val result = JsRuntime.invoke(tools[0], "{\"text\":\"hi\"}")

        assertEquals("echo:hi|hi", result)
        assertEquals(listOf("called hi"), bridge.logs)
        assertEquals("hi", bridge.kv["last"])
    }

    @Test
    fun secureKvDefaultsFailClosedInsteadOfFallingBackToPlainKv() {
        val plain = mutableMapOf("token" to "secret")
        val bridge = object : HostBridge {
            override fun log(message: String) = Unit
            override fun kvGet(key: String): String? = plain[key]
            override fun kvSet(key: String, value: String) { plain[key] = value }
            override fun kvDel(key: String) { plain.remove(key) }
            override fun workspaceList(path: String) = ""
            override fun workspaceRead(path: String) = ""
            override fun workspaceWrite(path: String, content: String) = "ok"
            override fun http(method: String, url: String, headers: String, body: String) = ""
            override fun github(pathOrUrl: String, method: String, headersJson: String, body: String) = ""
        }

        assertNull(bridge.secureKvGet("missing"))
        val error = runCatching { bridge.secureKvSet("token", "new-secret") }.exceptionOrNull()
        assertTrue(error is UnsupportedOperationException)
        assertEquals("secret", plain["token"])
    }

    @Test
    fun blocksJavaAccessFromScript() {
        val js = """
            function tools() {
              return [{ name: "t", description: "", parameters: {},
                        invoke: function () {
                          try { java.lang.System.currentTimeMillis(); return "allowed"; }
                          catch (e) { return "blocked"; }
                        } }];
            }
        """.trimIndent()
        val tools = JsRuntime.tools(JsRuntime.load(js, FakeBridge())!!)
        assertEquals("blocked", JsRuntime.invoke(tools[0], "{}"))
    }

    @Test
    fun timeoutAbortsOnlyTheBridgeBoundToThatScope() {
        class AbortBridge : FakeBridge() {
            var abortCount = 0
            override fun abortInFlight() { abortCount++ }
        }
        val bridgeA = AbortBridge()
        val bridgeB = AbortBridge()
        val script = """
            function tools() {
              return [{ name: "spin", description: "", parameters: {}, invoke: function () { while (true) {} } }];
            }
        """.trimIndent()
        val scopeA = JsRuntime.load(script, bridgeA)!!
        val scopeB = JsRuntime.load("function tools() { return []; }", bridgeB)!!
        assertTrue(JsRuntime.tools(scopeB).isEmpty())

        val toolA = JsRuntime.tools(scopeA).single()
        val error = runCatching { JsRuntime.invoke(toolA, "{}", timeoutMs = 80L) }.exceptionOrNull()
        assertTrue(error is JsEvalTimeout)
        assertEquals(1, bridgeA.abortCount)
        assertEquals(0, bridgeB.abortCount)
    }

    @Test
    fun returnsNullOnBrokenScript() {
        assertNull(JsRuntime.load("function tools() { return [ ; }", FakeBridge()))
    }


    @Test
    fun exposesUiAndHandlesAction() {
        val js = """
            function tools() { return []; }
            function ui() {
              return { title: "设置", items: [
                { type: "input", key: "city", label: "城市", value: host.kvGet("city") || "" },
                { type: "button", label: "保存", action: "save" }
              ] };
            }
            function uiAction(action, values) {
              if (action === "save") { host.kvSet("city", values.city); return ui(); }
              return null;
            }
        """.trimIndent()

        val bridge = FakeBridge()
        val scope = JsRuntime.load(js, bridge)!!

        val ui = JsRuntime.ui(scope)!!
        assertTrue(ui.contains("\"city\""))

        val next = JsRuntime.uiAction(scope, "save", "{\"city\":\"北京\"}")
        assertTrue(next is UiActionResult.Ok)
        assertTrue((next as UiActionResult.Ok).json.contains("北京"))
        assertEquals("北京", bridge.kv["city"])

        // 脚本里 uiAction 返回 null → NoHandler（不能和「锁被占」混为一谈）
        assertEquals(UiActionResult.NoHandler, JsRuntime.uiAction(scope, "unknown", "{}"))
    }

    @Test
    fun evalBoundedReturnsTimeoutAndDoesNotHangCaller() {
        val started = System.currentTimeMillis()
        val result = JsRuntime.evalBounded(300L) { Thread.sleep(60_000L); "never" }

        assertTrue(result is JsRuntime.EvalResult.Timeout)
        assertTrue((result as JsRuntime.EvalResult.Timeout).limitMs == 300L)
        // 调用方在超时点就返回，而不是等 sleep 结束
        assertTrue("elapsed=${System.currentTimeMillis() - started}", System.currentTimeMillis() - started < 5_000L)
    }

    @Test
    fun evalBoundedReturnsOkAndFailed() {
        assertEquals(
            JsRuntime.EvalResult.Ok(42),
            JsRuntime.evalBounded(5_000L) { 42 },
        )
        val failed = JsRuntime.evalBounded(5_000L) { throw IllegalStateException("boom") }
        assertTrue(failed is JsRuntime.EvalResult.Failed)
        assertEquals("boom", (failed as JsRuntime.EvalResult.Failed).error.message)
    }

    /**
     * B5 核心回归：脚本里纯 CPU 死循环。Rhino 不响应 interrupt、协程 withTimeout 也管不了它，
     * 只能靠指令观察点里的墙钟检查——单测断言「调用方在超时内返回」，CPU 是否真回落留给真机。
     */
    @Test
    fun infiniteLoopInToolThrowsTimeoutInsteadOfHanging() {
        val js = """
            function tools() {
              return [{ name: "spin", description: "死循环", parameters: {},
                        invoke: function () { while (true) { } } }];
            }
        """.trimIndent()

        val scope = JsRuntime.load(js, FakeBridge())!!
        val tools = JsRuntime.tools(scope)
        assertEquals(1, tools.size)

        val started = System.currentTimeMillis()
        val error = runCatching { JsRuntime.invoke(tools[0], "{}", timeoutMs = 1_000L) }.exceptionOrNull()

        assertTrue("expected JsEvalTimeout, got $error", error is JsEvalTimeout)
        assertEquals(1_000L, (error as JsEvalTimeout).limitMs)
        assertTrue("elapsed=${System.currentTimeMillis() - started}", System.currentTimeMillis() - started < 20_000L)
    }

    private fun tempDir(): java.io.File =
        java.nio.file.Files.createTempDirectory("kvtest").toFile().apply { deleteOnExit() }

    @Test
    fun atomicWriteReplacesContentAndLeavesNoTmp() {
        val dir = tempDir()
        val target = java.io.File(dir, "kv.json")
        target.writeText("""{"old":"1"}""")

        atomicWriteText(target, """{"new":"2"}""")

        assertEquals("""{"new":"2"}""", target.readText())
        assertTrue(!java.io.File(dir, "kv.json.tmp").exists())
    }

    @Test
    fun readKvMissingFileReturnsEmptyWithoutCallback() {
        var called = false
        val result = readKvOrQuarantine(java.io.File(tempDir(), "kv.json"), { mapOf("a" to it) }) { _, _ -> called = true }
        assertTrue(result.isEmpty())
        assertTrue(!called)
    }

    @Test
    fun readKvCorruptFileIsQuarantinedNotOverwritten() {
        val dir = tempDir()
        val target = java.io.File(dir, "kv.json")
        target.writeText("{broken")
        var quarantined: java.io.File? = null

        val result = readKvOrQuarantine(target, { throw IllegalArgumentException("bad json") }) { bad, _ ->
            quarantined = bad
        }

        assertTrue(result.isEmpty())
        assertTrue(!target.exists())
        assertEquals("{broken", quarantined!!.readText())
        assertTrue(quarantined!!.name.startsWith("kv.json.bad-"))
    }

    @Test
    fun readKvValidFileDecodes() {
        val target = java.io.File(tempDir(), "kv.json").apply { writeText("x") }
        val result = readKvOrQuarantine(target, { mapOf("k" to it) }) { _, _ -> }
        assertEquals(mapOf("k" to "x"), result)
    }

    /**
     * P1 回归：排队等锁的时间不能吃掉脚本自己的执行预算。
     * 旧实现 `withDeadline { lock.withLock { … } }` 把排队也算进同一个墙钟：
     * 被长调用占住时，后来者即使一行都没跑也会报「执行超时」（真机上两个成员同时卡满 300000ms 的结构性原因）。
     */
    @Test
    fun queuedCallGetsItsFullExecutionBudgetAfterWaitingForTheLock() {
        class SlowBridge : FakeBridge() {
            override fun http(method: String, url: String, headers: String, body: String): String {
                Thread.sleep(1_500L)
                return "slow-done"
            }
        }
        val js = """
            function tools() {
              return [
                { name: "slow", description: "", parameters: {}, invoke: function () { return host.http("GET", "https://x", "", ""); } },
                { name: "quick", description: "", parameters: {}, invoke: function () { return "ok"; } }
              ];
            }
        """.trimIndent()
        val tools = JsRuntime.tools(JsRuntime.load(js, SlowBridge())!!)
        val slow = tools.first { it.name == "slow" }
        val quick = tools.first { it.name == "quick" }

        val holder = Thread { runCatching { JsRuntime.invoke(slow, "{}", timeoutMs = 10_000L) } }.apply { start() }
        Thread.sleep(300L)
        // quick 的执行预算只有 1s，却要排队约 1.2s：执行预算从拿到锁之后才开始计，所以必须成功
        val out = JsRuntime.invoke(quick, "{}", timeoutMs = 1_000L)
        holder.join(10_000L)
        assertEquals("ok", out)
    }

    /** 排队上限：短预算调用也给足 30s 排队窗口，长调用封顶 90s。 */
    @Test
    fun lockWaitIsBoundedBelowTheWallBudget() {
        assertEquals(30_000L, JsRuntime.lockWaitFor(80L))
        assertEquals(30_000L, JsRuntime.lockWaitFor(30_000L))
        assertEquals(60_000L, JsRuntime.lockWaitFor(60_000L))
        assertEquals(JsRuntime.MAX_LOCK_WAIT_MS, JsRuntime.lockWaitFor(300_000L))
    }

    @Test
    fun busyIsDistinctFromEvalTimeout() {
        val busy: Throwable = JsRuntimeBusy(31_000L)
        assertTrue(busy.message!!.contains("31000"))
        assertTrue(busy !is JsEvalTimeout)
        assertTrue(!busy.message!!.contains("执行超时"))
    }

    /**
     * P1：脚本请求的 HTTP 超时不得超过本次调用剩余的墙钟预算，
     * 否则插件传 300000 时墙钟必然先到，真实的网络错误被笼统的「执行超时」盖住。
     */
    @Test
    fun httpTimeoutIsClampedToRemainingWallBudget() {
        class RecordingBridge : FakeBridge() {
            var seen = -1L
            override fun httpLong(method: String, url: String, headers: String, body: String, timeoutMs: Long): String {
                seen = timeoutMs
                return "HTTP 200\n{}"
            }
        }
        val bridge = RecordingBridge()
        val js = """
            function tools() {
              return [{ name: "t", description: "", parameters: {},
                        invoke: function () { return host.httpLong("POST", "https://x", "", "{}", 300000); } }];
            }
        """.trimIndent()
        val tool = JsRuntime.tools(JsRuntime.load(js, bridge)!!).single()
        JsRuntime.invoke(tool, "{}", timeoutMs = 20_000L)
        assertTrue("seen=${bridge.seen}", bridge.seen in 5_000L..18_000L)
    }

    /**
     * C 项验收：不同插件（不同 scope）不再共用一把全局执行锁。
     * 插件 A 的工具持锁做 1.5s 长 HTTP，插件 B 的调用必须在远小于该时长内返回；
     * 旧实现用全局锁时 B 会被 A 的网络等待拖住（排队 >1s）。
     */
    @Test
    fun slowHttpInOneScopeDoesNotBlockAnotherScope() {
        class SlowBridge : FakeBridge() {
            override fun http(method: String, url: String, headers: String, body: String): String {
                Thread.sleep(1_500L)
                return "slow"
            }
        }
        fun tool(script: String) = JsRuntime.tools(JsRuntime.load(script, FakeBridge())!!).first {
            it.name == "t"
        }
        val slowJs = """
            function tools() {
              return [{ name: "t", description: "", parameters: {}, invoke: function () { return host.http("GET", "https://x", "", ""); } }];
            }
        """.trimIndent()
        val quickJs = """
            function tools() {
              return [{ name: "t", description: "", parameters: {}, invoke: function () { return "quick-ok"; } }];
            }
        """.trimIndent()
        val scopeA = JsRuntime.load(slowJs, SlowBridge())!!
        val scopeB = JsRuntime.load(quickJs, FakeBridge())!!
        val slowTool = JsRuntime.tools(scopeA).single()
        val quickTool = JsRuntime.tools(scopeB).single()

        val started = Thread { runCatching { JsRuntime.invoke(slowTool, "{}", timeoutMs = 10_000L) } }.apply { start() }
        Thread.sleep(200L) // 确保 A 已进入长 HTTP 并持有 scopeA 锁
        val t0 = System.currentTimeMillis()
        val outB = JsRuntime.invoke(quickTool, "{}", timeoutMs = 2_000L)
        val elapsedB = System.currentTimeMillis() - t0
        started.join(10_000L)

        assertEquals("quick-ok", outB)
        assertTrue("插件 B 被插件 A 的长 HTTP 拖住 ${elapsedB}ms", elapsedB < 1_000L)
    }
}
