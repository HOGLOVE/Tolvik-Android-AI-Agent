package com.mobileagent.device

import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "ForegroundPackageReader"

/** 取窗口焦点行：`mCurrentFocus` 是当前拿到焦点的窗口，`mFocusedApp` 是焦点所在应用。 */
private const val WINDOW_COMMAND = "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'"

/** 兜底：部分 ROM / 分屏场景下窗口 dump 里没有可解析的组件，改用 Activity 栈顶。 */
private const val ACTIVITY_COMMAND =
    "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'"

/**
 * 只认这几行。`mCurrentFocus` 在真实 dump 里排在最前，行序遍历时自然优先命中它；
 * 顺序不写死成固定优先级，是为了让「多行取第一个」的行为可预测（见单测）。
 */
private val FOCUS_KEYS = listOf("mCurrentFocus", "mFocusedApp", "mResumedActivity", "topResumedActivity")

/**
 * 组件写法 `包名/Activity`，Activity 可以是 `.MainActivity`、全限定名或带 `$` 的内部类。
 * 包名要求至少一个点，避免把 `u0`、`Window{abc123}` 之类的 token 当包名。
 */
private val COMPONENT = Regex("([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/[A-Za-z0-9_.\$]+")

/**
 * 读取「当前前台包名」，给 [ShellDeviceController]（Root / Shizuku 通道）做敏感应用守卫。
 *
 * 为什么 shell 通道需要自己判断：通道优先级是 Root → Shizuku → 无障碍，而 Root/Shizuku
 * 直接 `uiautomator dump` / `screencap` / `input ...`，完全不经过无障碍服务的节点树，
 * 也就绕过了 [AccessibilityDeviceController] 里的守卫。所以这里用一次 `dumpsys` 自己取
 * 前台包名，再交给 [SensitiveApps] 判定。
 *
 * 分两部分：
 * 1. [parseForegroundPackage] 纯函数：从 dumpsys 文本里抠包名，不依赖 android.*，可在 JVM 单测里跑；
 * 2. [foregroundPackage] 带 TTL 缓存的读取：同一秒内的多次操作只跑一次 dumpsys（性能见 [DEFAULT_TTL_MS]）。
 */
class ForegroundPackageReader(
    private val shell: ShellExecutor,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    /** 单调时钟（毫秒），注入以便单测控制 TTL 过期。 */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val logger: (String) -> Unit = { AppLog.info(TAG, it) }
) {

    private class Snapshot(val packageName: String?, val atMs: Long)

    /** 最近一次读取结果（可能为 null = 读不到），[atMs] 是读取时刻。 */
    @Volatile
    private var cached: Snapshot? = null

    /** 并发调用时只让一个协程真正去跑 dumpsys，其余等它写缓存。 */
    private val mutex = Mutex()

    /**
     * 当前前台包名；缓存命中（[ttlMs] 内）时不再执行 dumpsys。
     *
     * @param forceRefresh 读屏 / 截图这类泄露风险最高的操作传 true，强制重读（见 ShellDeviceController）。
     */
    suspend fun foregroundPackage(forceRefresh: Boolean = false): String? {
        val snapshot = cached
        if (!forceRefresh && snapshot != null && isFresh(snapshot)) return snapshot.packageName
        return mutex.withLock {
            val fresh = cached
            if (!forceRefresh && fresh != null && isFresh(fresh)) {
                fresh.packageName
            } else {
                val atMs = clock()
                val resolved = query()
                if (resolved == null) {
                    // fail-open：读不到包名就放行；仅做短时缓存（≤500ms）防抖，避免长 TTL 掩盖敏感应用
                    logger("无法解析前台包名（dumpsys 输出为空或格式不认识），本次按放行处理")
                }
                cached = Snapshot(resolved, atMs)
                resolved
            }
        }
    }

    /** 前台是否敏感应用（银行/密码管理器）。读不到包名时返回 false（fail-open）。 */
    suspend fun isForegroundSensitive(forceRefresh: Boolean = false): Boolean =
        SensitiveApps.isSensitive(foregroundPackage(forceRefresh))

    /** 丢弃缓存：刚拉起新界面（launchApp）后下一次必须重新读。 */
    fun invalidate() {
        cached = null
    }

    private fun isFresh(snapshot: Snapshot): Boolean {
        val age = clock() - snapshot.atMs
        val effectiveTtl = if (snapshot.packageName == null) minOf(ttlMs, 500L) else ttlMs
        return age in 0..effectiveTtl
    }

    private suspend fun query(): String? {
        parseForegroundPackage(execAndCollect(WINDOW_COMMAND))?.let { return it }
        return parseForegroundPackage(execAndCollect(ACTIVITY_COMMAND))
    }

    /**
     * 跑一条 shell 命令并返回合并输出；执行本身抛异常时返回空串（由调用方按「读不到」处理）。
     * 退出码不参与判断：`grep` 没匹配到就是 1，输出为空同样走 fail-open 日志。
     * 取消异常必须原样抛出，否则协程取消会被当成「读不到包名」吞掉。
     */
    private suspend fun execAndCollect(command: String): String = try {
        shell.exec(command).second
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger("执行 `$command` 失败：${e.message}")
        ""
    }

    companion object {

        /**
         * 缓存有效期：1 秒。
         *
         * 取舍：每次点击前都跑 `dumpsys window` 要多花 200~400ms（点击本身才 ~100ms），
         * 连续操作会明显变慢；而完全不缓存就等于把延迟翻倍。取 1 秒是「最多慢一拍」的折中：
         * 用户/Agent 在 1 秒内切换界面时可能读到上一帧的前台包名，故读屏与截图走强制刷新
         * （见 [foregroundPackage] 的 forceRefresh），只有手势与输入吃这份缓存。
         */
        const val DEFAULT_TTL_MS: Long = 1_000L

        /**
         * 从 `dumpsys window` / `dumpsys activity activities` 的文本里解析前台包名（纯函数）。
         *
         * 支持的输入形态：
         * ```
         *   mCurrentFocus=Window{3c9f6b2 u0 com.foo/com.foo.ui.MainActivity}
         *   mFocusedApp=ActivityRecord{1a2b3c u0 com.foo/.MainActivity t42}
         *   mResumedActivity: ActivityRecord{1a2b3c u0 com.foo/.MainActivity t42}
         * ```
         * 多行命中时取**第一个**能解析出组件的行（真实 dump 里 `mCurrentFocus` 在最前）。
         * 空输入、没有焦点行、`mCurrentFocus=null`、行里没有 `包名/Activity` 形态 → 返回 null。
         */
        fun parseForegroundPackage(dumpsys: String?): String? {
            if (dumpsys.isNullOrBlank()) return null
            for (line in dumpsys.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (FOCUS_KEYS.none { trimmed.contains(it) }) continue
                componentOf(trimmed)?.let { return it }
            }
            return null
        }

        /** 从一行里取 `包名/Activity` 的包名部分；没有则 null。 */
        private fun componentOf(line: String): String? =
            COMPONENT.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }
}
