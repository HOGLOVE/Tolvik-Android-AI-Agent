package com.mobileagent.ui.settings

import com.mobileagent.R
import com.mobileagent.data.github.DeviceFlowPrompt
import com.mobileagent.data.github.GitHubAuth
import com.mobileagent.data.github.PollDecision
import com.mobileagent.data.github.connectFailureHint
import com.mobileagent.data.prefs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * GitHub 登录（PAT + 设备码流程）的状态与轮询，从 SettingsViewModel 拆出。
 *
 * 拆分理由：这块原本与设置页其余 100+ 个方法共处一个 1400 行类，但它只依赖
 * [SettingsStore]、[GitHubAuth] 与文案函数，边界干净、可独立审查。
 * 状态（busy/message/deviceCode）与轮询 Job 都归本类所有，
 * ViewModel 只转发调用与暴露 StateFlow，对外行为不变。
 */
internal class GithubLoginController(
    private val store: SettingsStore,
    private val scope: CoroutineScope,
    private val auth: GitHubAuth,
    private val str: (Int, Array<out Any?>) -> String,
    private val readClientId: () -> String
) {
    /** 设备码流程在跑的 Job；取消/重复发起都靠它。 */
    private var flowJob: Job? = null

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _deviceCode = MutableStateFlow<DeviceFlowPrompt?>(null)
    val deviceCode: StateFlow<DeviceFlowPrompt?> = _deviceCode.asStateFlow()

    fun clearMessage() {
        _message.value = null
    }

    /** 用 PAT 登录：先校验并取账号信息，全部成功才落盘。 */
    fun loginWithToken(token: String) {
        val value = token.trim()
        if (value.isEmpty()) {
            _message.value = str(R.string.gh_err_token_empty, emptyArray())
            return
        }
        flowJob?.cancel()
        _deviceCode.value = null
        flowJob = scope.launch {
            _busy.value = true
            _message.value = null
            try {
                completeLogin(value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = loginFailureMessage(e)
            } finally {
                if (flowJob === currentCoroutineContext()[Job]) {
                    _busy.value = false
                    flowJob = null
                }
            }
        }
    }

    /** 发起设备码流程：拿到 user_code 后按 interval 轮询，直到成功、取消或过期。 */
    fun startDeviceFlow() {
        if (flowJob?.isActive == true) return
        val clientId = readClientId().trim()
        if (clientId.isEmpty()) {
            _message.value = str(R.string.gh_err_client_id, emptyArray())
            return
        }
        flowJob = scope.launch {
            _busy.value = true
            _message.value = null
            try {
                val code = auth.requestDeviceCode(clientId)
                _deviceCode.value = DeviceFlowPrompt(
                    userCode = code.userCode,
                    verificationUri = code.verificationUri,
                    verificationUriComplete = code.verificationUriComplete
                )
                var intervalSeconds = code.interval.coerceAtLeast(1).toLong()
                val deadlineNs = System.nanoTime() + code.expiresIn.coerceAtLeast(60) * 1_000_000_000L
                while (true) {
                    if (System.nanoTime() - deadlineNs >= 0L) {
                        _message.value = str(R.string.gh_err_expired, emptyArray())
                        break
                    }
                    delay(intervalSeconds * 1000L)
                    when (val decision = auth.pollToken(clientId, code.deviceCode)) {
                        is PollDecision.Success -> {
                            completeLogin(decision.accessToken)
                            break
                        }
                        PollDecision.Pending -> Unit
                        is PollDecision.SlowDown ->
                            intervalSeconds += decision.addSeconds.coerceAtLeast(1)
                        is PollDecision.Terminated -> {
                            _message.value = when (decision.error) {
                                "expired_token" -> str(R.string.gh_err_expired, emptyArray())
                                "access_denied" -> str(R.string.gh_err_denied, emptyArray())
                                else -> str(R.string.gh_err_device_failed, arrayOf(decision.error))
                            }
                            break
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = loginFailureMessage(e)
            } finally {
                // 旧任务被取消后新任务可能已接手：只有还是自己时才清理，别把新任务的引用/状态清掉
                if (flowJob === currentCoroutineContext()[Job]) {
                    _deviceCode.value = null
                    _busy.value = false
                    flowJob = null
                }
            }
        }
    }

    /** 取消设备码流程：停掉轮询任务并清掉展示中的验证码。 */
    fun cancelDeviceFlow() {
        flowJob?.cancel()
        flowJob = null
        _deviceCode.value = null
        _busy.value = false
        _message.value = str(R.string.gh_msg_canceled, emptyArray())
    }

    /** 退出登录：清空本地保存的令牌与账号信息（client_id 保留）。 */
    fun logout() {
        flowJob?.cancel()
        flowJob = null
        _deviceCode.value = null
        _busy.value = false
        scope.launch {
            store.setGithubToken("")
            store.setGithubLogin("")
            store.setGithubName("")
            _message.value = str(R.string.gh_msg_logged_out, emptyArray())
        }
    }

    /** 校验令牌并把账号信息落盘（PAT 与设备码流程共用）。 */
    private suspend fun completeLogin(token: String) {
        val account = auth.fetchUser(token)
        store.setGithubToken(token)
        store.setGithubLogin(account.login)
        store.setGithubName(account.name)
        _message.value = str(R.string.gh_logged_in_as, arrayOf(account.login))
    }

    /**
     * 把异常转成界面文案：连不上时给可行动的建议（换用 PAT），其余保留原始描述。
     * 之前这里直接显示 `e.message`，用户看到的是 `failed to connect to github.com/…`，
     * 既不知道是网络问题，也不知道还有另一条登录通道。
     */
    private fun loginFailureMessage(e: Exception): String {
        val raw = e.message ?: e::class.simpleName.orEmpty()
        val hint = connectFailureHint(raw)
        return if (hint.isBlank()) {
            str(R.string.gh_msg_login_failed, arrayOf(raw))
        } else {
            str(R.string.gh_msg_login_failed, arrayOf("$hint（$raw）"))
        }
    }
}
