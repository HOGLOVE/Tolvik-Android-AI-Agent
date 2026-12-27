package com.mobileagent.model

/** 应用语言。SYSTEM = 跟随系统（不覆盖 Configuration）。 */
enum class AppLanguage(val id: String) {
    SYSTEM("system"),
    ZH("zh"),
    EN("en");

    companion object {
        fun fromId(id: String?): AppLanguage = values().firstOrNull { it.id == id } ?: SYSTEM
    }
}
