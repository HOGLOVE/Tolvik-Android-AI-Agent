/*
 * Tolvik proot 容器兼容 shim（Alpine/musl/aarch64）
 *
 * 背景：Tolvik 的 proot 容器里有两个 syscall 层面的缺陷，会打死任何 JVM 服务端与构建：
 *  1) accept（syscall 202）被 seccomp 以 SIGSYS（信号 31）杀掉，而 accept4（242）正常。
 *     JDK 17 的 libnet.so 只导入传统 accept → Gradle/Kotlin daemon 一监听就死。
 *     注意：musl 的 accept4(fd, addr, len, 0) 在 flags==0 时会**回退调用 accept()**，
 *     所以必须直发 syscall(SYS_accept4)，不要用 musl 包装（v1 的教训）。
 *  2) remove() 对目录失败（proot 下首个 unlinkat 可能返回 ENOENT/EISDIR），
 *     而 unlinkat(AT_REMOVEDIR) 正常 → JDK 的 File.delete()/deleteRecursively()
 *     删构建目录必炸（例如 kspDebugKotlin 清理 generated 目录）。
 *
 * 用法：LD_PRELOAD=/path/accept4shim.so <命令>
 * 注意：musl 对加载不到的 LD_PRELOAD 静默忽略，验证必须断言 shim 出现在 /proc/<pid>/maps。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef SYS_accept4
#define SYS_accept4 242
#endif

int accept(int fd, struct sockaddr *addr, socklen_t *addrlen) {
    return (int) syscall(SYS_accept4, fd, addr, addrlen, 0);
}

int accept4(int fd, struct sockaddr *addr, socklen_t *addrlen, int flags) {
    return (int) syscall(SYS_accept4, fd, addr, addrlen, flags);
}

int remove(const char *path) {
    if (syscall(SYS_unlinkat, AT_FDCWD, path, 0) == 0) return 0;
    /* 首个调用失败的原因不可靠（proot 对目录可能返回 ENOENT 而非 EISDIR），
       一律再按“删除目录”试一次；仍失败则保留首次的 errno 返回。 */
    int saved = errno;
    if (syscall(SYS_unlinkat, AT_FDCWD, path, AT_REMOVEDIR) == 0) return 0;
    errno = saved;
    return -1;
}
