package com.mobileagent.data.prefs

import android.content.Context

/**
 * 「容器兼容模式」开关，默认开。
 *
 * 与 [LanguageStore] 同因单独放 SharedPreferences：执行容器命令时要**同步**读这个开关，
 * 而设置主存储是挂起的 DataStore（见 [SettingsStore]）。
 */
object LinuxCompatStore {

    private const val FILE = "linux_prefs"
    private const val KEY_COMPAT_MODE = "container_compat_mode"

    fun read(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_COMPAT_MODE, true)

    fun write(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_COMPAT_MODE, enabled)
            .apply()
    }
}
