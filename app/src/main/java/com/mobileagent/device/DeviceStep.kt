package com.mobileagent.device

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** 一条可重放的设备操作步骤。 */
@Serializable
data class DeviceStep(
    val action: String,
    val x: Int? = null,
    val y: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    val durationMs: Int? = null,
    val text: String? = null,
    val key: String? = null,
    val packageName: String? = null
)

/** 步骤摘要的文案模板（界面用 stringResource 传入，模型侧可用中文常量）。 */
data class DeviceStepLabels(
    val tap: String,
    val longPress: String,
    val swipe: String,
    val inputText: String,
    val key: String,
    val launchApp: String
)

/** 步骤列表的 JSON 编解码（纯逻辑，便于单测）。 */
object DeviceSteps {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    fun encode(steps: List<DeviceStep>): String =
        json.encodeToString(ListSerializer(DeviceStep.serializer()), steps)

    fun decode(raw: String?): List<DeviceStep> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(DeviceStep.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    /** 给用户看的步骤摘要，如 `点击(10,20)`，文案由 [labels] 提供。 */
    fun describe(step: DeviceStep, labels: DeviceStepLabels): String = when (step.action) {
        // 录制的步骤理论上字段齐全，但持久化数据可能被手改/不完整；缺字段时给 0/空串，
        // 不能让 String.format 拿到 null 抛 IllegalFormatConversionException
        "tap" -> labels.tap.format(step.x ?: 0, step.y ?: 0)
        "long_press" -> labels.longPress.format(step.x ?: 0, step.y ?: 0)
        "swipe" -> labels.swipe.format(step.x ?: 0, step.y ?: 0, step.x2 ?: 0, step.y2 ?: 0)
        "input_text" -> labels.inputText.format(step.text.orEmpty().take(20))
        "key" -> labels.key.format(step.key.orEmpty())
        "launch_app" -> labels.launchApp.format(step.packageName.orEmpty())
        else -> step.action
    }
}

/** 内存态录制器：记录 AI（或用户）执行过的设备操作。 */
class DeviceRecorder {

    // AI 执行工具在 IO 线程 record，用户点「停止并保存」在主线程 stop，必须同步
    private val lock = Any()
    private val steps = mutableListOf<DeviceStep>()

    @Volatile
    var recording: Boolean = false
        private set

    val count: Int get() = synchronized(lock) { steps.size }

    fun start() {
        synchronized(lock) { steps.clear() }
        recording = true
    }

    fun record(step: DeviceStep) {
        if (recording) synchronized(lock) { steps += step }
    }

    /** 结束录制并返回步骤副本。 */
    fun stop(): List<DeviceStep> {
        recording = false
        return synchronized(lock) { steps.toList() }
    }

    fun cancel() {
        recording = false
        synchronized(lock) { steps.clear() }
    }
}
