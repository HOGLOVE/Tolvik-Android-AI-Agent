# 内置 Linux 与 targetSdk 的共存方案

> 架构决策记录 · 适用 `targetSdk = 28`（内置 PRoot Linux 环境）
> 结论先说：**没有运行时绕过**。要升 targetSdk，只能在「换产物」「换执行宿主」「换 rootfs 形态」里选，且都必须真机验证。

---

## 1. 限制的准确边界

### 1.1 按 targetSdk 选 SELinux 域，不是按文件权限位

| targetSdk | SELinux 域 | `app_data_file:file execute` |
|---|---|---|
| ≤ 28 | `untrusted_app_27` | **保留** |
| 29 | `untrusted_app_29` | 移除 |
| 30–31 | `untrusted_app_30` | 移除 |
| 32–33 | `untrusted_app_32` | 移除 |
| ≥ 34 | `untrusted_app_34` | 移除 |

所以 `chmod 755` 无效：DAC 位改完，MAC 检查还在后面拦着。同理 `setExecutable(true)` 也无效。

### 1.2 哪些位置能 exec

| 位置 | SELinux label | 29+ 可执行 |
|---|---|---|
| `nativeLibraryDir`（`/data/app/~~<hash>/<pkg>-<hash>/lib/arm64/`） | `apk_data_file` | **可以** |
| 指向 nativeLibraryDir 的符号链接 | 解析后仍是 `apk_data_file` | **可以** |
| `/system/bin`、`/vendor/bin` | `system_file` | 可以 |
| `/data/local/tmp`（仅 shell 域） | `shell_data_file` | 可以，但 app 自己读不到 |
| `files/` `cache/` `code_cache/` `databases/` `no_backup/` | `app_data_file` | **全部拒绝** |
| `/sdcard`（FUSE） | `fuse` / `media_rw_data_file` | 拒绝（挂载带 `noexec`） |

关键点：检查的是 `execve()` **解析后的最终 inode**，不是路径字符串。这就是「符号链接到 lib 目录能跑」的原因。

### 1.3 本项目被卡住的是 4 个执行点，不是 1 个

实测 `app/src/main/assets/linux/`：rootfs 解压后 9.4 MB、88 个普通文件、335 个符号链接；
`bin/busybox`、`sbin/apk` 均为 `ELF aarch64 PIE, interpreter /lib/ld-musl-aarch64.so.1`；
`proot` 同为 musl 动态链接，字符串里保留 `PROOT_LOADER` / `PROOT_TMP_DIR`。

| # | 执行点 | 现在为什么能跑 | 29+ 会怎样 |
|---|---|---|---|
| 1 | `files/linux/host/proot` | 28 豁免 | 拒绝 |
| 2 | `rootfs/lib/ld-musl-aarch64.so.1`（当显式解释器启动 proot） | 28 豁免 | 拒绝 |
| 3 | `files/linux/tmp/**/loader`（proot 启动时把内置 loader 释放到这里再 exec） | 28 豁免 | 拒绝 |
| 4 | rootfs 内每次 `execve`（`/bin/sh`、`apk`、`python3`…） | 28 豁免 | 拒绝 |

第 3 点最容易漏：**只把 rootfs 搬进 lib 目录不够**，proot 自己的 loader 还在私有目录。
`LinuxEnvironment.tmpDir` 本来就为它建了 `files/linux/tmp`。

### 1.4 两个外部约束

- **安装门槛**：Android 14 拒绝 targetSdk < 23，Android 15 提到 24。**Android 16 的官方 behavior-changes 里没有这条记录**（第三方矩阵显示仍为 24，但没有官方原文，未证实）。趋势是每年 +1，28 现在装得上，余量比直觉薄。
- **商店门槛**：Google Play 自 **2026-08-31 起**，新应用与更新必须 targetSdk ≥ **36**。注意不是 35——按 35 准备会被提交环节拒绝。国内商店普遍滞后，但主流已在 30+。

---

## 2. 四条路线

| 路线 | 做法 | `apk add` 还能用 | 能上架 | 工作量 | 主要风险 |
|---|---|---|---|---|---|
| **A 锁 28**（现状） | 不动 | ✅ | ❌ | 0 | 平台未来抬最低可安装值；无法上任何主流商店 |
| **B 双 flavor** | `full`(28, proot) + `store`(36, 外部后端) | full 可，store 不可 | ✅ | **5–8 天**（含 AGP 升级与全量回归） | 本项目 AGP 8.7.3 天花板是 **35**，要 36 必须先升 AGP + Gradle + Kotlin + Compose 编译器；两套产物维护 |
| **C 换执行宿主** | Shizuku（shell 域 + `/data/local/tmp`）/ Termux `RUN_COMMAND` / SSH 远程 | 视宿主而定 | ✅ | 1–2 周（Shizuku）/ 3–5 天（Termux/SSH） | Shizuku 每次重启要重新激活；安全面扩大（应用获得 shell 能力） |
| **D lib 池（自研）** | 可执行文件打包成 `lib*.so` → 安装时落到 `nativeLibraryDir`，rootfs 里放指向它的符号链接 | ❌ 新装的二进制落在私有目录 | ✅ | 1–2 周 + 真机调 | **无先例可抄**（Termux 有同名设计 APKLF，但未落地且面向原生执行环境，不适用于 proot）；rootfs 被冻结；APK 膨胀；proot loader 需改造 |

### 2.1 已排除的偏方

| 偏方 | 为什么不行 |
|---|---|
| `chmod 755` / `setExecutable` | SELinux 域级拒绝，与文件权限无关 |
| 解压到 `/sdcard` 再执行 | FUSE 挂载 `noexec` |
| `memfd_create` + `fexecve` / `execveat` | 29+ 无 `memfd` 的 execute 权限；30+ 进一步收紧 |
| 静态 busybox | Android 11+ 的 seccomp 会以 SIGSYS 杀掉静态 non-PIE musl |
| `system_linker_exec` 类 hook | Termux 评估后拒绝：安全风险 + 违反商店政策 + 随时被 patch |
| AVF 微虚拟机 | `USE_CUSTOM_VIRTUAL_MACHINE` 是 `signature\|privileged`，第三方 app 拿不到 |
| 用户态 Linux (UML) | 无 arm64 移植 |

---

## 3. 推荐

### 短期（现在）：A 不动
Android 15 的最低可安装 targetSdk 是 24（Android 16 官方未记录该项变更），28 的包现在装得上、跑得动。没有必须升级的外部压力时，不拿功能换版本号。

### 中期（要上架时）：B + C 组合
- `full` flavor：targetSdk 28，内置 proot，自用/侧载。
- `store` flavor：targetSdk 36，内置 Linux 入口改为「连接外部环境」（Termux `RUN_COMMAND` 或 SSH），不做功能阉割式删除，而是换成真实可用的远程后端。
- **前置动作**：`compileSdk` 必须先到 36，而 AGP 8.7.3 最高支持 35 —— 得先升 AGP（8.9+）、Gradle、Kotlin、Compose 编译器，再跑全量单测回归。这一步的风险远大于「加一个 flavor」本身，不要低估。

`store` 版为什么不用 D：`apk add` 是本项目明示的能力（`strings.xml` 写着「如 apk add python3」，`LinuxPresets` 提供 python/node/git 预设），D 会让它失效。

### 只有「必须单包 + targetSdk 36 + 自带 Linux」时才选 D
那意味着接受 rootfs 冻结：预置包全塞进 APK，`apk add` 下线，`pip`/`npm` 的纯脚本包仍可用，编译产物不可执行。

---

## 4. 走 D 时的实施清单（含四个坑）

1. **打包**：`jniLibs/arm64-v8a/` 放 proot、loader、`ld-musl`、busybox、apk 及其 `.so` 依赖；
   `packaging { jniLibs { useLegacyPackaging = true } }`（否则不落盘，`nativeLibraryDir` 是空的）。
2. **路径每次安装都变**：`nativeLibraryDir` 含随机 hash（`/data/app/~~xxx/...`），**不要写死**。
   用 `-b <nativeLibraryDir>:/opt/apklib`，rootfs 里放**指向 `/opt/apklib/...` 的 guest 符号链接**；
   每次启动用新路径重建 bind 即可，升级 APK 不会失效。
3. **loader 坑**：设置 `PROOT_LOADER=<nativeLibraryDir>/libprootloader.so`，
   否则 proot 仍会把 loader 释放到 `PROOT_TMP_DIR` 再 exec，照样拒绝。
   `PROOT_TMP_DIR` 只用来放数据。
4. **权限位坑（会让你查错方向）**：`PROOT_LOADER` 指向的文件若没有 x 位，proot 报的是
   「it seems the current temporary directory (%s) is mounted with no execution permission / Please set PROOT_TMP_DIR…」，
   而 `%s` 填的是 **loader 路径**，不是临时目录。先 `stat` 那 4 个文件的 mode 确认有 x 位，再去怀疑别的。
5. **解释器坑**：`/lib/ld-musl-aarch64.so.1` 必须也是指向 apklib 的符号链接，
   否则动态二进制起不来（PT_INTERP 由 proot 的 loader 在 guest 空间解析）。
6. **能力边界要写进 UI**：明确告知「本版本为固定镜像，不支持安装新的系统包」。

---

## 5. 验证方法

无真机也能做的一半：
- 把 rootfs 里 88 个 ELF 与 335 个符号链接的映射表生成出来，核对「每个可执行路径都能落到 apklib」；
- 单测断言：没有任何 rootfs 路径指向 `files/` 内的真实 ELF（只允许指向 `/opt/apklib`）；
- `aapt dump badging` 核对 targetSdk 与 `extractNativeLibs`。

必须真机测的：
- proot loader 从 `apk_data_file` 取 ELF 并 `mmap(PROT_EXEC)` 是否被允许；
- 升级 APK 后旧 bind 路径失效、重建后是否恢复；
- 冷启动首次解压后立即执行（不重启进程）。

---

## 6. 影响面（若做 B）

| 文件 | 改动 |
|---|---|
| `gradle/libs.versions.toml` + `gradle-wrapper.properties` | **AGP 8.7.3 → 8.9+、Gradle 8.11.1 → 8.13+**（否则 compileSdk 36 编不过） |
| `app/build.gradle.kts` | `compileSdk = 36`；`flavorDimensions` + 两个 flavor 的 `targetSdk`/`BuildConfig` |
| `app/src/full/AndroidManifest.xml` | `WRITE_EXTERNAL_STORAGE(maxSdk 29)` |
| `app/src/store/AndroidManifest.xml` | 移除内置 Linux 服务声明，改 `queries` 声明 Termux |
| `data/linux/LinuxBackend.kt`（新） | 接口：`isAvailable()` / `ensureReady()` / `run(cmd)` |
| `data/linux/ProotBackend.kt`（新，full） | 现有 `LinuxEnvironment` + `LinuxRunner` 的封装 |
| `data/linux/ExternalBackend.kt`（新，store） | Termux `RUN_COMMAND` / SSH |
| `ui/settings/LinuxEnvController.kt` | 依赖接口而非具体实现；按 `BuildConfig.LINUX_BACKEND` 分支 |
| `docs/RELEASE-BUILD.md` | 两套产物的构建与分发说明 |

---

## 7. 一句话

**28 不是技术债，是 Termux 用了 10 年的同一个选择。** 真正的风险不是「升不上去」，而是「将来某天平台把最低可安装值抬过 28」——那时候必须有第二条腿（D 或 C）。所以现在就把执行后端抽成接口，比现在硬升 targetSdk 划算得多。
