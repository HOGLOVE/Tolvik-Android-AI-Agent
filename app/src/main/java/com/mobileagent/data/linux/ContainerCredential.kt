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
 * - [LinuxRunner] 用 `env -i` 清空宿主环境，所以值必须经 proot 命令行参数传入，
 *   因而 `ps` 可见（与既有 `LD_PRELOAD` 同一条路径）。不要在容器里跑不可信的常驻进程。
 * - 值来自应用内已加密存储的凭据（见 `SettingsStore`），执行层拿到的只是明文副本，
 *   用完不缓存、不写日志。
 */
data class ContainerCredential(
    /** 容器内的环境变量名，如 `TOLVIK_GIT_TOKEN`。 */
    val envVar: String,
    /** 凭据值；空串视为未配置，注入阶段直接跳过。 */
    val value: String
) {

    /** 环境变量名不合法时 `env -i` 会把它当成要执行的命令，必须挡在注入之前。 */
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
