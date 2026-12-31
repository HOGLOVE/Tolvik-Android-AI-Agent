package com.mobileagent.data.prefs

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey

/**
 * DataStore 偏好值的字符串编解码（纯逻辑，便于单测）。
 * 前缀：b=Boolean、i=Int、l=Long、f=Float、d=Double、s=String、S=字符串集合。
 */
internal fun encodePrefValue(value: Any?): String? = when (value) {
    is Boolean -> "b:$value"
    is Int -> "i:$value"
    is Long -> "l:$value"
    is Float -> if (value.isFinite()) "f:$value" else null
    is Double -> if (value.isFinite()) "d:$value" else null
    is String -> "s:$value"
    is Set<*> -> "S:" + value.joinToString(SET_SEPARATOR)
    else -> null
}

internal const val SET_SEPARATOR = "\u0001"

internal fun splitPrefSet(value: String): Set<String> =
    value.split(SET_SEPARATOR).filter { it.isNotEmpty() }.toSet()

/**
 * [encodePrefValue] 的逆操作：把带类型前缀的字符串写回偏好表。
 * 前缀未知或数字非法时忽略该键（保留原值），避免一份坏备份把配置写坏。
 */
internal fun applyPrefValue(prefs: MutablePreferences, name: String, encoded: String) {
    val body = encoded.drop(2)
    when (encoded.take(2)) {
        "b:" -> body.toBooleanStrictOrNull()?.let { prefs[booleanPreferencesKey(name)] = it }
        "i:" -> body.toIntOrNull()?.let { prefs[intPreferencesKey(name)] = it }
        "l:" -> body.toLongOrNull()?.let { prefs[longPreferencesKey(name)] = it }
        "f:" -> body.toFloatOrNull()?.takeIf { it.isFinite() }?.let { prefs[floatPreferencesKey(name)] = it }
        "d:" -> body.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { prefs[doublePreferencesKey(name)] = it }
        "s:" -> prefs[stringPreferencesKey(name)] = body
        "S:" -> prefs[stringSetPreferencesKey(name)] = splitPrefSet(body)
    }
}
