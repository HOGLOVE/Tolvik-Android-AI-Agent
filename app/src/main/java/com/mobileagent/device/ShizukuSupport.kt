package com.mobileagent.device

import android.content.pm.PackageManager
import androidx.annotation.StringRes
import com.mobileagent.R
import rikka.shizuku.Shizuku

enum class ShizukuState(@StringRes val labelRes: Int) {
    NOT_AVAILABLE(R.string.devlabel_shizuku_not_available),
    NOT_GRANTED(R.string.devlabel_shizuku_not_granted),
    GRANTED(R.string.devlabel_shizuku_granted)
}

/** Shizuku 可用性/授权状态（ADB 级通道）。 */
object ShizukuSupport {

    const val REQUEST_CODE = 4213

    fun ping(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun granted(): Boolean = runCatching {
        ping() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun state(): ShizukuState = when {
        granted() -> ShizukuState.GRANTED
        ping() -> ShizukuState.NOT_GRANTED
        else -> ShizukuState.NOT_AVAILABLE
    }

    /** 申请授权（需在 Shizuku 运行时）。返回是否已发起请求。 */
    fun requestPermission(): Boolean = runCatching {
        if (ping() && !granted()) {
            Shizuku.requestPermission(REQUEST_CODE)
            true
        } else {
            false
        }
    }.getOrDefault(false)

    fun addListener(listener: Shizuku.OnRequestPermissionResultListener) {
        runCatching { Shizuku.addRequestPermissionResultListener(listener) }
    }

    fun removeListener(listener: Shizuku.OnRequestPermissionResultListener) {
        runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
    }
}
