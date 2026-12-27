package com.mobileagent.voice

import android.content.Context
import android.media.MediaRecorder
import java.io.File

/** 录音（供模型转写用），输出 m4a 到应用缓存目录。 */
class VoiceRecorder(private val context: Context) {

    private val lock = Any()
    private var recorder: MediaRecorder? = null
    private var target: File? = null

    fun isRecording(): Boolean = synchronized(lock) { recorder != null }

    fun start(): String? = synchronized(lock) {
        if (recorder != null) return@synchronized null
        var instance: MediaRecorder? = null
        var file: File? = null
        return runCatching {
            val dir = File(context.cacheDir, "voice").apply { mkdirs() }
            val output = File(dir, "voice-${System.currentTimeMillis()}.m4a")
            file = output
            @Suppress("DEPRECATION")
            val created = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                MediaRecorder()
            }
            instance = created
            created.setAudioSource(MediaRecorder.AudioSource.MIC)
            created.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            created.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            created.setAudioSamplingRate(44_100)
            created.setOutputFile(output.absolutePath)
            created.prepare()
            created.start()
            recorder = created
            target = output
            null
        }.getOrElse { error ->
            // prepare()/start() 抛异常时 recorder 还没挂上，release() 释放不到局部实例；
            // 这里显式释放并清掉半成品文件，避免原生录音句柄和缓存文件泄漏。
            runCatching { instance?.release() }
            recorder = null
            target = null
            runCatching { file?.delete() }
            "无法开始录音：${error.message ?: error::class.simpleName}"
        }
    }

    /** 停止并返回录音文件；无录音或失败返回 null。 */
    fun stop(): File? {
        val (instance, file) = synchronized(lock) {
            val r = recorder ?: return null
            val f = target
            recorder = null
            target = null
            r to f
        }
        // stop() 在极短录音上会抛 RuntimeException；release() 必须放进 finally，
        // 否则异常路径会漏掉原生 recorder 释放（麦克风句柄泄漏）。
        val ok = runCatching {
            try {
                instance.stop()
            } finally {
                runCatching { instance.release() }
            }
        }.isSuccess
        val usable = file?.takeIf { ok && it.isFile && it.length() > 0 }
        if (usable == null) runCatching { file?.delete() }
        return usable
    }

    fun release() {
        val (instance, partial) = synchronized(lock) {
            val r = recorder
            val f = target
            recorder = null
            target = null
            r to f
        }
        instance?.let { runCatching { it.release() } }
        runCatching { partial?.delete() }
    }
}
