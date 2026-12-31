package com.mobileagent.agent.plugin.js

import java.util.Collections
import java.util.WeakHashMap
import com.mobileagent.util.AppLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextAction
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function

import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.NativeJSON
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 插件未声明参数时用的空 schema：必须是 `type: "object"`，否则 OpenAI 兼容接口会整条请求 400。 */
private const val VALID_EMPTY_SCHEMA = "{\"type\":\"object\",\"properties\":{}}"

/** 单个插件 tools() 最多扫描的数组元素上限：防止稀疏大数组（如 a[2147483647]=1）在 Rhino 指令计数外耗死线程。 */
private const val MAX_TOOLS_ARRAY_SCAN = 256

/** [JsRuntime.uiAction] 内部哨兵：脚本没有 uiAction / 返回 undefined 时用它区分于「成功」。 */
private val NO_HANDLER = Any()

/**
 * [JsRuntime.uiAction] 的结果。单独建模而不是返回 `String?`：
 * 「锁被占」与「脚本没实现 uiAction」必须能让界面区分开，否则用户点按钮永远没反馈。
 */
sealed interface UiActionResult {
    /** 全局锁被占：插件正在执行工具或长 HTTP 调用，本次动作没有执行。 */
    data object Busy : UiActionResult

    /** 脚本没有 `uiAction`，或它返回 undefined/null。 */
    data object NoHandler : UiActionResult

    /** 成功：新的界面描述 JSON。 */
    data class Ok(val json: String) : UiActionResult
}

/**
 * JS 求值超过墙钟上限。公开给 [com.mobileagent.agent.plugin.js.JsPluginTool] 单独 catch，
 * 好让模型看到「超时」而不是笼统的「插件失败」。
 */
class JsEvalTimeout(val limitMs: Long) :
    RuntimeException("JS 插件执行超时（${limitMs}ms），已中止")

/**
 * 脚本递归过深：Rhino 解释器调用栈触到 [JsRuntime] 的深度上限后中止。
 *
 * 单独建模的理由与 [JsEvalTimeout] 相同——「写成了无限递归」与「插件抛了业务错误」
 * 是两种完全不同的失败，模型看到的提示必须能让它去改脚本，而不是去查业务逻辑。
 */
class JsStackOverflow(val maxDepth: Int) :
    RuntimeException("JS 插件递归过深（超过 ${maxDepth} 层），已中止；请检查是否存在无终止条件的递归调用")

/**
 * Rhino 达到解释器栈深上限时抛的原始错误（`EvaluatorException: Exceeded maximum stack depth`）。
 * 消息前缀是 Rhino 的固定文案，用它识别比依赖异常类型更稳（类型与语法错误共用）。
 */
internal fun Throwable.isStackDepthExceeded(): Boolean =
    this is org.mozilla.javascript.EvaluatorException &&
        message?.contains("Exceeded maximum stack depth") == true

/**
 * 等不到 JS 运行时的执行权：运行时只有一把进程级锁，另一个调用（任意插件）正长时间占用它。
 *
 * 与 [JsEvalTimeout] 刻意分开——前者是「还没轮到你」（脚本一行都没跑），后者是「轮到了但没跑完」。
 * 此前排队等待也计入同一个墙钟预算，被占用时两种情况都显示成笼统的「执行超时（300000ms）」，
 * 看不出真正的原因。
 */
class JsRuntimeBusy(val waitedMs: Long) :
    RuntimeException("JS 插件运行时正忙：等待 ${waitedMs}ms 仍未获得执行权（另一个插件调用占用中），已放弃本次调用，请稍后重试")

/** 一个已从脚本解析出的工具。 */
class JsTool internal constructor(
    val name: String,
    val description: String,
    val parametersJson: String,
    internal val function: Function,
    internal val scope: Scriptable,
    /**
     * 可选输出能力声明（1.23.33 融合修订版）：脚本在工具描述里写 `output: {...}` 即可，
     * 不写就是空串 → 宿主走安全默认。新增参数带默认值且位于末尾，旧调用点不受影响。
     */
    val outputCapabilitiesJson: String = ""
)

/**
 * Rhino 运行时：强制解释模式（Android 不支持生成字节码）、禁止 JS 触碰 Java 类、
 * 指令上限防死循环、所有调用串行（Context 有线程亲和）。
 */
object JsRuntime {

    private const val MAX_SCRIPT_CHARS = 512 * 1024
    private const val MAX_RESULT_CHARS = com.mobileagent.agent.plugin.PLUGIN_RESULT_SAFETY_CHARS
    private const val MAX_INSTRUCTIONS = 50_000_000
    private const val OBSERVER_THRESHOLD = 200_000

    /**
     * 解释器调用栈深度上限（Rhino 官方 API `setMaximumInterpreterStackDepth`）。
     *
     * 为什么必须有：指令观察器只在**可计数的字节码路径**上生效，纯递归 `f(n+1)` 走的是
     * Java 栈上的解释器调用，不产生可观察的指令计数。此前没有这道闸，深递归会一直吃堆
     * 直到 JVM 抛 `OutOfMemoryError`——那是宿主进程级崩溃，不是脚本级失败，插件就能拿它
     * 打挂整个应用（实测 256MB 堆约 5.9s 吃穿）。
     *
     * 取值依据（本轮实测）：超过上限时 Rhino 抛 `EvaluatorException: Exceeded maximum
     * stack depth`，**3~15ms** 干净失败，与线程栈大小无关（512KB / 1MB / 2MB 表现一致）；
     * 1000 层足以覆盖真实脚本——500 层递归树遍历、200 层嵌套 JSON、JSON 深解析均正常。
     * 再高没有收益，只会推迟失败并放大栈风险。
     */
    private const val MAX_STACK_DEPTH = 1000

    /** 供测试与文档引用：脚本递归深度的实际上限。 */
    internal const val STACK_DEPTH_LIMIT = MAX_STACK_DEPTH

    /** 单次求值的墙钟上限：脚本死循环时指令数可能很久才到 [MAX_INSTRUCTIONS]，这里先兜住。 */
    const val DEFAULT_EVAL_TIMEOUT_MS = 30_000L
    private const val MAX_CONCURRENT_EVAL_THREADS = 8

    /**
     * 排队等锁的上限。执行预算（[DEFAULT_EVAL_TIMEOUT_MS] 或调用方显式值）从**拿到锁之后**才开始计，
     * 排队时间单独受此上限约束：被长调用占着时尽早明确失败，而不是陪着卡满整个墙钟。
     * 实际等待上限见 [lockWaitFor]。
     */
    const val MAX_LOCK_WAIT_MS = 90_000L

    /** 网络层超时相对剩余墙钟预算的留白：让 HTTP 先于墙钟失败，插件才能拿到真实的网络错误。 */
    private const val HTTP_BUDGET_GRACE_MS = 2_000L

    /** 与桥接层 coerceIn 下限一致，避免把超时压到无意义的小值。 */
    private const val HTTP_MIN_TIMEOUT_MS = 5_000L

    /** 排队上限：不低于 30s（短预算调用也给足排队窗口），不高于 [MAX_LOCK_WAIT_MS]。 */
    internal fun lockWaitFor(timeoutMs: Long): Long = timeoutMs.coerceIn(DEFAULT_EVAL_TIMEOUT_MS, MAX_LOCK_WAIT_MS)

    /**
     * 每插件独立执行锁。此前用一把全局锁串行**所有**插件的 JS，插件 A 一次长 HTTP
     * （对话可达数分钟）会一直占着全局锁，令插件 B 及界面 ui() 排队 >2s、甚至超时。
     * Rhino scope 非线程安全、Context 有线程亲和，故同一 scope 内仍必须串行——
     * 锁的粒度从「全局」缩小到「每 scope」即可消除跨插件的无关阻塞，且不改插件协议。
     * 弱键随 scope 回收，不泄漏已卸载插件。
     */
    private val scopeLocks = Collections.synchronizedMap(WeakHashMap<Scriptable, ReentrantLock>())

    /** load 阶段 scope 还没建立，用一把短锁即可（加载是低频操作，不覆盖长 HTTP）。 */
    private val loadLocks = java.util.WeakHashMap<HostBridge, ReentrantLock>()

    private fun loadLockFor(bridge: HostBridge): ReentrantLock =
        synchronized(loadLocks) { loadLocks.getOrPut(bridge) { ReentrantLock() } }

    private fun lockFor(scope: Scriptable): ReentrantLock = synchronized(scopeLocks) {
        scopeLocks[scope] ?: ReentrantLock().also { scopeLocks[scope] = it }
    }

    private val streamEventSink = ThreadLocal<((String) -> Unit)?>()

    /**
     * 每个 JS 作用域绑定自己的宿主桥。不能用“最近加载插件”的全局指针：
     * 插件 A 的脚本可能在插件 B 加载后才执行，A 超时时必须只取消 A 的请求。
     */
    private val scopeBridges = Collections.synchronizedMap(WeakHashMap<Scriptable, HostBridge>())

    private fun abortScope(scope: Scriptable): () -> Unit = {
        scopeBridges[scope]?.let { bridge -> runCatching { bridge.abortInFlight() } }
    }

    // WeakHashMap 使用弱作用域键：缓存失效后，若没有旧工具继续引用作用域，映射会自然回收；
    // 若旧工具仍在执行，则保留桥接映射，确保它自己的超时仍能取消正确的网络请求。

    private class TooManyInstructions : Error("脚本执行指令超限，已中止")

    /** 墙钟超限。Rhino 不响应 [Thread.interrupt]，靠指令观察点在每 [OBSERVER_THRESHOLD] 条指令处检查。 */
    private class EvalTimeout(val limitMs: Long) : Error("脚本执行超时（>${limitMs}ms），已中止")

    /** 本次求值的墙钟截止时刻与上限。仅在执行线程内读写，不需要同步。 */
    private val deadline = ThreadLocal<Long>()
    private val limit = ThreadLocal<Long>()

    private val factory = object : ContextFactory() {
        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            if (instructionCount > MAX_INSTRUCTIONS) throw TooManyInstructions()
            val until = deadline.get() ?: return
            if (System.currentTimeMillis() > until) throw EvalTimeout(limit.get() ?: DEFAULT_EVAL_TIMEOUT_MS)
        }
    }

    /** 在 [block] 期间设置墙钟截止；退出时务必清掉，避免线程复用时读到上一次的值。 */
    private inline fun <T> withDeadline(timeoutMs: Long, block: () -> T): T {
        val prevD = deadline.get()
        val prevL = limit.get()
        deadline.set(System.currentTimeMillis() + timeoutMs)
        limit.set(timeoutMs)
        try {
            return block()
        } finally {
            if (prevD == null) deadline.remove() else deadline.set(prevD)
            if (prevL == null) limit.remove() else limit.set(prevL)
        }
    }

    /**
     * 先排队取锁（最多 [lockWaitMs]），取到后才开始计 [timeoutMs] 的执行预算。
     *
     * 取不到就抛 [JsRuntimeBusy]。注意取锁必须在 [withDeadline] **之外**：
     * 此前 `withDeadline { lock.withLock { … } }` 把排队时间也算进了执行预算。
     */
    private inline fun <T> lockedWithDeadline(
        lock: ReentrantLock,
        timeoutMs: Long,
        lockWaitMs: Long,
        block: () -> T
    ): T {
        val waitStart = System.currentTimeMillis()
        if (!lock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS)) {
            val waited = System.currentTimeMillis() - waitStart
            AppLog.error("js", "等待 JS 运行时执行权超时 ${waited}ms（上限 ${lockWaitMs}ms）：同一插件被另一个调用长时间占用")
            throw JsRuntimeBusy(waited)
        }
        try {
            val waited = System.currentTimeMillis() - waitStart
            if (waited >= 1_000L) AppLog.info("js", "排队 ${waited}ms 后获得 JS 运行时执行权")
            return withDeadline(timeoutMs) { block() }
        } finally {
            lock.unlock()
        }
    }

    /**
     * 把脚本请求的 HTTP 超时压到当前调用剩余的墙钟预算之内（再留 [HTTP_BUDGET_GRACE_MS]）。
     *
     * 否则插件传的超时恰好等于墙钟上限时（例如对话 300000ms），墙钟必然先到：
     * 调用方只看到笼统的「JS 插件执行超时」，上游无响应的真实原因（读超时/断流）被盖住。
     * 无截止时间（不在带预算的调用里）时原样返回。
     */
    private fun clampHttpTimeout(requestedMs: Long): Long {
        val until = deadline.get() ?: return requestedMs
        val remaining = until - System.currentTimeMillis() - HTTP_BUDGET_GRACE_MS
        return minOf(requestedMs, maxOf(remaining, HTTP_MIN_TIMEOUT_MS))
    }

    /**
     * 在独立 daemon 线程上跑 [block]，最多等 [timeoutMs] 毫秒。
     *
     * 为什么要线程而不是协程：Rhino 的纯 CPU 死循环不响应 [Thread.interrupt]，也不响应
     * `withTimeout`（那靠的是协作式挂起，纯计算循环压根不让出）。这里用「线程 + latch 等待 +
     * 超时返回」保证**调用方不会永挂**——即使 Rhino 那侧仍在跑，界面和 Agent 已经能继续。
     *
     * [onTimeout] 在判定超时后、本方法返回前同步调用（跑在**调用方**线程上，不在 js-eval 线程）：
     * 给调用方一个机会去中止阻塞中的 IO（见 [HostBridge.abortInFlight]）。它抛异常会被吞掉，
     * 不能影响超时这个返回结果。
     */
    private const val MAX_CONCURRENT_PER_SCOPE = 2
    private val evalConcurrencyGate = java.util.concurrent.Semaphore(MAX_CONCURRENT_EVAL_THREADS)
    private val perScopeGates = Collections.synchronizedMap(WeakHashMap<Any, java.util.concurrent.Semaphore>())
    private val hungThreadsPerScope = Collections.synchronizedMap(WeakHashMap<Any, java.util.concurrent.atomic.AtomicInteger>())

    private fun scopeGateFor(scopeKey: Any): java.util.concurrent.Semaphore =
        synchronized(perScopeGates) {
            perScopeGates.getOrPut(scopeKey) { java.util.concurrent.Semaphore(MAX_CONCURRENT_PER_SCOPE) }
        }

    private fun hungCounterFor(scopeKey: Any): java.util.concurrent.atomic.AtomicInteger =
        synchronized(hungThreadsPerScope) {
            hungThreadsPerScope.getOrPut(scopeKey) { java.util.concurrent.atomic.AtomicInteger(0) }
        }

    fun <T> evalBounded(
        timeoutMs: Long = DEFAULT_EVAL_TIMEOUT_MS,
        onTimeout: (() -> Unit)? = null,
        scopeKey: Any? = null,
        block: () -> T,
    ): EvalResult<T> {
        val hungCounter = scopeKey?.let { hungCounterFor(it) }
        if (hungCounter != null && hungCounter.get() > 0) {
            if (onTimeout != null) runCatching { onTimeout() }
            return EvalResult.Timeout(timeoutMs)
        }
        val scopeGate = scopeKey?.let { scopeGateFor(it) }
        if (scopeGate != null) {
            val scopeAcquired = try {
                scopeGate.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return EvalResult.Failed(e)
            }
            if (!scopeAcquired) {
                return EvalResult.Timeout(timeoutMs)
            }
        }
        val acquired = try {
            evalConcurrencyGate.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            scopeGate?.release()
            return EvalResult.Failed(e)
        }
        if (!acquired) {
            scopeGate?.release()
            return EvalResult.Timeout(timeoutMs)
        }
        val holder = arrayOfNulls<Any>(1)
        val error = arrayOfNulls<Throwable>(1)
        val latch = CountDownLatch(1)
        // 0 = RUNNING, 1 = FINISHED, 2 = TIMED_OUT：单一状态机确保 hungCounter 增减严格配对
        val evalState = java.util.concurrent.atomic.AtomicInteger(0)
        val thread = Thread {
            try {
                holder[0] = block()
            } catch (t: Throwable) {
                error[0] = t
            } finally {
                if (!evalState.compareAndSet(0, 1)) {
                    hungCounter?.decrementAndGet()
                }
                evalConcurrencyGate.release()
                scopeGate?.release()
                latch.countDown()
            }
        }
        thread.isDaemon = true
        thread.name = "js-eval"
        try {
            thread.start()
        } catch (t: Throwable) {
            evalConcurrencyGate.release()
            scopeGate?.release()
            return EvalResult.Failed(t)
        }
        val finished = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            if (hungCounter != null) {
                hungCounter.incrementAndGet()
                if (!evalState.compareAndSet(0, 2)) {
                    hungCounter.decrementAndGet()
                }
            }
            thread.interrupt()
            if (onTimeout != null) runCatching { onTimeout() }
            throw e
        }
        if (!finished) {
            if (hungCounter != null) {
                hungCounter.incrementAndGet()
                if (!evalState.compareAndSet(0, 2)) {
                    hungCounter.decrementAndGet()
                }
            }
            // 先打断：Rhino 的指令观察点不响应 interrupt，但阻塞在 IO 上的调用会。
            thread.interrupt()
            if (onTimeout != null) runCatching { onTimeout() }
            return EvalResult.Timeout(timeoutMs)
        }
        val err = error[0]
        // 墙钟监控点（observeInstructionCount）抛的是私有 Error，runAction 会捕获它并按
        // 一般失败原样抛出。若它在截止时刻之后才到达 latch，会把超时污染成普通失败：
        // 调用方（如 [invoke]）再也拿不到 [JsEvalTimeout]。所以这里把它改写为 Timeout。
        if (err is EvalTimeout) {
            // 这也是超时路径：脚本在截止时刻后自己抛出墙钟错误，且它比 latch 的等待先到达。
            // 调用方同样拿不到结果、同样需要中止该作用域在途的 IO。漏掉这一步会让
            // abortInFlight 的调用取决于「js-eval 线程结束」与「latch 等待到期」谁先发生，
            // 表现为同一用例偶发 `abortCount expected:<1> but was:<0>`（1.23.2 实测）。
            if (onTimeout != null) runCatching { onTimeout() }
            return EvalResult.Timeout(err.limitMs)
        }
        if (err != null) return EvalResult.Failed(err)
        @Suppress("UNCHECKED_CAST")
        return EvalResult.Ok(holder[0] as T)
    }

    /** [evalBounded] 的结果。 [Busy] 表示锁被别的线程占着（插件正在执行工具或长 HTTP）。 */
    sealed interface EvalResult<out T> {
        data class Ok<T>(val value: T) : EvalResult<T>

        /** 墙钟超限：脚本可能仍在后台跑，但本次调用已放弃。 */
        data class Timeout(val limitMs: Long) : EvalResult<Nothing>

        /** 脚本自身抛错（语法错误、指令超限、宿主桥抛异常等）。 */
        data class Failed(val error: Throwable) : EvalResult<Nothing>
    }

    /** 求值 main.js，返回可复用的全局作用域；失败或超时返回 null。 */
    fun load(script: String, bridge: HostBridge, timeoutMs: Long = DEFAULT_EVAL_TIMEOUT_MS): Scriptable? {
        if (script.length > MAX_SCRIPT_CHARS) return null
        val result = evalBounded(timeoutMs, { runCatching { bridge.abortInFlight() } }, scopeKey = bridge) {
            lockedWithDeadline(loadLockFor(bridge), timeoutMs, timeoutMs) {
                factory.call(ContextAction { cx ->
                    configure(cx)
                    val scope = newScope(cx)
                    installHost(cx, scope, bridge)
                    cx.evaluateString(scope, script, "main.js", 1, null)
                    scope
                })
            }
        }
        return when (result) {
            is EvalResult.Ok -> result.value.also { scopeBridges[it] = bridge }
            is EvalResult.Timeout -> {
                AppLog.error("js", "插件加载超时 ${result.limitMs}ms")
                null
            }

            is EvalResult.Failed -> null
        }
    }

    /** 读取脚本里 `tools()` 返回的工具清单。 */
    fun tools(scope: Scriptable, timeoutMs: Long = DEFAULT_EVAL_TIMEOUT_MS): List<JsTool> {
        val result = evalBounded(timeoutMs, abortScope(scope), scopeKey = scope) {
            lockedWithDeadline(lockFor(scope), timeoutMs, timeoutMs) {
                factory.call(ContextAction { cx ->
                    configure(cx)
                    val fn = ScriptableObject.getProperty(scope, "tools")
                    if (fn !is Function) return@ContextAction emptyList<JsTool>()
                    val array = fn.call(cx, scope, scope, arrayOf<Any?>()) as? NativeArray
                        ?: return@ContextAction emptyList<JsTool>()
                    val tools = mutableListOf<JsTool>()
                    val limit = minOf(array.length, MAX_TOOLS_ARRAY_SCAN.toLong()).toInt()
                    for (i in 0 until limit) {
                        val item = array.get(i, array)
                        if (item !is Scriptable) continue
                        val name = Context.toString(ScriptableObject.getProperty(item, "name"))
                        if (name.isBlank()) continue
                        val invoke = ScriptableObject.getProperty(item, "invoke")
                        if (invoke !is Function) continue
                        val description = Context.toString(ScriptableObject.getProperty(item, "description"))
                            .let { if (it == "undefined") "" else it }
                        val parameters = ScriptableObject.getProperty(item, "parameters")
                        val parametersJson = if (parameters is Scriptable) {
                            runCatching { NativeJSON.stringify(cx, scope, parameters, null, null) as? String }
                                .getOrNull() ?: VALID_EMPTY_SCHEMA
                        } else {
                            VALID_EMPTY_SCHEMA
                        }
                        // 可选 output 字段：缺失/非对象/ stringify 失败都按「未声明」处理
                        val output = ScriptableObject.getProperty(item, "output")
                        val outputJson = if (output is Scriptable) {
                            runCatching { NativeJSON.stringify(cx, scope, output, null, null) as? String }
                                .getOrNull().orEmpty()
                        } else {
                            ""
                        }
                        tools += JsTool(name, description, parametersJson, invoke, scope, outputJson)
                    }
                    tools
                    })
            }
        }
        return when (result) {
            is EvalResult.Ok -> result.value
            is EvalResult.Timeout -> {
                AppLog.error("js", "读取 tools() 清单超时 ${result.limitMs}ms")
                emptyList()
            }

            is EvalResult.Failed -> {
                AppLog.error("js", "读取 tools() 清单失败：${result.error.message}")
                emptyList()
            }
        }
    }

    /**
     * 调用某工具的 invoke 函数。
     *
     * 与 [load] / [tools] 不同，这里**超时抛 [JsEvalTimeout] 而不是返回兜底值**：把「脚本没跑完」
     * 伪造成一次正常调用、给模型返回半截结果，比明确报错更危险（模型会当成工具真的失败了）。
     */
    fun invoke(tool: JsTool, argsJson: String, timeoutMs: Long = DEFAULT_EVAL_TIMEOUT_MS): String {
        val lockWait = lockWaitFor(timeoutMs)
        val scopeLock = lockFor(tool.scope)
        // 外层兜底 = 排队上限 + 执行预算：执行预算从拿到锁后才开始计，见 lockedWithDeadline。
        val result = evalBounded(lockWait + timeoutMs, abortScope(tool.scope), scopeKey = tool.scope) {
            lockedWithDeadline(scopeLock, timeoutMs, lockWait) {
                factory.call(ContextAction { cx ->
                    configure(cx)
                    val args = runCatching {
                        jsonToScriptable(cx, tool.scope, Json.parseToJsonElement(argsJson))
                    }.getOrNull() ?: cx.newObject(tool.scope)
                    Context.toString(tool.function.call(cx, tool.scope, tool.scope, arrayOf<Any?>(args)))
                })
            }
        }
        return when (result) {
            is EvalResult.Ok -> result.value
            // 对外报调用方请求的预算，而不是「排队上限 + 预算」的外层兜底值
            is EvalResult.Timeout -> throw JsEvalTimeout(timeoutMs)
            is EvalResult.Failed -> throw result.error.asScriptFailure()
        }
    }

    /** 调用全局 `ui()`，把返回的界面描述转成 JSON 字符串；无 ui() 或超时返回 null。 */
    fun ui(scope: Scriptable, timeoutMs: Long = DEFAULT_EVAL_TIMEOUT_MS): String? {
        val result = evalBounded(timeoutMs, abortScope(scope), scopeKey = scope) {
            lockedWithDeadline(lockFor(scope), timeoutMs, timeoutMs) {
                factory.call(ContextAction { cx ->
                    configure(cx)
                    val fn = ScriptableObject.getProperty(scope, "ui")
                    if (fn !is Function) return@ContextAction null
                    val result = fn.call(cx, scope, scope, arrayOf<Any?>())
                    if (result == null || result === Undefined.instance || result === Scriptable.NOT_FOUND) {
                        return@ContextAction null
                    }
                    stringify(cx, scope, result)
                })
            }
        }
        return when (result) {
            is EvalResult.Ok -> result.value
            is EvalResult.Timeout -> {
                AppLog.error("js", "ui() 超时 ${result.limitMs}ms")
                null
            }

            is EvalResult.Failed -> {
                AppLog.error("js", "ui() 失败：${result.error.message}")
                null
            }
        }
    }

    /**
     * 调用全局 `uiAction(action, values)`。
     *
     * 与 [ui] 的区别是**不阻塞等锁**：界面线程（用户点按钮）拿到的是
     * [UiActionResult.Busy]，可以立刻提示「插件正忙」；阻塞等待会让一次
     * `host.http`（最长 30s）把界面交互整段挂住。
     */
    fun uiAction(
        scope: Scriptable,
        action: String,
        valuesJson: String,
        timeoutMs: Long = DEFAULT_EVAL_TIMEOUT_MS,
    ): UiActionResult {
        // 同一插件的锁被别的线程占着（该插件正在跑工具 / 长 HTTP）：立即返回 Busy，不排队。
        // 换插件锁后，其他插件的界面操作不再被本插件的长 HTTP 拖住。
        val scopeLock = lockFor(scope)
        if (scopeLock.isLocked) return UiActionResult.Busy
        val busySentinel = Any()
        val result = evalBounded(timeoutMs, abortScope(scope), scopeKey = scope) {
            if (!scopeLock.tryLock()) return@evalBounded busySentinel
            try {
                withDeadline(timeoutMs) {
                    factory.call(ContextAction { cx ->
                        configure(cx)
                        val fn = ScriptableObject.getProperty(scope, "uiAction")
                        if (fn !is Function) return@ContextAction NO_HANDLER
                        val values = runCatching {
                            jsonToScriptable(cx, scope, Json.parseToJsonElement(valuesJson))
                        }.getOrNull() ?: cx.newObject(scope)
                        val result = fn.call(cx, scope, scope, arrayOf<Any?>(action, values))
                        if (result == null || result === Undefined.instance || result === Scriptable.NOT_FOUND) {
                            return@ContextAction NO_HANDLER
                        }
                        stringify(cx, scope, result) ?: NO_HANDLER
                    })
                }
            } finally {
                scopeLock.unlock()
            }
        }
        return when (result) {
            is EvalResult.Ok -> when (val v = result.value) {
                busySentinel -> UiActionResult.Busy
                is String -> UiActionResult.Ok(v)
                else -> UiActionResult.NoHandler
            }

            is EvalResult.Timeout -> {
                AppLog.error("js", "uiAction 超时 ${result.limitMs}ms")
                UiActionResult.Busy
            }

            is EvalResult.Failed -> {
                AppLog.error("js", "uiAction 失败：${result.error.message}")
                UiActionResult.NoHandler
            }
        }
    }

    /**
     * 调用脚本上的任意全局函数（providerChat / providerModels / providerStart…）。
     *
     * 与 [invoke] 同口径：超时抛 [JsEvalTimeout]，脚本自身抛错原样上抛。
     * 函数不存在返回 null（调用方据此报「未实现」而不是「执行失败」）。
     *
     * 供应商对话可能跑几分钟，[timeoutMs] 必须显式给大值；默认 30s 只够 ui()/tools()。
     */
    fun callGlobal(
        scope: Scriptable,
        name: String,
        argsJson: String?,
        timeoutMs: Long = DEFAULT_EVAL_TIMEOUT_MS,
        onStreamEvent: ((String) -> Unit)? = null,
    ): String? {
        val lockWait = lockWaitFor(timeoutMs)
        val scopeLock = lockFor(scope)
        val result = evalBounded(lockWait + timeoutMs, abortScope(scope), scopeKey = scope) {
            val previousSink = streamEventSink.get()
            if (onStreamEvent != null) streamEventSink.set(onStreamEvent)
            try {
                lockedWithDeadline(scopeLock, timeoutMs, lockWait) {
                    factory.call(ContextAction { cx ->
                        configure(cx)
                        val fn = ScriptableObject.getProperty(scope, name)
                        if (fn !is Function) return@ContextAction null
                        val arg = if (argsJson.isNullOrBlank()) {
                            cx.newObject(scope)
                        } else {
                            runCatching {
                                jsonToScriptable(cx, scope, Json.parseToJsonElement(argsJson))
                            }.getOrNull() ?: cx.newObject(scope)
                        }
                        val out = fn.call(cx, scope, scope, arrayOf(arg))
                        if (out == null || out === Undefined.instance || out === Scriptable.NOT_FOUND) {
                            null
                        } else {
                            stringify(cx, scope, out)
                        }
                    })
                }
            } finally {
                if (previousSink == null) streamEventSink.remove() else streamEventSink.set(previousSink)
            }
        }
        return when (result) {
            is EvalResult.Ok -> result.value
            is EvalResult.Timeout -> throw JsEvalTimeout(timeoutMs)
            is EvalResult.Failed -> throw result.error.asScriptFailure()
        }
    }

    /** 脚本上是否存在某个全局函数（在沙箱与超时保护下检查，防止 getter 逃逸或卡死调用线程）。 */
    fun hasGlobal(scope: Scriptable, name: String, timeoutMs: Long = 500L): Boolean {
        val boundedMs = timeoutMs.coerceAtLeast(1L)
        val scopeLock = lockFor(scope)
        val result = evalBounded(boundedMs, onTimeout = null, scopeKey = scope) {
            // 在求值线程内原子尝试加锁，消除预检 unlock 与加锁之间的 TOCTOU 竞态
            if (!scopeLock.tryLock()) return@evalBounded false
            try {
                factory.call(ContextAction { cx ->
                    configure(cx)
                    ScriptableObject.getProperty(scope, name) is Function
                }) as Boolean
            } finally {
                scopeLock.unlock()
            }
        }
        return when (result) {
            is EvalResult.Ok -> result.value
            is EvalResult.Timeout, is EvalResult.Failed -> false
        }
    }

    /**
     * 把 Rhino 的原始失败统一成对外语义。目前只归一栈深超限：
     * 它的成因（脚本写成了无限递归）与修法（改脚本）都跟一般业务异常不同，
     * 混在 `JS 插件失败: Exceeded maximum stack depth` 里模型看不出该改什么。
     */
    private fun Throwable.asScriptFailure(): Throwable =
        if (isStackDepthExceeded()) JsStackOverflow(MAX_STACK_DEPTH) else this

    private fun stringify(cx: Context, scope: Scriptable, value: Any?): String? {
        val raw = runCatching { NativeJSON.stringify(cx, scope, value, null, null) as? String }
            .getOrNull() ?: return null
        if (raw.length <= MAX_RESULT_CHARS) return raw
        val suffix = "\n... [JS 返回 JSON 超过 $MAX_RESULT_CHARS 字符，已截断，原长 ${raw.length} 字符]"
        val headLimit = (MAX_RESULT_CHARS - suffix.length).coerceAtLeast(0)
        return raw.take(headLimit) + suffix
    }

    /** 把 JSON 递归转成 Rhino 对象，避免依赖 Rhino 自带的 JSON 解析。 */
    private fun jsonToScriptable(cx: Context, scope: Scriptable, element: JsonElement): Any? = when (element) {
        is JsonObject -> cx.newObject(scope).apply {
            element.forEach { (key, value) ->
                ScriptableObject.putProperty(this, key, jsonToScriptable(cx, scope, value))
            }
        }

        is JsonArray -> cx.newArray(scope, element.map { jsonToScriptable(cx, scope, it) }.toTypedArray())
        is JsonNull -> null
        is JsonPrimitive -> when {
            element.isString -> element.content
            element.booleanOrNull != null -> element.booleanOrNull
            else -> element.content.toDoubleOrNull()?.takeIf { it.isFinite() } ?: element.content
        }

        else -> null
    }

    private fun configure(cx: Context) {
        cx.setOptimizationLevel(-1)
        cx.setLanguageVersion(Context.VERSION_ES6)
        cx.instructionObserverThreshold = OBSERVER_THRESHOLD
        // 递归深度闸：指令观察器对纯递归不计数，没有这道闸就是 OOM（见 MAX_STACK_DEPTH 注释）。
        cx.maximumInterpreterStackDepth = MAX_STACK_DEPTH
        cx.setClassShutter(ClassShutter { false })
    }

    /**
     * 顶层作用域用安全版初始化：不挂 Packages / java / javax / org / com / edu / net 与 JavaAdapter。
     * 只靠 [ClassShutter] 挡「按类名找类」不够——脚本拿到宿主函数对象后仍可能走 LiveConnect
     * 反射链摸到 Java 侧，这里从源头上不放这些全局名字。
     */
    private fun newScope(cx: Context): Scriptable = cx.initSafeStandardObjects()

    /**
     * 可选字符串参数的安全取值。
     *
     * 不能用 [Context.toString]（即上方 `arg`）：它对 Rhino 的 `Undefined.instance` 返回字符串
     * `"undefined"`、对 null 返回 `"null"`，会把「插件没传这个参数」变成有内容的字符串，
     * 让宿主误以为插件真的声明了别名。这里只接受 String/Number/Boolean，其余（含 null、
     * Undefined、脚本对象）一律给空串。`arg` 本身保持不变，避免影响既有的必填参数调用。
     */
    private fun optArg(args: Array<Any?>, i: Int): String = when (val value = args.getOrNull(i)) {
        is String -> value
        is Number -> value.toString()
        is Boolean -> value.toString()
        else -> ""
    }

    private fun installHost(cx: Context, scope: Scriptable, bridge: HostBridge) {
        val host = cx.newObject(scope)
        fun fn(name: String, body: (Array<Any?>) -> Any?) {
            ScriptableObject.putProperty(host, name, JsFunction(body))
        }
        val arg: (Array<Any?>, Int) -> String = { args, index -> Context.toString(args.getOrNull(index)) }

        fn("log") { args -> bridge.log(arg(args, 0)); Undefined.instance }
        fn("kvGet") { args -> bridge.kvGet(arg(args, 0)) ?: Undefined.instance }
        fn("kvSet") { args -> bridge.kvSet(arg(args, 0), arg(args, 1)); Undefined.instance }
        fn("kvDel") { args -> bridge.kvDel(arg(args, 0)); Undefined.instance }
        fn("secureKvGet") { args -> bridge.secureKvGet(arg(args, 0)) ?: Undefined.instance }
        fn("secureKvSet") { args -> bridge.secureKvSet(arg(args, 0), arg(args, 1)); Undefined.instance }
        fn("secureKvDel") { args -> bridge.secureKvDel(arg(args, 0)); Undefined.instance }
        fn("wsList") { args -> bridge.workspaceList(arg(args, 0)) }
        fn("wsRead") { args -> bridge.workspaceRead(arg(args, 0)) }
        fn("wsWrite") { args -> bridge.workspaceWrite(arg(args, 0), arg(args, 1)) }
        fn("http") { args -> bridge.http(arg(args, 0), arg(args, 1), arg(args, 2), arg(args, 3)) }
        fn("httpLong") { args ->
            val timeout = clampHttpTimeout((args.getOrNull(4) as? Number)?.toLong() ?: 120_000L)
            bridge.httpLong(arg(args, 0), arg(args, 1), arg(args, 2), arg(args, 3), timeout)
        }
        fn("httpStream") { args ->
            val timeout = clampHttpTimeout((args.getOrNull(4) as? Number)?.toLong() ?: 300_000L)
            val onLine = args.getOrNull(5) as? Function
                ?: return@fn "错误: httpStream 缺少 onLine 回调"
            bridge.httpStream(arg(args, 0), arg(args, 1), arg(args, 2), arg(args, 3), timeout) { line ->
                val activeCx = Context.getCurrentContext() ?: cx
                onLine.call(activeCx, scope, host, arrayOf(line))
            }
        }
        fn("streamEmit") { args ->
            streamEventSink.get()?.invoke(arg(args, 0))
            Undefined.instance
        }
        fn("github") { args -> bridge.github(arg(args, 0), arg(args, 1), arg(args, 2), arg(args, 3)) }
        fn("openUrl") { args -> bridge.openUrl(arg(args, 0)) }
        fn("openAuthBrowser") { args -> bridge.openAuthBrowser(arg(args, 0), optArg(args, 1)) }
        fn("authResultRead") { args -> bridge.authResultRead(arg(args, 0), optArg(args, 1)) }

        ScriptableObject.putProperty(scope, "host", host)
    }

    private class JsFunction(private val body: (Array<Any?>) -> Any?) : BaseFunction() {
        override fun call(cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<Any?>): Any? =
            body(args)

        override fun getFunctionName(): String = "host"
    }
}
