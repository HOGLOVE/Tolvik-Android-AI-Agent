package com.mobileagent.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/** 回答朗读：TextToSpeech 的轻量包装。 */
class Speaker(context: Context) {

    private val lock = Any()
    private var engine: TextToSpeech? = null
    private var initOk = false
    private var ready = false
    private var released = false

    init {
        val created = TextToSpeech(context.applicationContext) { status ->
            synchronized(lock) {
                if (released) return@TextToSpeech
                val ok = status == TextToSpeech.SUCCESS
                initOk = ok
                if (ok) {
                    runCatching { engine?.language = Locale.getDefault() }
                }
                ready = ok && !released
            }
        }
        synchronized(lock) {
            if (released) {
                runCatching { created.shutdown() }
            } else {
                engine = created
                if (initOk) {
                    runCatching { created.language = Locale.getDefault() }
                }
            }
        }
    }

    /** 朗读；返回给用户看的错误说明，成功返回 null。 */
    fun speak(text: String): String? = synchronized(lock) {
        val tts = engine ?: return "朗读不可用"
        if (!ready) return "朗读引擎还在初始化，请稍后再试"
        val plain = speechText(text)
        if (plain.isBlank()) return "没有可朗读的内容"
        tts.stop()
        val maxLen = TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(1000)
        var offset = 0
        var chunkIndex = 0
        while (offset < plain.length) {
            var end = (offset + maxLen).coerceAtMost(plain.length)
            if (end < plain.length && end > offset + 1 && Character.isHighSurrogate(plain[end - 1])) {
                end -= 1
            }
            val chunk = plain.substring(offset, end)
            val queueMode = if (chunkIndex == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val code = tts.speak(chunk, queueMode, null, "${UTTERANCE_ID}_$chunkIndex")
            if (code != TextToSpeech.SUCCESS) return "朗读启动失败"
            offset = end
            chunkIndex++
        }
        null
    }

    fun stop() {
        synchronized(lock) {
            runCatching { engine?.stop() }
        }
    }

    fun shutdown() {
        val current = synchronized(lock) {
            released = true
            ready = false
            engine.also { engine = null }
        }
        runCatching { current?.stop() }
        runCatching { current?.shutdown() }
    }

    private companion object {
        const val UTTERANCE_ID = "tolvik-message"
    }
}
