package com.mobileagent.ui.nav

import androidx.lifecycle.ViewModelStoreOwner
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController

/**
 * 除对话首页外的 26 个路由，按域拆到三个文件：
 * - [accountRoutes]：设置、账户、模型与工具配置
 * - [assistantRoutes]：助手、记忆、语音、子代理、设备自动化、Linux、扩展、定时任务
 * - [workspaceRoutes]：搜索、分支对比、终端与工作区
 *
 * 原先 27 个路由串在一个 628 行的函数里。拆分的只是函数边界，
 * 路由路径、参数、ViewModel owner 与副作用顺序均未改动。
 *
 * [sharedVmOwner] 传宿主 Activity：search 路由必须复用 chat 的那份 ChatViewModel，
 * 否则 `openSessionAt` 只改到搜索页自己的实例（详见 [workspaceRoutes] 内注释）。
 */
internal fun NavGraphBuilder.appRoutes(
    navController: NavHostController,
    sharedVmOwner: ViewModelStoreOwner
) {
    accountRoutes(navController)
    assistantRoutes(navController)
    workspaceRoutes(navController, sharedVmOwner)
}
