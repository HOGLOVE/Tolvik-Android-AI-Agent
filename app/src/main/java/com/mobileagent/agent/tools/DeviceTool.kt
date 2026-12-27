package com.mobileagent.agent.tools

import kotlinx.serialization.json.JsonPrimitive
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.data.db.DeviceScriptDao
import com.mobileagent.device.DeviceCapability
import com.mobileagent.device.DeviceChannel
import com.mobileagent.device.DeviceController
import com.mobileagent.device.DeviceRecorder
import com.mobileagent.device.DeviceScriptRunner
import com.mobileagent.device.DeviceStep
import com.mobileagent.device.DeviceStepLabels
import com.mobileagent.device.DeviceSteps
import com.mobileagent.device.ScreenshotCodec
import com.mobileagent.model.Attachment
import com.mobileagent.model.DeviceScriptEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import com.mobileagent.model.ToolResult

/** 模型面向的步骤摘要文案（有意保留中文，不进资源）。 */
private val STEP_LABELS = DeviceStepLabels(
    tap = "点击(%d,%d)",
    longPress = "长按(%d,%d)",
    swipe = "滑动(%d,%d→%d,%d)",
    inputText = "输入「%s」",
    key = "按键 %s",
    launchApp = "打开 %s"
)

private fun channelLabel(channel: DeviceChannel): String = when (channel) {
    DeviceChannel.ROOT -> "Root"
    DeviceChannel.SHIZUKU -> "Shizuku"
    DeviceChannel.ACCESSIBILITY -> "无障碍"
}

private fun capabilityLabel(capability: DeviceCapability): String = when (capability) {
    DeviceCapability.UI_TREE -> "读屏/控件树"
    DeviceCapability.GESTURE -> "点击/滑动"
    DeviceCapability.TEXT_INPUT -> "输入文字"
    DeviceCapability.KEYS -> "系统按键"
    DeviceCapability.LAUNCH_APP -> "打开应用"
    DeviceCapability.SCREENSHOT -> "截屏"
}

/**
 * 操作手机界面：读屏、点击/滑动、输入、按键、开应用、截屏，以及录制/回放操作脚本。
 * 高危工具，默认不启用；需在 设置 → 设备自动化 开启通道，再到 工具与权限 打开本工具。
 */
class DeviceTool(
    private val provider: () -> DeviceController?,
    private val recorder: DeviceRecorder,
    private val scriptDao: DeviceScriptDao
) : AgentTool {

    override val name = "device"
    override val description =
        "操作手机界面：ui_tree 读当前界面控件树；tap/swipe/long_press 手势；input_text 输入文字（需先聚焦输入框）；" +
            "key 系统按键（back/home/recents/notifications）；launch_app 按包名打开应用；screenshot 截屏；status 查看通道。" +
            "还可录制并回放操作脚本：record_start →（执行操作）→ record_save；run_script 按名回放，list_scripts 列出脚本。"
    override val sourceId = "builtin"

    /**
     * 界面语义树来自当前前台应用（1.23.44）：本质是别人渲染的文本，可被网页/聊天内容影响，
     * 按不可信处理。手势类动作的确认文本也会被一并围栏，多出的两行开销可忽略。
     */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED
    override val requiredArgs = listOf("action")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put(
                "description",
                "ui_tree | tap | swipe | long_press | input_text | key | launch_app | screenshot | status | " +
                    "record_start | record_stop | record_save | list_scripts | run_script"
            )
        }
        putJsonObject("x") { put("type", "integer"); put("description", "点击/长按的横坐标") }
        putJsonObject("y") { put("type", "integer"); put("description", "点击/长按的纵坐标") }
        putJsonObject("x2") { put("type", "integer"); put("description", "滑动终点的横坐标") }
        putJsonObject("y2") { put("type", "integer"); put("description", "滑动终点的纵坐标") }
        putJsonObject("duration_ms") { put("type", "integer"); put("description", "手势时长（毫秒，长按默认 800）") }
        putJsonObject("text") { put("type", "string"); put("description", "要输入的文字") }
        putJsonObject("key") { put("type", "string"); put("description", "系统按键：back / home / recents / notifications") }
        putJsonObject("package") { put("type", "string"); put("description", "要打开的应用包名，如 com.tencent.mm") }
        putJsonObject("name") { put("type", "string"); put("description", "脚本名：record_save 保存用，run_script 回放用") }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        dispatch(args)
    }

    /** 设备操作含截屏解码、压缩与文件读写，一律在 IO 线程上做。 */
    private suspend fun dispatch(args: JsonObject): ToolResult {
        val action = args.stringArg("action", "status")

        // 录制控制与脚本管理不需要设备通道
        when (action) {
            "record_start" -> {
                recorder.start()
                return ToolResult.ok("已开始录制设备操作；执行 tap/输入/按键等会被记录，结束用 record_save 保存。")
            }

            "record_stop" -> {
                val steps = recorder.stop()
                return ToolResult.ok("已停止录制（${steps.size} 步）；如需保存请调 record_save，否则丢弃。")
            }

            "record_save" -> {
                val name = args.stringArg("name")
                if (name.isBlank()) return ToolResult.error("record_save 需要 name")
                val steps = recorder.stop()
                if (steps.isEmpty()) return ToolResult.error("没有录到任何操作")
                scriptDao.insert(
                    DeviceScriptEntity(
                        name = name,
                        stepsJson = DeviceSteps.encode(steps),
                        createdAt = System.currentTimeMillis()
                    )
                )
                return ToolResult.ok("已保存脚本「$name」（${steps.size} 步）")
            }

            "list_scripts" -> {
                val scripts = scriptDao.all()
                if (scripts.isEmpty()) return ToolResult.ok("(没有已保存的设备脚本)")
                return ToolResult.ok(
                    scripts.joinToString("\n") { script ->
                        val steps = DeviceSteps.decode(script.stepsJson)
                        "${script.name}（${steps.size} 步）：" +
                            steps.take(3).joinToString(" → ") { DeviceSteps.describe(it, STEP_LABELS) }
                    }
                )
            }
        }

        val controller = provider()
            ?: return ToolResult.error("没有可用的设备控制通道：请在 设置 → 设备自动化 里开启「无障碍」服务")
        // 通道可能在任务中途被系统关掉，或被自动切到另一条（Shizuku 掉了退回无障碍）。
        // 不说清楚的话模型只会看到「点击失败」，无法区分权限掉了和点偏了，进而盲目重试。
        if (!controller.isReady()) {
            return ToolResult.error(
                "设备通道「${channelLabel(controller.channel)}」当前不可用（服务可能被系统关闭或已掉线）。" +
                    "请让用户到 设置 → 设备自动化 重新开启该通道，不要重试本动作。"
            )
        }

        return runAction(action, args, controller)
    }

    private fun recordIfOk(result: ToolResult, step: DeviceStep) {
        if (!result.isError) recorder.record(step)
    }

    /** 结果文案带上实际使用的通道名：执行中的任务可能正在经历无障碍↔Shizuku 的自动降级，模型需要知道自己在用哪条通道。 */
    private fun okOrFail(
        label: String,
        result: Boolean,
        channel: DeviceChannel,
        fail: String = "操作被系统拒绝",
        blockedReason: String? = null
    ): ToolResult =
        if (result) ToolResult.ok("$label：成功（通道=${channelLabel(channel)}）")
        else ToolResult.error("$label：${blockedReason?.takeIf { it.isNotBlank() } ?: fail}")

    /**
     * 设备通道就绪后执行具体动作。
     *
     * 从 [dispatch] 里抽出来只为拆行数：动作分支、错误文案、录制记录顺序均未改动。
     * 录制/脚本管理类动作留在 [dispatch]（它们不需要设备通道，在通道检查之前就返回了）。
     */
    private suspend fun runAction(action: String, args: JsonObject, controller: DeviceController): ToolResult {
        fun int(key: String): Int? = (args[key] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull
        fun xy(): Pair<Int, Int>? {
            val x = int("x") ?: return null
            val y = int("y") ?: return null
            return x to y
        }

        return when (action) {
            "status" -> ToolResult.ok(
                "通道=${channelLabel(controller.channel)}；能力=${controller.capabilities().joinToString("、") { capabilityLabel(it) }}" +
                    if (recorder.recording) "；正在录制（已 ${recorder.count} 步）" else ""
            )

            "ui_tree" -> ToolResult.ok(controller.uiTree())

            "tap" -> {
                val (x, y) = xy() ?: return ToolResult.error("tap 需要 x、y")
                val result = okOrFail("点击 ($x, $y)", controller.tap(x, y), controller.channel, blockedReason = controller.lastBlockedReason)
                recordIfOk(result, DeviceStep("tap", x = x, y = y))
                result
            }

            "swipe" -> {
                val (x, y) = xy() ?: return ToolResult.error("swipe 需要 x、y")
                val x2 = int("x2") ?: return ToolResult.error("swipe 需要 x2")
                val y2 = int("y2") ?: return ToolResult.error("swipe 需要 y2")
                val duration = (int("duration_ms") ?: 300).coerceIn(50, 10_000)
                val result = okOrFail("滑动 ($x,$y) → ($x2,$y2)", controller.swipe(x, y, x2, y2, duration), controller.channel, blockedReason = controller.lastBlockedReason)
                recordIfOk(result, DeviceStep("swipe", x = x, y = y, x2 = x2, y2 = y2, durationMs = duration))
                result
            }

            "long_press" -> {
                val (x, y) = xy() ?: return ToolResult.error("long_press 需要 x、y")
                val duration = (int("duration_ms") ?: 800).coerceIn(50, 10_000)
                val result = okOrFail("长按 ($x, $y)", controller.longPress(x, y, duration), controller.channel, blockedReason = controller.lastBlockedReason)
                recordIfOk(result, DeviceStep("long_press", x = x, y = y, durationMs = duration))
                result
            }

            "input_text" -> {
                val text = args.stringArg("text")
                if (text.isBlank()) return ToolResult.error("input_text 需要 text")
                val result = okOrFail("输入文字", controller.inputText(text), controller.channel, fail = "没有可输入焦点的控件（先 tap 输入框）", blockedReason = controller.lastBlockedReason)
                recordIfOk(result, DeviceStep("input_text", text = text))
                result
            }

            "key" -> {
                val key = args.stringArg("key")
                if (key.isBlank()) return ToolResult.error("key 需要 key（back/home/recents/notifications）")
                val result = okOrFail("按键 $key", controller.pressKey(key), controller.channel)
                recordIfOk(result, DeviceStep("key", key = key))
                result
            }

            "launch_app" -> {
                val pkg = args.stringArg("package")
                if (pkg.isBlank()) return ToolResult.error("launch_app 需要 package")
                val result = okOrFail("打开 $pkg", controller.launchApp(pkg), controller.channel, fail = "找不到该包名的启动入口")
                recordIfOk(result, DeviceStep("launch_app", packageName = pkg))
                result
            }

            "screenshot" -> {
                val path = controller.screenshot()
                    ?: return ToolResult.error(
                        controller.lastBlockedReason?.takeIf { it.isNotBlank() }
                            ?: "截屏失败（Android 11+ 才支持无障碍截屏）"
                    )
                val jpeg = ScreenshotCodec.compress(java.io.File(path))
                if (jpeg == null) {
                    ToolResult.ok("已截屏：$path")
                } else {
                    ToolResult.ok(
                        text = "已截屏：$path",
                        attachments = listOf(
                            Attachment(
                                path = jpeg.absolutePath,
                                name = jpeg.name,
                                mime = "image/jpeg",
                                kind = Attachment.KIND_IMAGE
                            )
                        )
                    )
                }
            }

            "run_script" -> {
                val name = args.stringArg("name")
                if (name.isBlank()) return ToolResult.error("run_script 需要 name")
                val script = scriptDao.findByName(name)
                    ?: return ToolResult.error("找不到脚本：$name（可用 list_scripts 查看）")
                val steps = DeviceSteps.decode(script.stepsJson)
                if (steps.isEmpty()) return ToolResult.error("脚本为空：$name")

                var okCount = 0
                val failures = mutableListOf<String>()
                DeviceScriptRunner.run(controller, steps).let { report ->
                    okCount = report.succeeded
                    report.failures.forEach { index ->
                        failures += "第 $index 步（${DeviceSteps.describe(steps[index - 1], STEP_LABELS)}）"
                    }
                }

                val summary = buildString {
                    append("回放「$name」：成功 $okCount/${steps.size} 步")
                    if (failures.isNotEmpty()) append("；失败：${failures.take(3).joinToString("、")}")
                }
                if (failures.isEmpty()) ToolResult.ok(summary) else ToolResult.error(summary)
            }

            else -> ToolResult.error("未知 action：$action")
        }
    }
}
