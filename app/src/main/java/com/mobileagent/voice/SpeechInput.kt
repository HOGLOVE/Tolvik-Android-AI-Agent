package com.mobileagent.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/** 系统语音识别的包装：边听边出文本，结束时给出最终结果。 */
class SpeechInput(context: Context) {

    private val appContext: Context = context.applicationContext ?: context

    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    private var onResult: ((String) -> Unit)? = null

    fun isAvailable(): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(appContext) }.getOrDefault(false)

    fun start(onResult: (String) -> Unit) {
        if (!isAvailable()) {
            _error.value = "设备没有可用的系统语音识别，可在 设置 → 语音 里改用「模型转写」"
            return
        }
        this.onResult = onResult
        _error.value = null
        _partial.value = ""

        val instance = recognizer ?: runCatching {
            SpeechRecognizer.createSpeechRecognizer(appContext).also {
                it.setRecognitionListener(listener)
                recognizer = it
            }
        }.getOrElse { error ->
            _error.value = "无法启动系统语音识别：${error.message ?: error::class.simpleName}"
            return
        }

        val started = runCatching { instance.startListening(recognizerIntent()) }
        if (started.isFailure) {
            // 权限被系统回收或识别服务异常时 startListening 可能直接抛异常，不能让它崩到主线程。
            val failure = started.exceptionOrNull()
            val reason = failure?.message ?: failure?.javaClass?.simpleName ?: "未知错误"
            _error.value = "无法启动系统语音识别：$reason"
            _listening.value = false
            return
        }
        _listening.value = true
    }

    fun stop() {
        // 结果已经返回或识别已自然结束后再调 stopListening，部分机型会补发 ERROR_CLIENT；
        // 只在确实还在聆听时才真正停止。
        if (!_listening.value) return
        runCatching { recognizer?.stopListening() }
        _listening.value = false
    }

    fun cancel() {
        onResult = null
        runCatching { recognizer?.cancel() }
        _listening.value = false
        _partial.value = ""
    }

    fun destroy() {
        runCatching { recognizer?.destroy() }
        recognizer = null
        onResult = null
        _listening.value = false
    }

    private fun recognizerIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            _listening.value = false
        }

        override fun onError(error: Int) {
            _listening.value = false
            onResult = null
            _error.value = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有听清，请再说一次"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少录音权限"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别服务忙，请稍后重试"
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "识别服务网络异常"
                else -> "识别失败（错误码 $error）"
            }
        }

        override fun onResults(results: Bundle?) {
            _listening.value = false
            val text = firstResult(results)
            _partial.value = text
            val cb = onResult
            onResult = null
            if (text.isNotBlank()) cb?.invoke(text)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = firstResult(partialResults)
            if (text.isNotBlank()) _partial.value = text
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun firstResult(bundle: Bundle?): String =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

    fun clearError() {
        _error.value = null
    }
}
