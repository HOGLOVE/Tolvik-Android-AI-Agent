package com.mobileagent.ui.chat

import com.mobileagent.net.OpenAiClient
import com.mobileagent.voice.Speaker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 语音能力的生命周期管理（1.23.43 从 ChatViewModel 抽出）。
 *
 * 只管三件事：懒创建 TTS 引擎、朗读/停止、销毁。UI 状态不归这里——
 * 错误说明通过 [onError] 回调交给 ViewModel 落进 state，控制器本身可脱离
 * Android 框架单测（注入假的 [Speaker] 工厂即可）。
 */
internal class ChatSpeechController(
    /** 延迟创建：TTS 引擎初始化要几十毫秒，首屏不该等它。 */
    private val createSpeaker: () -> Speaker,
    private val onError: (String) -> Unit
) {

    private var speaker: Speaker? = null

    /** 朗读一条回复；失败说明回写到 UI。 */
    fun speak(text: String) {
        val engine = speaker ?: createSpeaker().also { speaker = it }
        engine.speak(text)?.let(onError)
    }

    fun stop() {
        speaker?.stop()
    }

    /**
     * 转写录音：上传到供应商的转写接口，返回文本。
     *
     * client 工厂也在这个 IO 上下文里执行——它会读设置、查 Key 池，
     * 放在主线程会多一次卡顿。异常原样抛给调用方，由 ViewModel 决定文案。
     */
    suspend fun transcribe(createClient: () -> OpenAiClient, file: File, model: String): String =
        withContext(Dispatchers.IO) { createClient().transcribe(file, model) }

    fun shutdown() {
        speaker?.shutdown()
        speaker = null
    }
}
