package com.mobileagent.data.update

import android.content.Context

/** 自动更新偏好存储接口（独立于 SettingsStore，便于单测替换）。 */
interface UpdatePrefsStore {
    var autoCheckEnabled: Boolean
    var lastCheckAtMs: Long
    var ignoredVersionCode: Int
    var ignoredVersionName: String
    var mirrorPrefix: String
    var lastReleaseEtag: String
    var lastCachedManifestJson: String
    var lastInstalledVersionCode: Int
    var pendingInstallApkPath: String
    var pendingInstallVersionName: String
}

class SharedPrefsUpdateStore(context: Context) : UpdatePrefsStore {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) { prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply() }

    override var lastCheckAtMs: Long
        get() = prefs.getLong(KEY_LAST_CHECK_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_CHECK_AT, value).apply() }

    override var ignoredVersionCode: Int
        get() = prefs.getInt(KEY_IGNORED_CODE, 0)
        set(value) { prefs.edit().putInt(KEY_IGNORED_CODE, value).apply() }

    override var ignoredVersionName: String
        get() = prefs.getString(KEY_IGNORED_NAME, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_IGNORED_NAME, value).apply() }

    override var mirrorPrefix: String
        get() = prefs.getString(KEY_MIRROR_PREFIX, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_MIRROR_PREFIX, value.trim()).apply() }

    override var lastReleaseEtag: String
        get() = prefs.getString(KEY_LAST_ETAG, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_LAST_ETAG, value.trim()).apply() }

    override var lastCachedManifestJson: String
        get() = prefs.getString(KEY_LAST_MANIFEST_JSON, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_LAST_MANIFEST_JSON, value).apply() }

    override var lastInstalledVersionCode: Int
        get() = prefs.getInt(KEY_LAST_INSTALLED_CODE, 0)
        set(value) { prefs.edit().putInt(KEY_LAST_INSTALLED_CODE, value).apply() }

    override var pendingInstallApkPath: String
        get() = prefs.getString(KEY_PENDING_INSTALL_PATH, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_PENDING_INSTALL_PATH, value.trim()).apply() }

    override var pendingInstallVersionName: String
        get() = prefs.getString(KEY_PENDING_INSTALL_VERSION, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_PENDING_INSTALL_VERSION, value.trim()).apply() }

    companion object {
        private const val PREFS_NAME = "app_update"
        private const val KEY_AUTO_CHECK = "auto_check_enabled"
        private const val KEY_LAST_CHECK_AT = "last_check_at_ms"
        private const val KEY_IGNORED_CODE = "ignored_version_code"
        private const val KEY_IGNORED_NAME = "ignored_version_name"
        private const val KEY_MIRROR_PREFIX = "mirror_prefix"
        private const val KEY_LAST_ETAG = "last_release_etag"
        private const val KEY_LAST_MANIFEST_JSON = "last_cached_manifest_json"
        private const val KEY_LAST_INSTALLED_CODE = "last_installed_version_code"
        private const val KEY_PENDING_INSTALL_PATH = "pending_install_apk_path"
        private const val KEY_PENDING_INSTALL_VERSION = "pending_install_version_name"
    }
}
