package com.mobileagent.data.linux

/**
 * 一条要注入容器的凭据。
 *
 * 宿主**不认识具体服务**：它只负责把 [value] 放进容器内名为 [envVar] 的环境变量，
 * 容器内工具怎么消费（`GIT_ASKPASS`、`.netrc`、`curl -u` 等）由容器侧配置决定。
 * 这样新增一个服务只需在装配处多返回一条，执行层与 UI 都不用动。
 *
 * 安全边界：
 * - **不落盘**：值只活在本次命令的进程环境里，命令结束即消失，不会写进 rootfs
 *   或 `.git-credentials`。
 * - [LinuxRunner] 经 `ProcessBuilder.environment()`（execve 的 envp）注入，值**不出现
 *   在命令行参数里**，宿主机上 `ps` 读不到；宿主侧先清空继承来的环境再写入容器变量，
 *   容器内看不到 Android 的 `ANDROID_*` / `BOOTCLASSPATH` 等。
 * - 值来自应用内已加密存储的凭据（见 `SettingsStore`），执行层拿到的只是明文副本，
 *   用完不缓存、不写日志。
 */
data class ContainerCredential(
    /** 容器内的环境变量名，如 `TOLVIK_GIT_TOKEN`。 */
    val envVar: String,
    /** 凭据值；空串视为未配置，注入阶段直接跳过。 */
    val value: String
) {

    /** 环境变量名不合法时注入会被宿主侧拒绝，必须挡在注入之前。 */
    fun isValid(): Boolean = ENV_NAME.matches(envVar) && value.isNotEmpty()

    companion object {

        /** POSIX 环境变量名：字母或下划线开头，其后为字母/数字/下划线。 */
        private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        /**
         * 过滤掉空值与非法名。
         * 放在数据类上而不是调用方：注入路径（[LinuxRunner]）只应看到已经合法的条目，
         * 否则每个调用点都要重复一遍判断，漏一处就是一个只在特定命令下才炸的 bug。
         */
        fun sanitize(list: List<ContainerCredential>): List<ContainerCredential> =
            list.filter { it.isValid() }
    }
}
