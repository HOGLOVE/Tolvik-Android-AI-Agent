package com.mobileagent.data.linux

import java.io.File

/**
 * 容器内的「凭据消费助手」：一段很小的 shell 脚本，把宿主注入的环境变量转成
 * git 需要的账号/密码应答。
 *
 * 为什么是脚本而不是写进 `.git-credentials`：
 *  - 写文件等于把长期凭据落在 rootfs 里，rootfs 可被任意容器内进程读到，也会被备份带走；
 *  - `GIT_ASKPASS` 是 git 官方机制，只在需要凭据的那一刻被调用，值来自进程环境，
 *    命令结束即消失。
 *
 * 这**不是** GitHub 专属逻辑：脚本只认「环境变量里有 token」这一件事，
 * 具体注入什么值、要不要注入，全由装配层决定（见 [ContainerCredential]）。
 */
object LinuxCredentialHelper {

    /** rootfs 内的固定相对路径（已释放过的环境按此路径查找，勿随意改）。 */
    const val ROOTFS_REL_PATH = "usr/lib/tolvik/git-askpass.sh"

    /** 注入 `GIT_ASKPASS` 时用的容器内路径。 */
    const val CONTAINER_PATH = "/usr/lib/tolvik/git-askpass.sh"

    /** 脚本读取的环境变量名（与装配层注入的 [ContainerCredential.envVar] 对应）。 */
    const val TOKEN_ENV = "TOLVIK_GIT_TOKEN"

    /** rootfs 解压目录 → 宿主机上脚本的文件对象。 */
    fun scriptFile(rootfsDir: File): File = File(rootfsDir, ROOTFS_REL_PATH)

    /**
     * 脚本正文。
     *
     * git 调用 askpass 时第一个参数是提问文本（`Username for 'https://…'` /
     * `Password for 'https://…'`），按关键字分别应答：
     *  - 用户名固定 `x-access-token`（GitHub 对 PAT / App token 都接受这个占位用户名）；
     *  - 密码回 token 本身。
     *
     * 认不出提问时输出空串而不是报错：git 会把空应答当成「没提供」，退回到
     * 它自己的交互式提问，不会把整条命令变成失败。
     */
    val SCRIPT: String = """
        #!/bin/sh
        # Tolvik 容器凭据助手：把宿主注入的环境变量转成 git 的凭据应答。
        # 值不落盘，仅存在于本次命令的进程环境。
        case "${'$'}1" in
          *sername*"'https://github.com'"*|*sername*"'https://github.com/"*|*sername*"'https://x-access-token@github.com'"*|*sername*"'https://x-access-token@github.com/"*) printf '%s' "x-access-token" ;;
          *assword*"'https://github.com'"*|*assword*"'https://github.com/"*|*assword*"'https://x-access-token@github.com'"*|*assword*"'https://x-access-token@github.com/"*) printf '%s' "${'$'}{$TOKEN_ENV:-}" ;;
          *) printf '%s' "" ;;
        esac
    """.trimIndent() + "\n"

    /**
     * 释放脚本到 rootfs 固定路径并置 0755（askpass 要被 git exec，必须可执行）。
     * 已存在且内容一致时不动，避免每条命令都写一次盘。
     *
     * @return 是否可用；失败只返回 false，调用方据此决定是否注入 `GIT_ASKPASS`。
     */
    fun ensureScript(rootfsDir: File): Boolean = runCatching {
        val target = scriptFile(rootfsDir)
        if (target.isFile && target.canExecute() && target.readText() == SCRIPT) return@runCatching true
        target.parentFile?.mkdirs()
        target.writeText(SCRIPT)
        target.setReadable(true, false)
        target.setExecutable(true, false)
        true
    }.getOrDefault(false)

    /**
     * 纯函数：决定是否注入 `GIT_ASKPASS`。
     *
     * @param hasToken  本次是否真的有 token（没有就不注入，保持旧行为）
     * @param scriptOk  脚本是否已释放到 rootfs
     */
    fun askpassValue(hasToken: Boolean, scriptOk: Boolean): String? =
        if (hasToken && scriptOk) CONTAINER_PATH else null
}
