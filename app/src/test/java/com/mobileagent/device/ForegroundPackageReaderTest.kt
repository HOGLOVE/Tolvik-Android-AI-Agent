package com.mobileagent.device

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ForegroundPackageReader] 单测：
 * ① dumpsys 文本解析（纯函数，覆盖 mCurrentFocus / mFocusedApp / mResumedActivity / 多行 / 异常）；
 * ② 包名提取（`com.foo/.MainActivity` 这种带斜杠的组件写法）；
 * ③ TTL 缓存与 fail-open（用假 shell + 假时钟，不碰 android.*）。
 */
class ForegroundPackageReaderTest {

    private fun parse(text: String?): String? = ForegroundPackageReader.parseForegroundPackage(text)

    // ---------- ① 解析：三种焦点行 ----------

    @Test
    fun parsesCurrentFocusLine() {
        val dump = "  mCurrentFocus=Window{3c9f6b2 u0 com.foo/com.foo.ui.MainActivity}"
        assertEquals("com.foo", parse(dump))
    }

    @Test
    fun parsesFocusedAppLine() {
        val dump = "  mFocusedApp=ActivityRecord{1a2b3c u0 com.bar.app/.MainActivity t42}"
        assertEquals("com.bar.app", parse(dump))
    }

    @Test
    fun parsesResumedActivityLine() {
        val dump = "    mResumedActivity: ActivityRecord{e5f u0 com.android.chrome/" +
            "org.chromium.chrome.browser.ChromeTabbedActivity t7}"
        assertEquals("com.android.chrome", parse(dump))
    }

    @Test
    fun parsesTopResumedActivityLine() {
        val dump = "  topResumedActivity=ActivityRecord{9c1 u0 com.tencent.mm/.ui.LauncherUI t3}"
        assertEquals("com.tencent.mm", parse(dump))
    }

    /** 真实 dump 片段：无关行很多，只认焦点行。 */
    @Test
    fun ignoresUnrelatedLinesInRealDump() {
        val dump = """
            WINDOW MANAGER WINDOWS (dumpsys window windows)
              Display: mDisplayId=0
                mCurrentFocus=Window{c0ffee u0 com.example.app/com.example.app.HomeActivity}
                mFocusedApp=ActivityRecord{dead u0 com.example.app/.HomeActivity t9}
              mTopFullscreenOpaqueWindowState=Window{beef u0 com.example.app/com.example.app.HomeActivity}
        """.trimIndent()
        assertEquals("com.example.app", parse(dump))
    }

    // ---------- ② 多行取第一个 ----------

    @Test
    fun takesFirstParsableLineWhenMultipleMatches() {
        val dump = """
            mCurrentFocus=Window{aaa u0 com.first/com.first.MainActivity}
            mFocusedApp=ActivityRecord{bbb u0 com.second/.MainActivity t1}
            mResumedActivity: ActivityRecord{ccc u0 com.third/.MainActivity t2}
        """.trimIndent()
        assertEquals("com.first", parse(dump))
    }

    /** 首行是 `mCurrentFocus=null`（锁屏/切换瞬间常见）时，回落到下一行。 */
    @Test
    fun fallsBackToNextLineWhenFirstIsNullFocus() {
        val dump = """
            mCurrentFocus=null
            mFocusedApp=ActivityRecord{bbb u0 com.second/.MainActivity t1}
        """.trimIndent()
        assertEquals("com.second", parse(dump))
    }

    // ---------- ③ 包名带斜杠 ----------

    @Test
    fun extractsPackageFromSlashComponent() {
        // 简写 Activity（.MainActivity）
        assertEquals("com.foo", parse("mCurrentFocus=Window{x u0 com.foo/.MainActivity}"))
        // 全限定 Activity
        assertEquals("com.foo", parse("mCurrentFocus=Window{x u0 com.foo/com.foo.MainActivity}"))
        // 内部类
        assertEquals("com.foo", parse("mFocusedApp=ActivityRecord{x u0 com.foo/com.foo.Main\$Inner t1}"))
        // 包名里带数字与下划线
        assertEquals("com.a1_b.c2", parse("mCurrentFocus=Window{x u0 com.a1_b.c2/.Main}"))
    }

    // ---------- ④ 格式异常 → null ----------

    @Test
    fun returnsNullOnMalformedInput() {
        assertNull(parse(null))
        assertNull(parse(""))
        assertNull(parse("   \n \t "))
        // 没有任何焦点行
        assertNull(parse("Display: mDisplayId=0\n  some random text"))
        // 焦点行但没有「包名/Activity」形态
        assertNull(parse("mCurrentFocus=null"))
        assertNull(parse("mCurrentFocus=Window{abc u0 Application Not Responding: com.foo}"))
        // 只有关键字、没有组件
        assertNull(parse("mFocusedApp=\nmResumedActivity:"))
    }

    // ---------- ⑤ 与黑名单联动（解析结果直接喂给 SensitiveApps） ----------

    @Test
    fun parsedPackageFeedsSensitiveCheck() {
        val bank = parse("mCurrentFocus=Window{x u0 com.icbc/com.icbc.ui.LauncherActivity}")
        assertEquals("com.icbc", bank)
        assertTrue(SensitiveApps.isSensitive(bank))

        val normal = parse("mCurrentFocus=Window{x u0 com.android.settings/.Settings}")
        assertEquals("com.android.settings", normal)
        assertFalse(SensitiveApps.isSensitive(normal))
    }

    // ---------- ⑥ TTL 缓存 / fail-open ----------

    /** 假 shell：记录调用次数与命令，可返回固定输出。 */
    private class FakeShell(var reply: Pair<Int, String>) : ShellExecutor {
        val commands = mutableListOf<String>()
        override fun isReady(): Boolean = true
        override suspend fun exec(command: String): Pair<Int, String> {
            commands += command
            return reply
        }
    }

    private fun reader(
        shell: ShellExecutor,
        now: () -> Long,
        ttlMs: Long = ForegroundPackageReader.DEFAULT_TTL_MS
    ) = ForegroundPackageReader(shell = shell, ttlMs = ttlMs, clock = now, logger = {})

    @Test
    fun cachesResultWithinTtl() = runBlocking {
        var now = 1_000L
        val shell = FakeShell(0 to "mCurrentFocus=Window{x u0 com.foo/.Main}")
        val reader = reader(shell, { now })

        assertEquals("com.foo", reader.foregroundPackage())
        assertEquals("com.foo", reader.foregroundPackage())
        assertEquals("com.foo", reader.foregroundPackage())
        // 1 秒内只跑一次 dumpsys（手势/输入都吃这份缓存）
        assertEquals(1, shell.commands.size)

        // 过了 TTL 重新读
        now += ForegroundPackageReader.DEFAULT_TTL_MS + 1
        assertEquals("com.foo", reader.foregroundPackage())
        assertEquals(2, shell.commands.size)
    }

    @Test
    fun forceRefreshBypassesCache() = runBlocking {
        val now = 1_000L
        val shell = FakeShell(0 to "mCurrentFocus=Window{x u0 com.foo/.Main}")
        val reader = reader(shell, { now })

        reader.foregroundPackage()
        reader.foregroundPackage(forceRefresh = true)
        assertEquals(2, shell.commands.size)
    }

    @Test
    fun invalidateForcesReread() = runBlocking {
        val now = 1_000L
        val shell = FakeShell(0 to "mCurrentFocus=Window{x u0 com.foo/.Main}")
        val reader = reader(shell, { now })

        reader.foregroundPackage()
        reader.invalidate()
        reader.foregroundPackage()
        assertEquals(2, shell.commands.size)
    }

    @Test
    fun fallsBackToActivityDumpWhenWindowHasNoFocus() = runBlocking {
        val now = 1_000L
        // window dump 无输出 → 再试 activity dump
        val shell = object : ShellExecutor {
            val commands = mutableListOf<String>()
            override fun isReady() = true
            override suspend fun exec(command: String): Pair<Int, String> {
                commands += command
                return if (command.contains("dumpsys window")) {
                    1 to ""
                } else {
                    0 to "mResumedActivity: ActivityRecord{x u0 com.bar/.Main t1}"
                }
            }
        }
        val reader = reader(shell, { now })
        assertEquals("com.bar", reader.foregroundPackage())
        assertEquals(2, shell.commands.size)
    }

    /** fail-open：读不到包名 → null / 不敏感（放行），且不会无休止重试（TTL 内只试一次）。 */
    @Test
    fun failsOpenWhenPackageUnreadable() = runBlocking {
        var now = 1_000L
        val shell = FakeShell(1 to "")
        val reader = reader(shell, { now })

        assertNull(reader.foregroundPackage())
        assertFalse(reader.isForegroundSensitive())
        // window + activity 各一次，之后 TTL 内不再重试
        assertEquals(2, shell.commands.size)
        reader.isForegroundSensitive()
        assertEquals(2, shell.commands.size)
    }

    @Test
    fun detectsSensitiveForeground() = runBlocking {
        var now = 1_000L
        val shell = FakeShell(0 to "mCurrentFocus=Window{x u0 com.x8bit.bitwarden/.MainActivity}")
        val reader = reader(shell, { now })

        assertTrue(reader.isForegroundSensitive())
        // 缓存命中时仍按敏感处理（不会因为「上次是敏感」就放过）
        assertTrue(reader.isForegroundSensitive())
        assertEquals(1, shell.commands.size)

        // 用户切走普通应用、缓存过期后重读 → 不再敏感
        shell.reply = 0 to "mCurrentFocus=Window{x u0 com.android.settings/.Settings}"
        now += ForegroundPackageReader.DEFAULT_TTL_MS + 1
        assertFalse(reader.isForegroundSensitive())
        assertEquals(2, shell.commands.size)
    }

    /** 并发调用只应触发一次 dumpsys（Mutex 保护）。 */
    @Test
    fun concurrentCallsShareSingleDumpsys() = runBlocking {
        val now = 1_000L
        val shell = FakeShell(0 to "mCurrentFocus=Window{x u0 com.foo/.Main}")
        val reader = reader(shell, { now })

        val results = (1..8).map { async { reader.foregroundPackage() } }.awaitAll()
        assertTrue(results.all { it == "com.foo" })
        assertEquals(1, shell.commands.size)
    }
}
