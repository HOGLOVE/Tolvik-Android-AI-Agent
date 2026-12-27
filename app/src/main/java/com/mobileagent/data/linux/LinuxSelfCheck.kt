package com.mobileagent.data.linux

/**
 * Linux 自检的判定（纯函数，便于单测）。
 *
 * rootfs 是 Alpine [LinuxEnvironment.ROOTFS_ALPINE_RELEASE]，自检命令回显的是
 * `release=<版本>` 与 `dirs=<根目录>`。判定要点：
 * 1. 版本必须以 rootfs 的真实版本开头——写死版本号会在换 rootfs 后静默失效
 *    （曾经写死 3.24，而实际 rootfs 是 3.21，导致自检永远报「存疑」）；
 * 2. 根目录里不能出现 `system`，那是宿主机 Android 的标志，出现即说明 proot 没隔离。
 */
internal fun linuxSelfCheckPassed(output: String, expectedRelease: String): Boolean {
    if (expectedRelease.isBlank()) return false
    val release = output.lineSequence()
        .firstOrNull { it.startsWith(RELEASE_PREFIX) }
        ?.removePrefix(RELEASE_PREFIX)
        ?.trim()
        ?: return false
    if (!release.startsWith(expectedRelease)) return false
    val dirs = output.lineSequence()
        .firstOrNull { it.startsWith(DIRS_PREFIX) }
        ?.removePrefix(DIRS_PREFIX)
        ?.trim()
    val hostsDirs = dirs?.split(WHITESPACE)?.filter { it.isNotBlank() } ?: return false
    return HOST_ROOT_MARKER !in hostsDirs
}

private const val RELEASE_PREFIX = "release="
private const val DIRS_PREFIX = "dirs="
private const val HOST_ROOT_MARKER = "system"
private val WHITESPACE = Regex("\\s+")
