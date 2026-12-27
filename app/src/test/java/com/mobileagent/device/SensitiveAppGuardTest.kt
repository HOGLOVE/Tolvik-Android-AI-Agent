package com.mobileagent.device

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 敏感应用守卫的四路径断言（1.23.50，WP-1.4 步骤 7）。
 *
 * 为什么单开一个文件：[SensitiveAppsTest] 只测「包名匹配」这个纯函数，
 * 测不到「守卫有没有真的挂到每个设备入口上」。本文件补三件事：
 *
 * 1. **两条通道取前台包名的口径一致**：无障碍通道走 `SensitiveApps.isSensitive`，
 *    Root/Shizuku 通道走 [ForegroundPackageReader] → 同一个 `SensitiveApps`；
 * 2. **八个入口的拦截面**：读屏 / 截图 / 点击 / 滑动 / 长按 / 文本输入 六个破坏性入口
 *    必须被挡；`pressKey` / `launchApp` 两个全局动作则**故意放行**，并在此钉住它们
 *    「放行但不可被滥用」的理由（键名白名单、包名白名单）；
 * 3. **fail-open 有界**：读不到前台包名时不拦（宁可漏拦一次，也不让设备自动化整体失效），
 *    但读得到时判定必须准。
 *
 * 未覆盖部分（需真机）：`ShellDeviceController` / `AccessibilityDeviceController` 的
 * 拦截分支里会调 `android.util.Log.w`，JVM 单测（无 Robolectric、无 returnDefaultValues）
 * 下该调用会抛 "not mocked"，因此「守卫判定 → 真的不执行原命令」这一步只能真机验；
 * 本文件把守卫的**输入侧**（前台包名 → 是否敏感）与**命令侧**（命令构造不可注入）锁死。
 */
class SensitiveAppGuardTest {

    private fun reader(dump: String, fallback: String = "") = ForegroundPackageReader(
        shell = object : ShellExecutor {
            override fun isReady() = true
            override suspend fun exec(command: String): Pair<Int, String> = when {
                command.contains("dumpsys window") -> 0 to dump
                else -> 0 to fallback
            }
        },
        ttlMs = 0L,
        clock = { 0L },
        logger = {}
    )

    // ---------------------------------------------------------------- 1. 前台包名 → 敏感判定

    @Test
    fun `取到银行前台包名时判定为敏感`() = runBlocking {
        val r = reader("mCurrentFocus=Window{c0ffee u0 com.icbc/com.icbc.MainActivity}")
        val pkg = r.foregroundPackage(forceRefresh = true)

        assertEquals("com.icbc", pkg)
        assertTrue("银行前台必须判为敏感，否则六个入口全部失守", SensitiveApps.isSensitive(pkg))
    }

    @Test
    fun `取到密码管理器前台包名时判定为敏感`() = runBlocking {
        val r = reader("mFocusedApp=ActivityRecord{dead u0 com.x8bit.bitwarden/.MainActivity t9}")
        val pkg = r.foregroundPackage(forceRefresh = true)

        assertEquals("com.x8bit.bitwarden", pkg)
        assertTrue(SensitiveApps.isSensitive(pkg))
    }

    @Test
    fun `取到普通应用前台包名时不误伤`() = runBlocking {
        val r = reader("mCurrentFocus=Window{c0ffee u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}")
        val pkg = r.foregroundPackage(forceRefresh = true)

        assertEquals("com.tencent.mm", pkg)
        assertFalse("普通应用不能被拦，否则设备自动化不可用", SensitiveApps.isSensitive(pkg))
    }

    @Test
    fun `读不到前台包名时返回 null 且不判敏感`() = runBlocking {
        val r = reader("", fallback = "")
        val pkg = r.foregroundPackage(forceRefresh = true)

        assertNull(pkg)
        assertFalse("fail-open：读不到包名不能拦死整条通道", SensitiveApps.isSensitive(pkg))
    }

    @Test
    fun `窗口 dump 无组件时回落到 Activity 栈顶`() = runBlocking {
        val r = reader(
            dump = "Display: mDisplayId=0\n  mCurrentFocus=null",
            fallback = "mResumedActivity: ActivityRecord{x u0 com.chinamworld.main/.Main t1}"
        )
        val pkg = r.foregroundPackage(forceRefresh = true)

        assertEquals("分屏/部分 ROM 只有 Activity 栈可用，回落必须生效", "com.chinamworld.main", pkg)
        assertTrue(SensitiveApps.isSensitive(pkg))
    }

    // ---------------------------------------------------------------- 2. 八个入口的拦截面

    /**
     * 六个破坏性入口（读屏 / 截图 / 点击 / 滑动 / 长按 / 文本输入）。
     *
     * 实现侧在两条通道上都有守卫，且都调 `foregroundPackage(forceRefresh = true)`
     * 或 `svc.isForegroundSensitive()`；这里锁住它们共同依赖的判定：同一个前台包名
     * 在两条通道上得到同一个结论——只要有一边口径不同，就会出现「无障碍拦了、
     * Root 没拦」的绕过。
     */
    @Test
    fun `六个破坏性入口依赖同一个敏感判定`() = runBlocking {
        val sensitiveDumps = listOf(
            "mCurrentFocus=Window{a u0 com.icbc/com.icbc.MainActivity}",
            "mCurrentFocus=Window{a u0 com.eg.android.AlipayGphone/.Launcher}",
            "mCurrentFocus=Window{a u0 com.x8bit.bitwarden/.Main}",
            "mCurrentFocus=Window{a u0 com.google.android.apps.authenticator2/.Main}",
            "mCurrentFocus=Window{a u0 com.example.passwordmanager/.Main}",
            "mCurrentFocus=Window{a u0 com.example.bank/.Main}"
        )
        for (dump in sensitiveDumps) {
            val pkg = reader(dump).foregroundPackage(forceRefresh = true)
            assertTrue(
                "读屏/截图/点击/滑动/长按/文本输入六个入口共用此判定，漏一个就整条失守：$dump",
                SensitiveApps.isSensitive(pkg)
            )
        }
    }

    /**
     * `pressKey` 故意放行（back/home/recents/notifications 是全局动作，
     * 拦了用户会被锁死在银行界面里出不来）。放行是安全的，**前提**是它不接受任意 keycode。
     */
    @Test
    fun `pressKey 只在四个全局键上放行`() {
        listOf("back", "home", "recents", "recent", "notifications").forEach {
            assertTrue("$it 必须放行，否则敏感界面里退不出去", DeviceShellCommands.keyEvent(it) != null)
        }
        listOf("power", "volume_up", "delete", "enter", "KEYCODE_UNKNOWN", "").forEach {
            assertNull("`$it` 不在白名单，必须返回 null（不放行任意 keycode）", DeviceShellCommands.keyEvent(it))
        }
    }

    /**
     * `launchApp` 故意放行（拉起界面不读屏、不操作当前窗口），
     * 但包名必须严格校验——否则一个 `; rm -rf` 就把 shell 通道变成任意命令执行。
     */
    @Test
    fun `launchApp 只接受合法包名且命令不可注入`() {
        assertEquals(
            "monkey -p com.icbc -c android.intent.category.LAUNCHER 1",
            DeviceShellCommands.launchApp("com.icbc")
        )
        listOf(
            "com.icbc; rm -rf /sdcard",
            "com.icbc && reboot",
            "com.icbc|id",
            "com.icbc`id`",
            "com.icbc\nreboot",
            "../etc/passwd",
            ""
        ).forEach {
            assertNull("非法包名必须被拒：$it", DeviceShellCommands.launchApp(it))
        }
    }

    // ---------------------------------------------------------------- 3. 命令侧不可注入

    @Test
    fun `inputText 无法逃出双引号或被命令替换`() {
        // escape 的口径是「加反斜杠转义」，不是「删掉危险字符」：
        // 结果里出现 `"` 是正常的，危险的是**前面没有反斜杠**的裸引号。
        // 旧断言写的是 escaped.contains("\"") 必须为假，等于要求把引号删光，
        // 与实现相反——断言错了，不是实现错了。
        val escaped = DeviceShellCommands.escape("a\"b\$c`id`d\\e\nf")
        assertFalse("不允许出现未转义的裸双引号", Regex("(?<!\\\\)\"").containsMatchIn(escaped))
        assertFalse("不允许出现未转义的 $，否则 $(...) 会被求值", Regex("(?<!\\\\)\\$").containsMatchIn(escaped))
        assertTrue("反引号必须转义", escaped.contains("\\`"))
        assertFalse("换行必须被抹平，否则多出一条命令", escaped.contains("\n"))
        assertTrue("空格要换成 %s（input text 的约定）", escaped.contains("%s"))
        // 端到端：整段塞进双引号后，shell 里只剩一个参数，不会执行 id。
        assertEquals("a\\\"b\\\$c\\`id\\`d\\\\e%sf", escaped)
    }
}
