package com.mobileagent.ui.i18n

import android.content.Context
import android.content.res.Configuration
import com.mobileagent.model.AppLanguage
import java.util.Locale

/** 语言对应的 Locale；SYSTEM 返回 null（跟随系统，不做覆盖）。 */
fun localeOf(language: AppLanguage): Locale? = when (language) {
    AppLanguage.SYSTEM -> null
    AppLanguage.ZH -> Locale.SIMPLIFIED_CHINESE
    AppLanguage.EN -> Locale.ENGLISH
}

/** 按设置把上下文包成对应语言；SYSTEM 直接返回原上下文。 */
fun wrapLocale(base: Context, language: AppLanguage): Context {
    val locale = localeOf(language) ?: return base
    val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
    return base.createConfigurationContext(config)
}
