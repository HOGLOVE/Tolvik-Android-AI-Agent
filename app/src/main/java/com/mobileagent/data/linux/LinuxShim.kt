package com.mobileagent.data.linux

import java.io.File

/**
 * 容器兼容 shim：用 LD_PRELOAD 覆盖 accept / accept4 / remove 三个函数。
 *
 * 为什么需要（本机实测，详见 tools/README-container-shims.md）：
 *  - accept（aarch64 #202）被 seccomp 以 SIGSYS(31) 杀掉，而 musl 的 accept4(fd, a, l, 0)
 *    在 flags==0 时会回退调用 accept() → 任何用传统 accept() 的程序（JDK 的 libnet.so、
 *    busybox `nc -l`）一监听就死；
 *  - proot 下 musl 的 remove() 删【目录】返回 ENOENT（不会回退 rmdir），而 JDK 的
 *    File.delete() / deleteRecursively() 正是走 remove() → 删目录必失败。
 *
 * 产品化路径：shim 随 APK 放在 assets/linux/，初始化时释放到 rootfs 固定路径，
 * 之后由 [LinuxRunner] 通过容器内环境变量 LD_PRELOAD 自动注入，用户无需手工设置。
 */
object LinuxShim {

    /** APK assets 里的 shim（与 proot、alpine_rootfs.dat 同目录）。 */
    const val ASSET_PATH = "linux/accept4shim.so"

    /** rootfs 内的固定相对路径（已初始化过的环境按此路径查找，勿随意改）。 */
    const val ROOTFS_REL_PATH = "usr/lib/tolvik/accept4shim.so"

    /** 注入 LD_PRELOAD 时用的容器内路径。 */
    const val CONTAINER_PATH = "/usr/lib/tolvik/accept4shim.so"

    /** rootfs 解压目录 → 宿主机上 shim 的文件对象。 */
    fun shimFile(rootfsDir: File): File = File(rootfsDir, ROOTFS_REL_PATH)

    /**
     * 纯函数：决定是否注入 LD_PRELOAD，以及注入什么值。
     *
     * @param enabled    设置里的「容器兼容模式」开关
     * @param shimExists shim 是否已释放到 rootfs 固定路径
     * @return 注入值；null 表示不注入（回退旧行为）
     */
    fun ldPreloadValue(enabled: Boolean, shimExists: Boolean): String? =
        if (enabled && shimExists) CONTAINER_PATH else null
}
