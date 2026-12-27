package com.mobileagent.data.prefs

import android.content.Context
import android.content.res.Configuration
import com.mobileagent.model.AppLanguage
import java.util.Locale

/**
 * 语言偏好单独放 SharedPreferences：`Application.attachBaseContext` 需要同步读取，
 * 而设置主存储是挂起的 DataStore。
 */
object LanguageStore {

    private const val FILE = "ui_prefs"
    private const val KEY_LANGUAGE = "language"

    fun read(context: Context): AppLanguage = AppLanguage.fromId(
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_LANGUAGE, null)
    )

    fun write(context: Context, language: AppLanguage) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, language.id)
            .apply()
    }

    /** 启动时按已保存的语言包装上下文（供 attachBaseContext 用）。 */
    fun wrap(base: Context): Context = wrapLocale(base, read(base))

    private fun localeOf(language: AppLanguage): Locale? = when (language) {
        AppLanguage.SYSTEM -> null
        AppLanguage.ZH -> Locale.SIMPLIFIED_CHINESE
        AppLanguage.EN -> Locale.ENGLISH
    }

    private fun wrapLocale(base: Context, language: AppLanguage): Context {
        val locale = localeOf(language) ?: return base
        val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
        return base.createConfigurationContext(config)
    }
}
