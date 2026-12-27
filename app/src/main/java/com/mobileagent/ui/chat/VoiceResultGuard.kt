package com.mobileagent.ui.chat

/**
 * 模型转写的结果是否仍应写回输入框（1.23.14）。
 *
 * 转写是异步网络请求，期间用户可能切到别的会话。结果属于**发起转写时**的会话：
 * 会话已变就不能写进现在这个会话的输入框，否则用户会在不相干的对话里看到一段陌生文字，
 * 甚至不假思索地发出去。
 */
internal fun shouldApplyVoiceResult(originSessionId: Long?, currentSessionId: Long?): Boolean =
    originSessionId == currentSessionId
