package com.mobileagent.ui.nav

import androidx.navigation.NavHostController
import com.mobileagent.util.AppLog

/**
 * 对所有二级页面统一的安全返回：正常情况下只弹一层；返回栈意外为空时回到聊天根页，
 * 避免 NavController 当前目的地变为 null 后 Compose 内容区永久空白。
 */
internal fun NavHostController.popBackStackOrChat(): Boolean {
    if (popBackStack()) return true

    AppLog.info("TolvikNavigation", "popBackStack returned false; restoring chat root")
    val rootId = runCatching { graph.id }.getOrNull()
    if (rootId != null) {
        val restored = runCatching {
            navigate("chat") {
                launchSingleTop = true
                popUpTo(rootId) { inclusive = true }
            }
        }.isSuccess
        if (restored) return true
    }

    // 图栈状态异常时仍尝试直接导航；失败会留在日志中，不再悄悄吞掉。
    return runCatching {
        navigate("chat") { launchSingleTop = true }
        true
    }.onFailure {
        AppLog.error("TolvikNavigation", "failed to restore chat root", it)
    }.getOrDefault(false)
}
