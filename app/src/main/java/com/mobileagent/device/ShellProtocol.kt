package com.mobileagent.device

import android.os.IBinder

/** ShellUserService 的裸 Binder 协议（免 AIDL 编译器依赖）。 */
internal object ShellProtocol {
    const val DESCRIPTOR = "com.mobileagent.device.IShellService"
    const val TRANSACTION_EXEC = IBinder.FIRST_CALL_TRANSACTION
}
