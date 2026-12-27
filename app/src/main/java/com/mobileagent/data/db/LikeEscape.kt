package com.mobileagent.data.db

/** 把用户输入转成 SQL LIKE 的「包含」模式，并转义通配符（% _ \）。 */
fun likeContainsPattern(query: String): String {
    val escaped = query
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
    return "%$escaped%"
}
