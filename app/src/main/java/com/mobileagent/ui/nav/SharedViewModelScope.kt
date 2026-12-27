package com.mobileagent.ui.nav

import androidx.lifecycle.ViewModelStoreOwner

/**
 * NavHost 里共享 ViewModel 的 owner 取法。
 *
 * 历史坑（crash.txt 实证，2026-10-18 01:57）：`navController.getBackStackEntry(navController.graph.id)`
 * 会在**首帧组合**就抛 `IllegalArgumentException: No destination with ID 0 is on the
 * NavController's back stack. The current destination is null`。
 *
 * 反编译 navigation-compose 2.8.5 确认：
 * - `NavController.getBackStackEntry(int)` 就是在 backQueue 里反序找 `destination.id == 传入id`，
 *   找不到即抛；报错文本里的 `current destination is null` 说明 backQueue 为空，即 graph 尚未 set。
 * - `NavHostKt.NavHost(...)` 是在组合**之后的副作用**里才调 `NavHostController.setGraph(graph)`
 *   （字节码 offset 786，位于 DisposableEffect 区）。所以首帧进 `composable("chat")` 内容 lambda 时，
 *   backQueue 一定是空的 → 必抛。
 *
 * 正确做法：用宿主 Activity（AppRoot 顶层取 `LocalViewModelStoreOwner.current`，由
 * `ComponentActivity.setContent` 经 `ViewTreeViewModelStoreOwner` 挂上）作为 owner。
 * 它恒存在、与 NavController 的 backQueue 状态无关，chat / search 各路由取到的是同一份实例。
 *
 * 注意：**必须在 NavHost 之外取** `LocalViewModelStoreOwner.current`。一旦进了 `composable { }`
 * 内容 lambda，它会被换成该路由自己的 NavBackStackEntry，chat / search 又会分裂成两个 VM。
 */
internal object SharedViewModelScope {

    /**
     * 解析「跨路由共享」的 ViewModelStoreOwner。
     *
     * @param hostOwner NavHost 外层的 owner（宿主 Activity，首选）
     * @param fallbackOwner 兜底 owner（宿主 Context，仅当 hostOwner 缺失时用）
     * @return 非空 owner
     * @throws IllegalStateException 两者都缺失——正常链路不会发生，发生即编程错误
     */
    fun resolve(
        hostOwner: ViewModelStoreOwner?,
        fallbackOwner: ViewModelStoreOwner? = null
    ): ViewModelStoreOwner =
        hostOwner ?: fallbackOwner ?: error(
            "拿不到共享 ChatViewModel 的 ViewModelStoreOwner：宿主 Activity 与兜底 Context 均缺失"
        )
}
