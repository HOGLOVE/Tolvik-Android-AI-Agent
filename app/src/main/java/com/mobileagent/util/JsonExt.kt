package com.mobileagent.util

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * 安全读取 JSON 标量：元素不是 [JsonPrimitive] 时返回 null。
 * 直接用 `jsonPrimitive` 扩展在元素为对象/数组时会抛异常，解析外部输入时应使用本扩展。
 */
fun JsonElement?.asTextOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

fun JsonElement?.asBooleanOrNull(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
