package com.mobileagent.ui.settings

import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.data.prefs.*
import com.mobileagent.device.DeviceScriptRunner
import com.mobileagent.device.DeviceSteps
import com.mobileagent.device.RootChannel
import com.mobileagent.device.RootShell
import com.mobileagent.device.ShizukuState
import com.mobileagent.device.ShizukuSupport
import com.mobileagent.model.DeviceScriptEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * 设备自动化设置控制器：Shizuku / Root 通道检测与权限、录制脚本管理与回放。
 *
 * 从 `SettingsViewModel` 抽出，与 `LinuxSetupController`、`TokenStatsController` 保持一致的委派风格。
 */
internal class DeviceAutomationController(
    private val locator: ServiceLocator,
    private val store: SettingsStore,
    private val deviceSelfCheck: DeviceSelfCheckHolder,
    private val scope: CoroutineScope,
    private val str: (Int, Array<out Any?>) -> String
) {
    private val _scripts = MutableStateFlow<List<DeviceScriptEntity>>(emptyList())
    val scripts: StateFlow<List<DeviceScriptEntity>> = _scripts.asStateFlow()

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    private val _shizukuState = MutableStateFlow(ShizukuState.NOT_AVAILABLE)
    val shizukuState: StateFlow<ShizukuState> = _shizukuState.asStateFlow()

    private val _rootDetected = MutableStateFlow(false)
    val rootDetected: StateFlow<Boolean> = _rootDetected.asStateFlow()

    private val _rootMessage = MutableStateFlow<String?>(null)
    val rootMessage: StateFlow<String?> = _rootMessage.asStateFlow()

    private val _scriptMessage = MutableStateFlow<String?>(null)
    val scriptMessage: StateFlow<String?> = _scriptMessage.asStateFlow()

    private var selfCheckJob: Job? = null
    private var rootCheckJob: Job? = null
    private var replayJob: Job? = null

    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshShizuku()
        refreshDevice()
    }

    fun registerShizukuListener() {
        ShizukuSupport.addListener(shizukuListener)
    }

    fun unregisterShizukuListener() {
        ShizukuSupport.removeListener(shizukuListener)
    }

    fun refreshDevice() {
        scope.launch { deviceSelfCheck.refreshDevice() }
    }

    fun refreshShizuku() {
        scope.launch {
            _shizukuState.value = withContext(Dispatchers.IO) { ShizukuSupport.state() }
        }
    }

    fun refreshRoot() {
        scope.launch {
            _rootDetected.value = withContext(Dispatchers.IO) { RootChannel.suLikelyAvailable() }
        }
    }

    /** 通道自检：只做只读动作（读控件树 + 截屏），不会点击屏幕。 */
    fun selfCheckDevice() {
        if (selfCheckJob?.isActive == true) return
        selfCheckJob = scope.launch { deviceSelfCheck.selfCheckDevice() }
    }

    fun requestShizukuPermission() {
        ShizukuSupport.requestPermission()
    }

    fun refreshDeviceScripts() {
        scope.launch { _scripts.value = locator.deviceScriptDao.all() }
        _recording.value = locator.deviceRecorder.recording
    }

    fun startDeviceRecording() {
        locator.deviceRecorder.start()
        _recording.value = true
        _scriptMessage.value = str(R.string.msg_dev_recording_started, emptyArray())
    }

    fun saveDeviceRecording(name: String) {
        val steps = locator.deviceRecorder.stop()
        _recording.value = false
        if (steps.isEmpty()) {
            _scriptMessage.value = str(R.string.msg_dev_recording_empty, emptyArray())
            return
        }
        scope.launch {
            locator.deviceScriptDao.insert(
                DeviceScriptEntity(
                    name = name,
                    stepsJson = DeviceSteps.encode(steps),
                    createdAt = System.currentTimeMillis()
                )
            )
            _scriptMessage.value = str(R.string.msg_dev_script_saved, arrayOf(name, steps.size))
            refreshDeviceScripts()
        }
    }

    fun cancelDeviceRecording() {
        locator.deviceRecorder.cancel()
        _recording.value = false
        _scriptMessage.value = str(R.string.msg_dev_recording_canceled, emptyArray())
    }

    fun runDeviceScript(name: String) {
        if (replayJob?.isActive == true) return
        replayJob = scope.launch {
            val script = locator.deviceScriptDao.findByName(name)
            if (script == null) {
                _scriptMessage.value = str(R.string.msg_dev_script_not_found, arrayOf(name))
                return@launch
            }
            val controller = withContext(Dispatchers.IO) { locator.deviceControllerProvider.current() }
            if (controller == null) {
                _scriptMessage.value = str(R.string.msg_dev_no_channel, emptyArray())
                return@launch
            }
            val steps = withContext(Dispatchers.IO) { DeviceSteps.decode(script.stepsJson) }
            _scriptMessage.value = str(R.string.msg_dev_replay_running, arrayOf(name, steps.size))
            val report = withContext(Dispatchers.IO) { DeviceScriptRunner.run(controller, steps) }
            _scriptMessage.value =
                if (report.ok) {
                    str(R.string.msg_dev_replay_ok, arrayOf(name, report.succeeded, report.total))
                } else {
                    str(
                        R.string.msg_dev_replay_partial,
                        arrayOf(
                            name,
                            report.succeeded,
                            report.total,
                            report.failures.joinToString(str(R.string.msg_list_sep, emptyArray()))
                        )
                    )
                }
        }
    }

    fun deleteDeviceScript(id: Long) {
        scope.launch {
            locator.deviceScriptDao.delete(id)
            refreshDeviceScripts()
        }
    }

    fun renameDeviceScript(id: Long, name: String) {
        scope.launch {
            locator.deviceScriptDao.rename(id, name)
            refreshDeviceScripts()
        }
    }

    fun setDeviceVision(enabled: Boolean) {
        scope.launch { store.setDeviceVision(enabled) }
    }

    fun setRootChannel(enabled: Boolean) {
        scope.launch {
            store.setRootChannel(enabled)
            locator.deviceControllerProvider.release()
            deviceSelfCheck.refreshDevice()
        }
    }

    /** 自检会真的跑 `su -c id`，因此会弹出 root 授权请求。 */
    fun selfCheckRoot() {
        if (rootCheckJob?.isActive == true) return
        rootCheckJob = scope.launch {
            _rootMessage.value = str(R.string.msg_root_requesting, emptyArray())
            val (code, output) = RootShell().exec("id")
            val text = output.trim().take(160)
            _rootMessage.value = if (code == 0 && RootChannel.isRootId(output)) {
                str(R.string.msg_root_granted, arrayOf(text))
            } else {
                str(R.string.msg_root_denied, arrayOf(text.ifBlank { str(R.string.msg_root_no_output, emptyArray()) }))
            }
            refreshRoot()
        }
    }
}
