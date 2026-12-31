package com.mobileagent.agent.tools

import android.content.Context
import com.mobileagent.data.prefs.LanguageStore
import com.mobileagent.data.prefs.LinuxCompatStore
import com.mobileagent.model.AppLanguage

/**
 * 存放在 SharedPreferences（而非 DataStore）里的同步设置桥接接口，
 * 解耦 Android Context 与纯 JVM 单元测试。
 */
interface LocalSettingsBridge {
    fun readLanguage(): String
    fun writeLanguage(value: String)
    fun readContainerCompat(): Boolean
    fun writeContainerCompat(value: Boolean)
    fun readUndoJson(): String = ""
    fun writeUndoJson(json: String) {}
    fun readProfilesJson(): String = ""
    fun writeProfilesJson(json: String) {}
}

/** 基于 [LanguageStore]、[LinuxCompatStore] 与私有 SharedPreferences 的默认实现。 */
class AndroidLocalSettingsBridge(private val context: Context) : LocalSettingsBridge {
    private val appContext = context.applicationContext
    private val prefs by lazy {
        appContext.getSharedPreferences("settings_tool_prefs", Context.MODE_PRIVATE)
    }

    override fun readLanguage(): String = LanguageStore.read(appContext).name
    override fun writeLanguage(value: String) {
        LanguageStore.write(appContext, AppLanguage.valueOf(value))
    }

    override fun readContainerCompat(): Boolean = LinuxCompatStore.read(appContext)
    override fun writeContainerCompat(value: Boolean) {
        LinuxCompatStore.write(appContext, value)
    }

    override fun readUndoJson(): String = prefs.getString("undo_stack", "").orEmpty()
    override fun writeUndoJson(json: String) {
        prefs.edit().putString("undo_stack", json).apply()
    }

    override fun readProfilesJson(): String = prefs.getString("profiles", "").orEmpty()
    override fun writeProfilesJson(json: String) {
        prefs.edit().putString("profiles", json).apply()
    }
}
