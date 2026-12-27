package com.mobileagent.ui.nav

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import com.mobileagent.ui.theme.Motion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.compose.runtime.remember
import com.mobileagent.MainActivity
import com.mobileagent.ServiceLocator
import com.mobileagent.share.SharePayload
import com.mobileagent.model.ThemeSettings
import com.mobileagent.ui.update.UpdateDialogHost
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun AppRoot(
    theme: ThemeSettings,
    pendingShare: StateFlow<SharePayload?>,
    onConsumeShare: () -> Unit,
    pendingCommand: StateFlow<String?>,
    onConsumeCommand: () -> Unit,
    /** 运行中通知带来的待打开会话 id（1.21.8 / O3）。 */
    pendingOpenSession: StateFlow<Long?>,
    onConsumeOpenSession: () -> Unit
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    // 共享型 ViewModel（ChatViewModel）的 owner 用宿主 Activity，不用 NavController 的图条目：
    // navigation-compose 2.8.5 是在组合之后的副作用里才 setGraph，首帧时 backQueue 为空，
    // getBackStackEntry(graph.id) 必抛 IllegalArgumentException（crash.txt 实证）。
    // Activity 由 setContent 经 ViewTreeViewModelStoreOwner 挂上，恒存在且与回退栈无关。
    // ⚠️ 必须在这里（NavHost 之外）取，否则拿到的是路由自己的 NavBackStackEntry。
    // LocalViewModelStoreOwner.current 在 lifecycle 2.8.x 是可空的，用 Context 兜一层。
    val sharedVmOwner: ViewModelStoreOwner =
        SharedViewModelScope.resolve(LocalViewModelStoreOwner.current, context as? ViewModelStoreOwner)
    val share by pendingShare.collectAsStateWithLifecycle()
    val command by pendingCommand.collectAsStateWithLifecycle()
    val openSessionId by pendingOpenSession.collectAsStateWithLifecycle()
    val updateManager = remember(context) { ServiceLocator.from(context).updateManager }

    LaunchedEffect(updateManager) {
        // 若用户刚在系统设置页授予「安装未知应用」权限并触发进程重建，优先恢复待装弹窗
        updateManager.resumePendingInstallIfReady()
        // 延迟 3 秒再做静默检查，避免冷启动首帧抢占主线程与网络带宽
        delay(3_000L)
        updateManager.checkForUpdate(manual = false)
    }

    LaunchedEffect(openSessionId) {
        if (openSessionId == null) return@LaunchedEffect
        // 只负责导航到位；真正的切会话在 ChatRoute 里做，因为 ChatViewModel 归它管
        navController.navigate("chat") {
            launchSingleTop = true
            popUpTo("chat") { inclusive = false }
        }
    }

    LaunchedEffect(command) {
        when (command) {
            MainActivity.ACTION_TERMINAL -> {
                navController.navigate("terminal") { launchSingleTop = true }
                onConsumeCommand()
            }

            // 回到根部的 chat 条目复用同一个 ChatViewModel：直接 navigate("chat") 会
            // 在设置页之上再压一个 chat，返回栈里出现两个 chat、各有自己的 VM
            MainActivity.ACTION_NEW_CHAT ->
                navController.navigate("chat") {
                    launchSingleTop = true
                    popUpTo("chat") { inclusive = false }
                }
        }
    }

    LaunchedEffect(share) {
        if (share != null) {
            navController.navigate("chat") {
                launchSingleTop = true
                popUpTo("chat") { inclusive = false }
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = "chat",
        // navigation-compose 默认是 700ms 交叉淡入淡出：整个过渡期里旧页面（聊天页 + 长列表）仍在组合，
        // 新页面又在做首帧组合与初始化，两边抢同一个主线程，就是「点按钮进别的页面会卡」的手感。
        // 改成短淡入 + 更短的淡出：旧页面早点退场，新页面的首帧压力也更早结束。
        enterTransition = { fadeIn(tween(Motion.normal)) },
        exitTransition = { fadeOut(tween(Motion.fast)) },
        popEnterTransition = { fadeIn(tween(Motion.normal)) },
        popExitTransition = { fadeOut(tween(Motion.fast)) }
    ) {
            composable("chat") {
                ChatRoute(
                    navController = navController,
                    theme = theme,
                    sharedVmOwner = sharedVmOwner,
                    share = share,
                    command = command,
                    onConsumeShare = onConsumeShare,
                    onConsumeCommand = onConsumeCommand,
                    pendingOpenSession = pendingOpenSession,
                    onConsumeOpenSession = onConsumeOpenSession
                )
            }
            appRoutes(
                navController = navController,
                sharedVmOwner = sharedVmOwner
            )
        }
    UpdateDialogHost(updateManager = updateManager)
}
