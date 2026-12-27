package com.mobileagent.ui.settings

import android.app.Application
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.device.DeviceSelfCheck
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** 设置页设备自动化通道状态与只读自检的持有者。 */
class DeviceSelfCheckHolder(private val app: Application) {

    private val locator = ServiceLocator.from(app)

    private val _channel = MutableStateFlow<String?>(null)
    val channel: StateFlow<String?> = _channel.asStateFlow()

    private val _capabilities = MutableStateFlow<List<String>>(emptyList())
    val capabilities: StateFlow<List<String>> = _capabilities.asStateFlow()

    /** 通道自检反馈文案（录制/脚本操作反馈已拆分至 DeviceAutomationController）。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private fun str(id: Int, vararg args: Any?): String = app.getString(id, *args)

    /** 自检报告文案由当前应用语言对应的资源提供。 */
    private fun selfCheckLabels() = DeviceSelfCheck.Labels(
        channel = { str(R.string.selfcheck_channel, it) },
        failed = { str(R.string.selfcheck_failed, it) },
        capabilities = { str(R.string.selfcheck_capabilities, it) },
        capabilitiesNone = str(R.string.selfcheck_capabilities_none),
        nodesUnread = str(R.string.selfcheck_nodes_unread),
        nodesZero = str(R.string.selfcheck_nodes_zero),
        nodesCount = { str(R.string.selfcheck_nodes_count, it) },
        screenshotFailed = str(R.string.selfcheck_screenshot_failed),
        screenshotUnknownSize = { str(R.string.selfcheck_screenshot_unknown_size, it) },
        screenshotSaved = { name, kb -> str(R.string.selfcheck_screenshot_saved, name, kb) }
    )

    fun updateMessage(value: String?) {
        _message.value = value
    }

    suspend fun refreshDevice() {
        // 探测通道/能力可能触达 binder（Shizuku/无障碍），必须离开主线程。
        val (channelLabel, capabilityLabels) = withContext(Dispatchers.IO) {
            val controller = locator.deviceControllerProvider.current()
            (controller?.channel?.let { str(it.labelRes) }) to
                (controller?.capabilities()?.map { str(it.labelRes) } ?: emptyList())
        }
        _channel.value = channelLabel
        _capabilities.value = capabilityLabels
    }

    /** 通道自检只读控件树与截屏，不会点击屏幕。 */
    suspend fun selfCheckDevice() {
        val controller = withContext(Dispatchers.IO) { locator.deviceControllerProvider.current() }
        if (controller == null) {
            updateMessage(
                DeviceSelfCheck.formatReport(
                    channel = str(R.string.msg_channel_none),
                    capabilities = emptyList(),
                    nodeCount = null,
                    screenshotName = null,
                    screenshotBytes = null,
                    error = str(R.string.msg_dev_no_channel_reason),
                    labels = selfCheckLabels()
                )
            )
            return
        }

        val channelLabel = str(controller.channel.labelRes)
        updateMessage(str(R.string.msg_dev_selfcheck_running, channelLabel))
        val report = withContext(Dispatchers.IO) {
            com.mobileagent.util.runCatchingCancellable {
                val tree = controller.uiTree()
                val file = controller.screenshot()?.let(::File)
                DeviceSelfCheck.formatReport(
                    channel = channelLabel,
                    capabilities = controller.capabilities().map { str(it.labelRes) },
                    nodeCount = DeviceSelfCheck.countNodes(tree),
                    screenshotName = file?.name,
                    screenshotBytes = file?.takeIf { it.isFile }?.length(),
                    error = null,
                    labels = selfCheckLabels()
                )
            }.getOrElse { error ->
                DeviceSelfCheck.formatReport(
                    channel = channelLabel,
                    capabilities = emptyList(),
                    nodeCount = null,
                    screenshotName = null,
                    screenshotBytes = null,
                    error = error.message ?: str(R.string.msg_dev_selfcheck_failed),
                    labels = selfCheckLabels()
                )
            }
        }
        updateMessage(report)
    }
}
