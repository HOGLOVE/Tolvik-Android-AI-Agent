package com.mobileagent.ui.chat

/**
 * 思考段（reasoning）的状态位。
 *
 * 分工：文本归 [ChatUiState.thinkingDraft]，这里只管「这一段还在不在流、已经花了多久」两个状态位。
 * 拆开的原因是草稿文本只能按 token 累积，而折叠/展开、标题文案只关心这两个布尔与毫秒值；
 * 混在文本里判断（草稿非空＝还在想）在「思考结束、转入工具执行或正文输出」时必然判错，
 * 卡片会一直显示「思考中…」并保持展开。
 */

/**
 * 开启一个新的思考段：标记为流式、清掉上一次的耗时。
 *
 * 不动 [ChatUiState.thinkingDraft]：草稿文本由调用方按 token 累积，起止只影响展示状态。
 */
internal fun ChatUiState.startThinkingSegment(): ChatUiState =
    copy(thinkingStreaming = true, thinkingMs = null)

/**
 * 结束当前思考段并记下耗时。
 *
 * 不动 [ChatUiState.thinkingDraft]：思考结束后草稿仍留在屏上，界面据此把卡片收成一行
 * 「思考了 X 秒」，用户点开还能看完内容。
 *
 * @param elapsedMs 这一段从首颗 token 到结束的毫秒数；null = 没有可算的起点（没想过/已清理），
 *        界面会退化成不带秒数的「思考」标题。
 */
internal fun ChatUiState.finishThinkingSegment(elapsedMs: Long?): ChatUiState =
    copy(thinkingStreaming = false, thinkingMs = elapsedMs)