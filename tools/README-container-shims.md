# 本容器里 JDK/Gradle 构建的环境级阻塞与 shim

Tolvik 自带的 Alpine/proot 容器（Android app 沙箱内）不是普通 Linux 容器。它有三个
**与项目源码无关的环境缺陷**会让 JDK 构建失败。本文档记录现象、根因、证据与修法，
供交接与 B（产品级修复）使用。

当前状态（2026-10-16）：**三个阻塞全部绕过，构建一把通过** ——
`:app:testDebugUnitTest` 372 用例全绿 + `:app:assembleDebug` 出
`app/build/outputs/apk/debug/app-debug.apk`（25,140,828 B，md5 `bcc4ff882a38c27400a5c1417b2dddfe`，
`unzip -t` 无错）。入口脚本：`sh tools/build-with-shim.sh`。

---

## 阻塞 1：`accept` 被 seccomp 杀 → accept4 shim（✅ 已解决）

### 现象

任何 JVM 服务端进程（Gradle daemon、Kotlin compile daemon）**启动即死**：
`Unable to start the daemon process.` / `.kotlin/errors/*.log` 里的
`The daemon has terminated unexpectedly on startup`

### 根因

`/proc/self/status` 显示 `Seccomp_filters=2`（Android 应用沙箱 + proot 自带 seccomp 加速）。
过滤规则：**杀掉传统 `accept`（aarch64 #202）→ SIGSYS(31)；放行 `accept4`（#242）**。
JDK 17 的 `libnet.so` 只导入 `accept`，所以一 accept 就被杀。

### v1 为什么无效（重要教训）

第一版 shim 是 `accept(){ return accept4(fd, addr, len, 0); }` —— **完全无效**，实测仍被杀。
隔离实验（`exit=159` = 128+31 SIGSYS）：

| 实验 | 结果 |
|---|---|
| raw syscall 242 `accept4` | OK |
| raw syscall 202 `accept` | exit=159 被杀 |
| musl `accept(fd,NULL,NULL)` | exit=159 被杀 |
| **musl `accept4(fd,NULL,NULL,0)`** | **exit=159 被杀** ← 关键 |
| musl `accept4(fd,NULL,NULL,SOCK_CLOEXEC)` | OK |
| musl `accept4(fd,NULL,NULL,SOCK_NONBLOCK)` | OK |

**musl 的 `accept4()` 在 `flags == 0` 时会回退调用 `accept()`**，于是又走回被禁的 202。

### 修法（`tools/accept4shim.c`，已验证 ✓）

```c
int accept(int fd, struct sockaddr *addr, socklen_t *addrlen) {
	return (int)syscall(SYS_accept4, fd, addr, addrlen, 0);
}
int accept4(int fd, struct sockaddr *addr, socklen_t *addrlen, int flags) {
	return (int)syscall(SYS_accept4, fd, addr, addrlen, flags);
}
```

**直发 242 号系统调用，绕开 musl 包装**；同时覆盖 `accept4` 防调用方用 `flags==0` 走回老路。
编译（必须 Alpine/musl/aarch64，勿加 `-static`/`-fvisibility=hidden`/version script）：

```sh
gcc -shared -fPIC -O2 -o accept4shim.so accept4shim.c
```

> **编译环境（2026-10-19 更新）**：本容器**本身就是** aarch64 + musl Alpine 3.21，可直接编译，
> 不需要外部环境（该历史环境已停用，见 HANDOVER 头部）。但容器默认**不带编译器**
> （实测 `gcc/cc/clang/make` 全 MISSING，SDK 也无 NDK/clang），需要时先
> `apk add gcc musl-dev binutils`。注意 proot 下 apk 装大包可能失败/卡死，
> 失败会污染 `/etc/apk/world`，需手工清理；网速约 60KB/s，耗时可能 20 分钟以上。
> 编完务必同步 `app/src/main/assets/linux/accept4shim.so`（该份入库随包发布）并跑
> `sh tools/verify-compat-injection.sh all` 验收。

### 拦截机制本身没问题（GOT 取证）

用 `/proc/<pid>/mem` 直接读 GOT（脚本 `/tmp/st/got.py`，`/tmp/st/gotlib.py` 会自动把 maps 里的
`/data/user/0/com.mobileagent/files/linux/rootfs` 前缀换成容器内路径）：

```
busybox       .rela.plt accept: GOT@=0x30000ef760 -> 0x72402b7680  => shim ✓
JVM libnet.so .rela.plt accept: GOT@=0x7b5c8ddcb8 -> 0x7b77fea680  => shim ✓（dlopen 进来的库同样被劫持）
dlsym(RTLD_DEFAULT,"accept") = shim 的 accept
```

---

## 阻塞 2：proot 下 musl `remove()` 删目录返回 ENOENT → remove shim（✅ 已解决，v3）

### 现象

accept 层修好后，构建跑到第 31 个任务失败：

```
Execution failed for task ':app:kspDebugKotlin'.
> java.io.IOException: Could not delete '/workspace/app/build/generated/ksp/debug/kotlin'
```

### 根因（最小复现，**与 shim 无关**，带/不带 shim 都失败）

```java
new File("/workspace/t-repro-empty").delete()   // -> false，目录还在
```

精确到 syscall 层（python/ctypes 实测）：

| 调用 | 结果 |
|---|---|
| `unlinkat(AT_FDCWD, 目录, 0)` | errno=21 **EISDIR**（正确） |
| `unlink(目录)` | errno=21 EISDIR（正确） |
| **`remove(目录)` ← JDK `File.delete()` 用的就是它** | **ret=-1, errno=2 ENOENT，目录未删** |
| `rmdir(目录)` / `unlinkat(..., AT_REMOVEDIR)` | **成功** |
| busybox `rm -rf 目录` / python `os.rmdir` | 成功 |

`remove(文件)` 正常，只有**目录**失败，且 `/workspace`（bind mount）、`/tmp`、`/root` 都一样
→ 不是路径/挂载问题，是 musl(aarch64) 的 `remove()` 在 proot 下走了坏路径。
JDK 的 `File.delete()` → `remove()`；AGP 里用 `java.nio.Files` 的删除没事，用
`File.delete()/deleteRecursively()` 的都炸（KSP 就是后者）。

### 可拦截性（GOT 取证）

```
libjava.so:  未定义符号 {remove:1}；可拦截重定位 [('remove', '.rela.plt', 1026)]
libjvm.so:   未定义符号 {unlink:1, remove:1}；[('remove','.rela.plt',1026), ('unlink','.rela.plt',1026)]
```

即 `remove` 是 PLT 调用 → **LD_PRELOAD 可劫持**，和 accept 完全同一套路。

### v3 修法（要点：**proot 的 errno 不可信，别做 errno 白名单**）

```c
int remove(const char *path) {
	int r = (int)syscall(SYS_unlinkat, AT_FDCWD, path, 0);   /* 直发，不走 musl 包装 */
	if (r == 0) return 0;
	int e = errno;                                            /* 留住首次 errno */
	if (syscall(SYS_unlinkat, AT_FDCWD, path, AT_REMOVEDIR) == 0) return 0;
	errno = e;
	return -1;
}
```

第一版按「`errno==EISDIR/EPERM` 才补 `AT_REMOVEDIR`」写是**错的**：proot 给的是 ENOENT，
白名单会直接漏过。**不依赖 errno、一律补一次 `AT_REMOVEDIR`** 才稳。

### 验证证据（v3）

- 最小用例 `java Del`：**9/9 pass**（空目录、嵌套目录、普通文件、符号链接、`deleteRecursively`）；
  同一用例**不带 shim** 时 7 项失败 → 证明是 shim 生效，不是用例本身不严格。
- accept 回归：`NET2 OK`（不带 shim 仍 `exit=159`）。
- 整链：上次的爆点 `:app:kspDebugKotlin` 本次直接通过。

---

## 阻塞 3：内存压力下整组被 SIGKILL → 降内存配置（✅ 已绕过；死因未直接证实）

### 现象（2026-10-16 08:47 那次）

构建跑到 `:app:compileDebugKotlin` 时，**08:49:53 整组无声消失**：

- `build.log` 与 Gradle daemon 日志（`/root/.gradle/daemon/8.11.1/daemon-<pid>.out.log`）
  **同时停在同一行**，之后再无任何输出；
- 脚本**连 `EXIT=` 收尾行都没写**（说明连 shell 一起被 SIGKILL，EXIT trap 没机会跑）；
- **无** `hs_err_pid*.log`、**无** OOM 文本、**无** `Bad system call`（若某个进程死于 SIGSYS，
  ash 会打印这个）。脚本、client、daemon、Kotlin daemon 一起消失。

### 旁证与推断

- 构建前 `/proc/meminfo`：`MemFree ≈ 116 MB`、`SwapTotal 8.0 G / SwapFree 5.5 G`（**已用 2.8 G swap**）；
- 而当时同时要起两个大 JVM：Gradle daemon（`org.gradle.jvmargs=-Xmx2048m`）+ Kotlin compile daemon
  （默认同样吃大堆），再加编译中的 metaspace；
- 「整组 SIGKILL + 无任何日志」符合内存压力下被系统/OOM 整组带走，而 SIGSYS 单点死亡会留 `Bad system call`。

**未直接证实**：本容器读不到内核日志（`dmesg` 自己就被 seccomp SIGSYS 杀，ash 打印 `Bad system call`），
`/sys/fs/cgroup/memory/...` 对 app cgroup 不可读，所以没有 OOM 事件的硬证据。结论是**高置信推断**。

### 处置（已验证有效的配方）

1. **降内存、只留一个大 JVM**：`-Dorg.gradle.jvmargs="-Xmx1536m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8"`
   + `-Pkotlin.compiler.execution.strategy=in-process`（Kotlin 编译器跑进 Gradle daemon，
   不再另起 Kotlin daemon）+ `--max-workers=1`。
2. **加资源水位观测**：`tools/mon.sh` 在**独立 proot 会话**里每 5s 记录
   `MemAvailable / SwapFree / java 进程数与总 RSS / 存活的 proot 会话 pid`；
   构建脚本心跳里也带上 `avail=/swapfree=`。这样再被打死时能区分
   「应用级整组被杀（monitor 也停）」与「单个 proot 会话死（另一个会话的 monitor 还在写）」。
3. 实测结果：08:58:13 起跑 → **09:08:19 EXIT=0**，全程未再出现异常消失；
   `java_rss` 峰值约 1.4 GB（旧配置是 2 GB×2 起步）。

---

## 这个容器里其他已知环境事实（排查时别踩）

- **网速约 60 KB/s**。不带 `--info` 时 Gradle **不打印下载进度**，看起来像死锁（CPU 0、日志不动）。
  实际是在下 `material-icons-extended-android-1.7.6.aar`（35.7 MB）这类大包。
  排查请用 `--info` + 看 `/root/.gradle/.tmp/gradle_download*` 是否增长。
- **busybox `find` 不支持 `-newermt`**，且失败信息若被 `2>/dev/null` 吞掉会得到“没有任何文件变动”
  的**假结论**。判断文件是否增长请用 `stat -c %s` 前后对比。
- `/proc/net/tcp`、`/proc/<pid>/net/*` 被 Android SELinux 拒绝（Permission denied），
  `busybox netstat` 因此显示空表 → 不代表没有连接。
- `/proc/<pid>/fd/1`、`fd/2` 对 Gradle daemon 指向 `/dev/null`，所以 `kill -3` 的线程转储会被丢弃。
- `jstack`/`jcmd` 在本容器**attach 失败**（`Connection reset by peer`），普通 JVM 也一样。
  要转储只能 `kill -3`（且要求 stdout 没被重定向到 /dev/null）。
- **seccomp 黑名单比已知的更宽**：`dmesg`（`syslog` 系统调用）也会被 SIGSYS 杀掉，
  ash 打印 `Bad system call` —— 这个字符串可以用来区分“SIGSYS 单点死”与“整组 SIGKILL”。
- Gradle daemon 日志会警告 `Unable to set daemon's environment variables to match the client
  ... There is no native integration`。实测 daemon 仍继承了 `LD_PRELOAD`（被客户端 fork）。
- `pkill -f <模式>` 会匹配到**执行该命令的自身 shell**（因为模式出现在自己的 cmdline 里）而自杀，
  写模式时用 `mon[.]sh` 这类不自匹配的写法。
- 用 `LD_PRELOAD` 后台跑长任务时，`run_shell` 会等后台子进程持有管道而**超时**（exit=-1），
  进程仍在跑；但 `setsid nohup ... </dev/null >/dev/null 2>&1 &` 的进程不会被这次超时带走
  （已实测：monitor 在独立会话里活过了工具的 kill）。

## 逐层 shim 继承取证（L1–L4，全部 ✅）

`procwatch-v3.log` 记录每个 java 进程**首次出现**时的 `environ` 与 `maps`：

```
[t=+5s]   pid=11368 L1-client          environ: LD_PRELOAD=/workspace/tools/accept4shim.so   shim_maps=3
[t=+10s]  pid=11458 L2-gradle-daemon   environ: LD_PRELOAD=/workspace/tools/accept4shim.so   shim_maps=3
[t=+225s] pid=17342 L9-other           environ: LD_PRELOAD=/workspace/tools/accept4shim.so   shim_maps=3
[t=+490s] pid=30317 L4-test-worker     worker.org.gradle.process.internal.worker.GradleWorkerMain
                                        environ: LD_PRELOAD=...                               shim_maps=3
```

L3（Kotlin compile daemon，`kotlin.compiler.execution.strategy=in-process` 之前那轮）同样
`environ` 有 `LD_PRELOAD` + `shim_maps=3`。**四层全部继承到 shim**，此前“测试 worker 未验证”的
空白已补齐。

## 产品化（B-完整）：App 自带 shim，容器内命令自动注入

A 阶段只解决了「本机能自建」，但每次构建都要手工 `LD_PRELOAD=... ./gradlew ...`。B-完整 把它变成产品行为：

### 落点与注入点
- **随包发**：`app/src/main/assets/linux/accept4shim.so`（与 `proot`、`alpine_rootfs.dat` 同目录）
- **释放到 rootfs 固定路径**：`/usr/lib/tolvik/accept4shim.so`（宿主机上是
  `<filesDir>/linux/rootfs/usr/lib/tolvik/accept4shim.so`），权限 **0644**（容器内任意 uid 都要读得到）；
  失败只 `Log.w`，**不阻断**容器启动
- **注入**：`LinuxRunner.buildArgs/buildShellArgs` 在 proot 命令行的 `env -i` **之后**追加一条
  `LD_PRELOAD=<容器内路径>`。⚠️ **必须放容器内环境**：`/usr/bin/env -i … /bin/sh -c <cmd>` 会把宿主
  环境清掉，用 `ProcessBuilder.environment()` 传 `LD_PRELOAD` 传不进容器（这点决定了参数要加在 `env -i` 后面）
- **判定**：纯函数 `LinuxShim.ldPreloadValue(enabled, shimExists)` —— 开关关 或 shim 缺失 ⇒ 不注入（旧行为）
- **开关**：设置 → Linux 环境 → 兼容性 → 容器兼容模式（默认开）。存 SharedPreferences
  （`data/prefs/LinuxCompatStore.kt`；与 `LanguageStore` 同因：执行命令时要**同步**读，DataStore 只能挂起读）
- **老环境升级**：`LinuxEnvironment.compatPreloadValue()` 在「开关开 + shim 缺」时**补写一次**，
  所以装了新 APK 不必要求用户重建 rootfs

### 实测（本容器就是 App 的 rootfs，2026-10-16）
把 shim 放到 `/usr/lib/tolvik/`，用 `env -i … LD_PRELOAD=/usr/lib/tolvik/accept4shim.so /bin/sh -c …`
（= 产品注入的等价形式）对比，即 `sh tools/verify-compat-injection.sh all`：

| 验收项 | 关（不注入） | 开（注入） |
| --- | --- | --- |
| busybox `nc -l -p 12345` | 客户端 Connection refused；nc **exit=159** | 客户端连上，服务端收到 `hello-from-client` |
| JVM `ServerSocket` bind/listen | bind ok，**accept 时 exit=159** | `socket.accept=ok`，客户端收到 `hi-from-jvm` |
| `File.delete(空目录)` | **false**，目录残留 | **true**，已删 |
| 递归删目录树 | false | true |
| `shim_maps` | 0 | 3 |

159 = 128+31 = SIGSYS。`env -i` 注入对**动态链接**的 busybox/JVM 有效（Alpine 的 `/bin/busybox`
是动态链接的；纯静态二进制 LD_PRELOAD 无效，本容器不需要）。

## 验收命令

```sh
sh tools/build-with-shim.sh                 # 默认 :app:testDebugUnitTest :app:assembleDebug
sh tools/build-with-shim.sh /path/shim.so :app:testDebugUnitTest   # 也可只跑单测
sh tools/verify-compat-injection.sh all     # 产品层注入验收（关 vs 开：nc / JVM / 删目录）
```

脚本内置：`LD_PRELOAD` 装载断言（**musl 对加载不到的 LD_PRELOAD 静默忽略，必须断言 maps**）→
procwatch 逐层取证 → 30s 心跳（体积增量 + 内存水位）→ 收尾自动汇总用例数与 APK。
产物：`/workspace/build.log`、`/workspace/build.status`、`/workspace/procwatch-v3.log`。

## 分步执行：先出包，再单测（`--merge-from`）

一次跑完 `:app:assembleDebug :app:testDebugUnitTest` 在内存紧张时可能被整组 SIGKILL
（见阻塞 3）。可拆成两步分别执行，第二步用 `--merge-from` 声明"与出包同一轮发布"，
把第一步已写入的 `apk=` 指纹继承到最终 status，使 `build.status` 同时具备
`apk=` / `apk_fresh=1` / `test_fresh=1` / `test_batch`：

```sh
# 第一步：出包（本次真 assemble，写 apk=<本次实测 md5>）
sh tools/build-with-shim.sh /workspace/tools/accept4shim.so :app:assembleDebug --rerun-tasks

# 第二步：单测（本次未 assemble，从第一步的 status 继承 apk=）
sh tools/build-with-shim.sh /workspace/tools/accept4shim.so :app:testDebugUnitTest --rerun-tasks --merge-from /workspace/build.status
```

约束：

- **`--merge-from` 只接受绝对路径**（如 `/workspace/build.status`）。脚本第二步会 `cd` 到
  工作目录，相对路径会失效；且仅支持空格分开的 `--merge-from <path>`，不支持 `--merge-from=<path>`。
- **不传 `--merge-from` 时行为与旧版完全一致**：本次没跑 assemble 就不会写 `apk=`，
  `build.status` 保持旧格式，release 照常判缺 `apk=`。
- **仅本次未 assemble 时才尝试继承**：若本次命令里含 `assembleDebug`（`apk_fresh=1`），
  `--merge-from` 被忽略并在 `build.log` 写明，使用本次真实 `apk=`。
- **继承有校验，不满足则拒绝、不伪造**：旧 status 缺 `apk=`、`apk_fresh≠1`、或其 `apk=`
  与当前 APK 的 md5 不一致时，一律不继承（不写 `apk=`，`apk_fresh` 保持 0），在
  `build.log` 写明拒绝原因，release 自然判缺 `apk=` FAIL。继承成功时额外写
  `merged_from=<旧 status 的 end 值>` 供追溯（gate 忽略该字段）。
- 继承在脚本刚启动、写 `RUN` 行**之前**把旧 status 读入内存快照，因此把
  `--merge-from` 指向 `build.status` 自身也不会被本轮 `RUN` 覆盖影响。

---

## 文件清单

- `accept4shim.c`（1893 B，md5 `c9543f9afddbb164279937eba18050f8`）/
  `accept4shim.so`（70712 B，md5 `fa6768febd19cf009845870c569af28d`）：**v3，已验证有效**，
  一个 .so 覆盖 `accept` / `accept4` / `remove`。
  v1（无效版本）在提交 `42ff33e`、v2 在 `5b54384` 里留档。`.so` 不入库（`.gitignore: /tools/*.so`），
  丢失后用上面的 gcc 一行命令重编。
- `build-with-shim.sh`：带断言与取证的一键脚本（**必须带 LD_PRELOAD**，否则 daemon 死在 accept）。
- `mon.sh`：独立会话资源监视器，用于判别“整组被杀”还是“单会话死”。
- `verify-compat-injection.sh`：**产品层注入**的验收脚本（busybox nc / JVM ServerSocket / 删目录，
  关 vs 开 对比），在容器内 `sh tools/verify-compat-injection.sh all` 即可复现上面的表格。
- 产品侧代码（B-完整）：`data/linux/LinuxShim.kt`（路径常量 + 纯函数判定）、
  `data/prefs/LinuxCompatStore.kt`（开关持久化）、`data/linux/LinuxEnvironment.kt`（释放/补写 shim、开关读写）、
  `data/linux/LinuxRunner.kt`（把 `LD_PRELOAD` 注入到 `env -i` 之后的容器内环境）、
  `ui/settings/screens/LinuxScreen.kt` + `ui/settings/SettingsViewModel.kt`（开关 UI）。
  ⚠️ `app/src/main/assets/linux/accept4shim.so` **入库**（产品要发出去），与 `tools/*.so` 不入库的规则不同。
