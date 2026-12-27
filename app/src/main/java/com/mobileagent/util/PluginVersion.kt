package com.mobileagent.util

/**
 * 插件版本比较与更新判定（纯函数，可 JVM 单测）。
 *
 * 版本串形如 `1.2.3` / `1.2.3-beta` / `v1.2`；只比较点分数字段，
 * 预发布后缀（`-beta` 这类）按「小于同号正式版」处理：先比数字，数字相同则有后缀的一方更旧。
 */
object PluginVersion {

    /** -1 = [a] 更旧，0 = 相同，1 = [a] 更新，null = 任一侧无法解析。 */
    fun compare(a: String, b: String): Int? {
        val pa = parse(a) ?: return null
        val pb = parse(b) ?: return null
        val size = maxOf(pa.numbers.size, pb.numbers.size)
        for (i in 0 until size) {
            val na = pa.numbers.getOrElse(i) { 0 }
            val nb = pb.numbers.getOrElse(i) { 0 }
            if (na != nb) return if (na < nb) -1 else 1
        }
        // 数字全相同：无后缀（正式版）比有后缀（预发布）更新
        if (pa.prerelease.isEmpty() != pb.prerelease.isEmpty()) {
            return if (pa.prerelease.isEmpty()) 1 else -1
        }
        return if (pa.prerelease == pb.prerelease) 0 else pa.prerelease.compareTo(pb.prerelease)
    }

    /** [remote] 是否比 [local] 更新（无法解析时保守返回 false = 不提示更新）。 */
    fun hasUpdate(local: String, remote: String): Boolean =
        compare(local, remote)?.let { it < 0 } ?: false

    private data class Parsed(val numbers: List<Int>, val prerelease: String)

    private fun parse(raw: String): Parsed? {
        val text = raw.trim().removePrefix("v").removePrefix("V")
        if (text.isEmpty()) return null
        val dash = text.indexOf('-')
        val core = if (dash >= 0) text.substring(0, dash) else text
        val suffix = if (dash >= 0) text.substring(dash + 1) else ""
        val numbers = core.split('.')
            .mapNotNull { part -> part.trim().takeWhile { it.isDigit() }.toIntOrNull() }
        // 至少要解析出一个数字段，否则 "abc" / "" 都算非法
        if (numbers.isEmpty()) return null
        return Parsed(numbers, suffix.trim())
    }
}
