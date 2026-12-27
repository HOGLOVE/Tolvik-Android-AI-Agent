package com.mobileagent.agent.sidecar

import com.mobileagent.model.AppSettings

/**
 * 旁路能力的**设置展示层**（P2 第 1 步）。
 *
 * 只保留一件事：[sidecarEnabledFor]，供 `SettingsTool` 把四项开关的实际生效值报给用户/模型。
 *
 * 为什么这里只剩一个薄封装：判定语义（含「记忆抽取只认 autoMemory」这条特例）必须只有一处实现，
 * 即 [isSidecarEnabled]（见 SidecarConfig.kt）。设置展示若自己再写一遍 `when`，
 * 一旦某天语义改动漏改第二处，就会出现「工具说开着、实际没跑」的漂移——
 * 而这类漂移用户只能靠账单发现。所以这里直接委托。
 *
 * 历史说明：本文件早先还导出过 `sidecarPromptsOf()`，与 [effectiveSidecarPrompts] 重复实现了
 * 「覆盖 + 默认」的合并（且那一份会连素材一起顶掉，与约定不符）。已删除，避免两套合并规则并存。
 */
fun AppSettings.sidecarEnabledFor(kind: SidecarKind): Boolean = isSidecarEnabled(kind)
