package com.mobileagent

import com.mobileagent.data.prefs.*
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.mobileagent.ui.chat.ChatProgressNotifier
import com.mobileagent.ui.chat.RunBridge
import com.mobileagent.ui.chat.ChatViewModel
import com.mobileagent.model.availableModels
import com.mobileagent.share.SharePayload
import com.mobileagent.share.parseShareIntent
import com.mobileagent.ui.theme.MobileAgentTheme
import com.mobileagent.model.ThemeSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import com.mobileagent.ui.nav.AppRoot

class MainActivity : ComponentActivity() {

    /** Activity 自己的 base context 也要按语言覆盖，否则 recreate() 后仍是旧语言。 */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.mobileagent.data.prefs.LanguageStore.wrap(newBase))
    }

    /** 从其他 App 分享进来的内容，等对话页来消费。 */
    private val pendingShare = MutableStateFlow<SharePayload?>(null)

    /** 快捷方式/磁贴等外部入口传入的一次性命令。 */
    private val pendingCommand = MutableStateFlow<String?>(null)

    /**
     * 由运行中通知点进来的待打开会话 id（1.21.8 / O3）。
     *
     * 单独一个流而不塞进 [pendingCommand]：命令是「做什么」，这里是「去哪儿」，
     * 两者要一起生效（先进对话页、再切会话），混用一个 String 得拼分隔符。
     */
    private val pendingOpenSession = MutableStateFlow<Long?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShareIntent(intent)
        handleCommandIntent(intent)
        handleOpenSessionIntent(intent)
        // 内置浏览器（AI 专用）：把窗口交给引擎当 WebView 宿主。
        // 不再有面向人的浏览器页面，WebView 挂在 DecorView 上并移出可视区。
        com.mobileagent.browser.BrowserEngine.bindActivity(this)
        // 进程上次被杀时残留的「运行中」常驻通知：启动即撤销，避免挂在通知栏上永远停不掉。
        ChatProgressNotifier.drop(this)
        setContent {
            val themeFlow = remember {
                ServiceLocator.from(applicationContext).settingsStore.themeSettings
            }
            val theme by themeFlow.collectAsStateWithLifecycle(ThemeSettings())

            MobileAgentTheme(settings = theme) {
                Surface {
                    AppRoot(
                        theme = theme,
                        pendingShare = pendingShare,
                        onConsumeShare = { pendingShare.value = null },
                        pendingCommand = pendingCommand,
                        onConsumeCommand = { pendingCommand.value = null },
                        pendingOpenSession = pendingOpenSession,
                        onConsumeOpenSession = { pendingOpenSession.value = null }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
        handleCommandIntent(intent)
        handleOpenSessionIntent(intent)
    }

    /**
     * 退到后台时主动解绑 Shizuku 的用户服务。
     *
     * 绑定是跨进程的，挂着不放会让「Shizuku 已就绪」的判定在用户撤销授权后仍短暂为真；
     * 下次真正要用时会重新绑定（[com.mobileagent.device.ShizukuShell.bind] 允许重绑）。
     */
    override fun onStop() {
        super.onStop()
        // 有活跃对话任务在后台运行时不解绑 Shizuku，避免打断后台设备/Shell 工具调用。
        if (!isChangingConfigurations && !RunBridge.hasActiveRuns()) {
            ServiceLocator.from(applicationContext).deviceControllerProvider.release()
        }
    }

    /**
     * Activity 结束时把 WebView 从窗口摘下来（1.21.29）。
     *
     * 引擎是进程级单例，握着已销毁 Activity 的 DecorView 会一起泄漏；这里只解绑宿主，
     * 标签页与页面状态保留，下次 [com.mobileagent.browser.BrowserEngine.bindActivity] 会重新挂上。
     */
    override fun onDestroy() {
        com.mobileagent.browser.BrowserEngine.unbindActivity(this)
        super.onDestroy()
    }

    private fun handleShareIntent(intent: Intent?) {
        parseShareIntent(intent, packageName)?.let { payload ->
            pendingShare.value = payload
            // 消费后清理 Intent，避免配置变更重建 Activity 时重复弹窗。
            intent?.action = null
            intent?.removeExtra(Intent.EXTRA_TEXT)
            intent?.removeExtra(Intent.EXTRA_STREAM)
            intent?.clipData = null
        }
    }

    private fun handleCommandIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_NEW_CHAT -> {
                pendingCommand.value = ACTION_NEW_CHAT
                intent.action = null
            }
            ACTION_TERMINAL -> {
                pendingCommand.value = ACTION_TERMINAL
                intent.action = null
            }
        }
    }

    /**
     * 运行中通知点进来：带上要打开的会话 id（1.21.8 / O3）。
     *
     * 只设 [pendingOpenSession]，不在这里直接切：ChatViewModel 归对话页所有，
     * Activity 拿不到它；由 `AppRoot` → `ChatRoute` 在组合里消费。
     */
    private fun handleOpenSessionIntent(intent: Intent?) {
        if (intent?.action != ACTION_OPEN_SESSION) return
        val id = intent.getLongExtra(EXTRA_SESSION_ID, -1L)
        if (id > 0L) pendingOpenSession.value = id
        // 消费掉 action，避免配置变更重建后重复触发
        intent.action = null
    }

    companion object {
        const val ACTION_NEW_CHAT = "com.mobileagent.action.NEW_CHAT"
        const val ACTION_TERMINAL = "com.mobileagent.action.TERMINAL"

        /** 运行中通知的点击入口；[EXTRA_SESSION_ID] 指定要打开的会话。 */
        const val ACTION_OPEN_SESSION = "com.mobileagent.action.OPEN_SESSION"
        const val EXTRA_SESSION_ID = "com.mobileagent.extra.SESSION_ID"
    }
}
