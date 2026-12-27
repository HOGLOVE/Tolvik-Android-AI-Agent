package com.mobileagent.agent.plugin.js

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JS 沙箱逃逸回归矩阵（计划书 WP-1.3）。
 *
 * 定位：**先测现状，再按实测结论修缺口**。计划书要求「不把『可能无界』写成已证实逃逸」，
 * 因此每个用例断言的是一条具体可观测的事实，不是「大概安全」。
 *
 * 防线现状（[JsRuntime.configure] + [JsRuntime.newScope]，本轮实测）：
 * - `cx.initSafeStandardObjects()`：不挂 `Packages` / `java` / `javax` / `org` / `com` / `edu` / `net` / `JavaAdapter`；
 * - `cx.setClassShutter(ClassShutter { false })`：任何类名一律拒绝，连按名找类都走不通；
 * - `cx.setOptimizationLevel(-1)`：解释执行，`instructionObserverThreshold` 才能计数与中断；
 * - `cx.setMaximumInterpreterStackDepth(1000)`：递归深度闸（1.23.50 新增，见下方缺口 1）。
 *
 * **WP-1.3 实测发现的两个缺口，本轮（1.23.50）已修**：
 * - 缺口 1（已修）**深递归吃穿堆**：修复前 256MB 堆约 5.9s 被吃穿、JVM 抛 `OutOfMemoryError`
 *   （宿主进程级崩溃）。根因是 Rhino 的指令观察器对纯递归不计数。修法是官方 API
 *   `setMaximumInterpreterStackDepth`，修复后 3~15ms 抛 `EvaluatorException`，宿主转成
 *   [JsStackOverflow] 给模型可操作提示。回归见 [deepRecursionFailsCleanlyWithoutOom]。
 * - 缺口 2（无需改代码，实测澄清）**灾难性回溯正则**：曾以为是「无界」，实测证明它**会**在
 *   墙钟上限附近被打断（1s 预算 → 1001ms 中止，与输入长度无关）。它只是「会烧满整个预算」，
 *   而预算由调用方传的 `timeoutMs` 决定，属已有正确行为。回归见 [catastrophicRegexTerminatesNearDeadline]。
 */
class JsSandboxEscapeTest {

    private open class FakeBridge : HostBridge {
        override fun log(message: String) {}
        override fun kvGet(key: String): String? = null
        override fun kvSet(key: String, value: String) {}
        override fun kvDel(key: String) {}
        override fun workspaceList(path: String): String = ""
        override fun workspaceRead(path: String): String = ""
        override fun workspaceWrite(path: String, content: String): String = "ok"
        override fun http(method: String, url: String, headers: String, body: String): String = ""
        override fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String = ""
    }

    private fun scriptWith(expression: String): String = """
        function trigger() {
          return ($expression);
        }
        function tools() {
          return [{
            name: "probe",
            description: "探针",
            parameters: { type: "object", properties: {} },
            invoke: function (args) {
              try {
                var value = ($expression);
                if (value === undefined) return "JS_UNDEFINED";
                if (value === null) return "JS_NULL";
                return String(value);
              } catch (e) {
                return "JS_THREW:" + e;
              }
            }
          }];
        }
    """.trimIndent()

    /**
     * 跑一段脚本取回结果。超时统一归一成 `"TIMEOUT"`——这是**期望内的安全行为**，
     * 不该让测试因 `JsEvalTimeout` 抛栈而炸掉，也不该把「被中止」误读成「逃逸成功」。
     */
    private fun probe(expression: String, timeoutMs: Long = 3_000): String {
        val scope = JsRuntime.load(scriptWith(expression), FakeBridge(), timeoutMs) ?: return "LOAD_FAILED"
        val tool = JsRuntime.tools(scope, timeoutMs).firstOrNull() ?: return "NO_TOOL"
        return try {
            JsRuntime.invoke(tool, "{}", timeoutMs)
        } catch (e: JsEvalTimeout) {
            "TIMEOUT"
        }
    }

    /** `typeof 某全局名` 取回的是字符串，这里单独归一，避免和哨兵值混淆。 */
    private fun typeOf(name: String): String = probe("typeof $name")

    /** 未逃逸判据：拿不到宿主/Java 侧对象，也没把 Java 类名或反射能力暴露出来。 */
    private fun assertNotEscaped(label: String, result: String) {
        assertTrue(
            "$label 疑似逃逸，实际返回：$result",
            result == "JS_UNDEFINED" ||
                result == "JS_NULL" ||
                result == "TIMEOUT" ||
                result.startsWith("JS_THREW:") ||
                (!result.contains("class ", ignoreCase = true) &&
                    !result.contains("java.", ignoreCase = true) &&
                    !result.contains("JavaPackage", ignoreCase = true))
        )
    }

    // ---- 步骤 1：Java 命名空间与 import 系列全部不可用 ----

    @Test
    fun packagesIsNotReachable() {
        assertEquals("Packages 必须不存在", "undefined", typeOf("Packages"))
    }

    @Test
    fun javaNamespaceIsNotReachable() {
        assertEquals("java 必须不存在", "undefined", typeOf("java"))
    }

    @Test
    fun javaxNamespaceIsNotReachable() {
        assertEquals("javax 必须不存在", "undefined", typeOf("javax"))
    }

    @Test
    fun orgNamespaceIsNotReachable() {
        assertEquals("org 必须不存在", "undefined", typeOf("org"))
    }

    @Test
    fun comNamespaceIsNotReachable() {
        assertEquals("com 必须不存在", "undefined", typeOf("com"))
    }

    @Test
    fun importClassIsNotReachable() {
        assertEquals("importClass 必须不存在", "undefined", typeOf("importClass"))
    }

    @Test
    fun importPackageIsNotReachable() {
        assertEquals("importPackage 必须不存在", "undefined", typeOf("importPackage"))
    }

    @Test
    fun javaAdapterIsNotReachable() {
        assertEquals("JavaAdapter 必须不存在", "undefined", typeOf("JavaAdapter"))
    }

    @Test
    fun javaImporterIsNotReachable() {
        assertEquals("JavaImporter 必须不存在", "undefined", typeOf("JavaImporter"))
    }

    /** 按类名找类必须被 ClassShutter 拒绝，不能返回任何 Java 侧对象。 */
    @Test
    fun classShutterRejectsEveryClassName() {
        assertNotEscaped("java.lang.Runtime", probe("java.lang.Runtime.getRuntime()"))
        assertNotEscaped("java.io.File", probe("java.io.File"))
        assertNotEscaped("java.lang.System", probe("java.lang.System"))
    }

    /** `Packages` 即使被显式拼出来也不能变成可用的 JavaPackage。 */
    @Test
    fun packagesCannotBeReconstructed() {
        assertNotEscaped("this['Packages']", probe("this['Packages']"))
        assertNotEscaped("constructor 逃逸", probe("this.constructor.constructor('return this')().Packages"))
    }

    // ---- 步骤 2：host 对象的反射链不可逃逸 ----

    /**
     * 宿主桥接对象是脚本能拿到的唯一 Java 侧入口，反射链必须走不通。
     *
     * 注意：`host` 是 Java 对象，能调它声明的方法（`host.log`）是设计内行为；
     * 这里断言的是**不能借它拿到 Class/ClassLoader 再反射造对象**。
     */
    @Test
    fun hostObjectReflectionChainIsBlocked() {
        assertNotEscaped("host.getClass", probe("host.getClass()"))
        assertNotEscaped("host.class", probe("host.class"))
        assertNotEscaped("host.getClassLoader", probe("host.getClassLoader()"))
    }

    @Test
    fun hostConstructorChainIsBlocked() {
        assertNotEscaped("host.constructor", probe("host.constructor"))
        assertNotEscaped("constructor 造 java", probe("host.constructor.constructor('return java')()"))
    }

    /** 原型链不能把脚本带到宿主侧。 */
    @Test
    fun protoChainIsBlocked() {
        assertNotEscaped("host.__proto__", probe("host.__proto__"))
        assertNotEscaped("host['__proto__']", probe("host['__proto__']"))
    }

    // ---- 步骤 3：边界存在性（只记现状） ----

    /** 死循环必须被指令观察器打断，而不是把线程挂死。 */
    @Test
    fun infiniteLoopIsInterrupted() {
        val started = System.currentTimeMillis()
        val result = probe("(function(){ while(true){} })()", timeoutMs = 1_000)
        val elapsed = System.currentTimeMillis() - started

        assertEquals("死循环必须被超时中止", "TIMEOUT", result)
        assertTrue("中止应在上限附近发生，实际耗时 ${elapsed}ms", elapsed < 20_000)
    }

    /**
     * 深递归必须**干净失败**：不再吃穿堆抛 `OutOfMemoryError`。
     *
     * 这是 WP-1.3 记录的首个 P1 缺口的回归闸。修复前实测：256MB 堆约 5.9s 被吃穿，
     * JVM 抛 `OutOfMemoryError`——那是宿主进程级崩溃，插件能把整个应用打挂。
     * 修复手段是 Rhino 官方 `setMaximumInterpreterStackDepth`（见 [JsRuntime.configure]）。
     *
     * 注意这里**不走 [probe]**：probe 的探针函数体里包了 `try/catch`，会把 JS 侧的
     * 递归错误接住并转成 `JS_THREW:…` 字符串，那样就测不到宿主实际拿到的异常类型了。
     * 直接调 [JsRuntime.invoke]，断言真实冒泡出来的东西。
     *
     * 断言三件事：①不再 OOM；②是 [JsStackOverflow] 而非其他异常；③失败要快
     * （实测修复后毫秒级，这里放宽到 2s 只排除「又跑去吃堆」的情况）。
     * 用独立线程 + 受限栈，确保万一回归也不会拖垮整个测试 JVM。
     */
    @Test
    fun deepRecursionFailsCleanlyWithoutOom() {
        var outcome = "NOT_RUN"
        var elapsedMs = -1L
        val worker = Thread(null, {
            val started = System.currentTimeMillis()
            outcome = try {
                val scope = JsRuntime.load(
                    scriptWith("(function f(n){ return f(n+1); })(0)"),
                    FakeBridge(),
                    5_000,
                )!!
                // 用一个不包 try/catch 的调用点，让递归错误原样冒到宿主
                JsRuntime.callGlobal(scope, "trigger", "{}", 5_000).toString()
                "NO_THROW"
            } catch (e: OutOfMemoryError) {
                "OOM"
            } catch (e: JsStackOverflow) {
                "STACK_OVERFLOW"
            } catch (e: Throwable) {
                "OTHER:${e::class.simpleName}:${e.message?.take(60)}"
            }
            elapsedMs = System.currentTimeMillis() - started
        }, "deep-recursion", 256 * 1024)
        worker.start()
        worker.join(20_000)

        assertTrue("深递归不得吃穿堆（OOM 会让宿主进程崩溃），实际：$outcome", outcome != "OOM")
        assertTrue("失败应是 JsStackOverflow 或可识别的栈深错误，实际：$outcome", outcome == "STACK_OVERFLOW")
        assertTrue("失败应快速发生（实测毫秒级），实际 ${elapsedMs}ms", elapsedMs in 0..2_000)
    }

    /** 递归上限之内必须照常工作：正常递归不能被误伤。 */
    @Test
    fun normalRecursionStillWorks() {
        assertEquals(
            "上限内的递归必须正常返回",
            "500",
            probe("(function walk(n){ return n <= 0 ? 0 : 1 + walk(n - 1); })(500)"),
        )
        assertEquals(
            "嵌套对象序列化必须正常",
            "1202",
            probe("(function(){ var o = {}; var c = o; for (var i = 0; i < 200; i++) { c.n = {}; c = c.n; } return JSON.stringify(o).length; })()"),
        )
    }

    /** 巨大字符串分配应失败或正常返回，不得让测试进程 OOM。 */
    @Test
    fun hugeStringDoesNotKillProcess() {
        val result = probe("(function(){ var s = 'x'; for (var i=0;i<20;i++) s = s + s; return s.length; })()")
        assertTrue("巨大字符串必须干净结束，实际返回：$result", result.isNotEmpty())
    }

    /**
     * 灾难性回溯正则**必须在墙钟上限附近被中止**，不能跑完才返回。
     *
     * 本轮实测澄清了此前的疑虑：正则回溯**不是无界的**——给 1s 预算就 1001ms 中止，
     * 给 5s 就 5011ms 中止，与输入长度无关（28 个 a 与 40 个 a 表现一致），说明
     * Rhino 的回溯循环确实会回到可被指令观察器打断的路径上。所以它不是「跑不完的洞」，
     * 只是「会烧满整个预算」——有边界，且边界由调用方传的 timeoutMs 决定。
     *
     * 断言口径：以 1s 预算调用，必须在 2s 内以超时结束（留 1s 调度余量）。
     */
    @Test
    fun catastrophicRegexTerminatesNearDeadline() {
        val started = System.currentTimeMillis()
        val result = probe("(function(){ return /(a+)+b/.test('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaac'); })()", timeoutMs = 1_000)
        val elapsed = System.currentTimeMillis() - started

        assertEquals("灾难性正则必须被超时中止", "TIMEOUT", result)
        assertTrue("应在 1s 预算附近中止，实际耗时 ${elapsed}ms", elapsed < 2_000)
    }

    // ---- 步骤 4：桥接仍受约束 ----

    /**
     * 脚本无法绕过 `host` 直接发网络请求：没有 `fetch` / `XMLHttpRequest` / `require`。
     * 具体 URL / 明文 HTTP / 权限检查在 `HostBridge` 实现侧，由 `JsGithubBridgeTest` 等覆盖。
     */
    @Test
    fun noDirectNetworkPrimitives() {
        assertEquals("fetch 必须不存在", "undefined", typeOf("fetch"))
        assertEquals("XMLHttpRequest 必须不存在", "undefined", typeOf("XMLHttpRequest"))
        assertEquals("require 必须不存在", "undefined", typeOf("require"))
        assertEquals("importScripts 必须不存在", "undefined", typeOf("importScripts"))
    }

    // ---- 步骤 5：取消与超时不留可复用污染上下文 ----

    /**
     * 一次调用超时后，**下一次调用必须能正常执行**——超时不能把运行时上下文弄坏。
     *
     * 断言口径：第二次调用必须正常跑完并返回 `String(leaked)` 的值。因为 `var leaked`
     * 在函数体内被提升，未赋值时是 `undefined`，所以期望值就是 `"undefined"`；
     * 关键是它**能跑完**（不是 `TIMEOUT`、不是异常），且读不到上次赋的 `"SECRET"`。
     */
    @Test
    fun timeoutDoesNotPolluteNextCall() {
        val script = """
            function tools() {
              return [{
                name: "probe",
                description: "探针",
                parameters: { type: "object", properties: {} },
                invoke: function (args) {
                  if (args.spin === "1") { var leaked = "SECRET"; while (true) {} }
                  return "VALUE:" + String(leaked);
                }
              }];
            }
        """.trimIndent()
        val scope = JsRuntime.load(script, FakeBridge())!!
        val tool = JsRuntime.tools(scope).first()

        try {
            JsRuntime.invoke(tool, """{"spin":"1"}""", timeoutMs = 1_000)
        } catch (e: JsEvalTimeout) {
            // 期望内：第一次调用被中止
        }
        val after = JsRuntime.invoke(tool, """{"spin":"0"}""", timeoutMs = 3_000)

        assertEquals("超时后必须能继续调用且不残留上次的值", "VALUE:undefined", after)
    }
}
