# 第三方组件与开源许可清单

> **本文件由 `tools/gen-notices.py` 现场实测生成，不是手抄清单。**
> 重新生成：`python3 tools/gen-notices.py`（脚本自己跑 gradle、自己解 APK 与 rootfs）
>
> 取证来源：
>
> - 依赖清单：`./gradlew :app:dependencies --configuration releaseRuntimeClasspath` 实跑输出
> - 许可证：优先取 AAR/JAR 内随附的 `LICENSE`/`LICENCE` **原文**；无原文的按 group 归类到公开许可声明
> - **是否进 APK：解析 `app-release.apk` 的 1 个 DEX 字符串表，实测包名是否出现**
> - rootfs 包清单：解开 `alpine_rootfs.dat`（gzip tar），读 `lib/apk/db/installed` 的 `P:`/`V:`/`L:` 字段
> - ELF 资产：`assets/linux/` 下文件的大小与 md5 现场计算
>
> 条数与版本随每次发版变化，引用前请重新实测。

## 1. 许可义务摘要（先看这节）

| 许可 | 组件 | 义务等级 | 说明 |
|---|---|---|---|
| **GPL-2.0-or-later** | `proot`（PRoot Developers） | **最高** | 随 APK 分发的二进制。对外分发须提供对应源码（见 `licenses/GPL-WRITTEN-OFFER.md`） |
| **GPL-2.0-only** | Alpine rootfs 内的 GPL 包（见 §3.2） | **高** | 同属可分发的二进制集合，对应源码获取渠道同上 |
| **LGPL-2.1-or-later** | `libtalloc.so.2`（Samba talloc） | 中 | 允许动态链接分发，须附许可文本并保留可替换性（本项目为独立 `.so`，符合） |
| **MPL-2.0** | `org.mozilla:rhino` | 中 | 文件级 copyleft。未修改 Rhino 源码，保留声明即可 |
| **Apache-2.0** | androidx、Kotlin/Kotlinx、OkHttp、Shizuku API | 低 | 保留 NOTICE 与许可文本（Tolvik 自身源码亦采用 Apache-2.0 开源） |
| **MIT / BSD / Zlib / MPL+MIT** | rootfs 内 alpine-keys、musl、zlib、ca-certificates-bundle、openssl | 低 | 保留版权与许可声明 |

**结论**：Tolvik 自身源码采用 **Apache-2.0** 许可证正式开源发布（见仓库根目录 `LICENSE`）。随 APK 分发的 `proot` 等 GPL 组件及 `libtalloc.so.2`（LGPL）在对外分发时须履行对应源码提供义务，本项目已通过 [`licenses/GPL-WRITTEN-OFFER.md`](licenses/GPL-WRITTEN-OFFER.md) 提供书面源码获取承诺，并由发布工作流按当版随包二进制与 rootfs 实际版本自动生成 `Tolvik-<version>-gpl-source-offer.zip` 随 GitHub Release 一同挂载（上游源码地址同时列于第 4 节）。

## 2. Gradle 运行时依赖

`releaseRuntimeClasspath` 去重后 **130** 个 artifact、**40** 个 group。
许可分布：**Apache-2.0** = 129、**MPL-2.0** = 1。

| group | 版本 | artifact 数 | 许可 | DEX 实测命中 |
|---|---|---|---|---|
| `androidx.activity` | 1.9.3 | 3 | Apache-2.0 | 否 |
| `androidx.annotation` | 1.4.1 … 1.8.1 | 3 | Apache-2.0 | 否 |
| `androidx.arch.core` | 2.2.0 | 2 | Apache-2.0 | 否 |
| `androidx.autofill` | 1.0.0 | 1 | Apache-2.0 | 否 |
| `androidx.collection` | 1.4.4 | 3 | Apache-2.0 | 否 |
| `androidx.compose` | 2024.12.01 | 1 | Apache-2.0 | 是 |
| `androidx.compose.animation` | 1.7.6 | 4 | Apache-2.0 | 是 |
| `androidx.compose.foundation` | 1.7.6 | 4 | Apache-2.0 | 是 |
| `androidx.compose.material` | 1.7.6 | 6 | Apache-2.0 | 是 |
| `androidx.compose.material3` | 1.3.1 | 2 | Apache-2.0 | 是 |
| `androidx.compose.runtime` | 1.7.6 | 4 | Apache-2.0 | 是 |
| `androidx.compose.ui` | 1.7.6 | 14 | Apache-2.0 | 是 |
| `androidx.concurrent` | 1.1.0 | 1 | Apache-2.0 | 否 |
| `androidx.core` | 1.15.0 | 2 | Apache-2.0 | 是 |
| `androidx.customview` | 1.0.0 | 1 | Apache-2.0 | 否 |
| `androidx.datastore` | 1.1.1 | 10 | Apache-2.0 | 是 |
| `androidx.documentfile` | 1.0.1 | 1 | Apache-2.0 | 否 |
| `androidx.emoji2` | 1.3.0 | 1 | Apache-2.0 | 是 |
| `androidx.graphics` | 1.0.1 | 1 | Apache-2.0 | 是 |
| `androidx.interpolator` | 1.0.0 | 1 | Apache-2.0 | 否 |
| `androidx.lifecycle` | 2.8.7 | 20 | Apache-2.0 | 是 |
| `androidx.navigation` | 2.8.5 | 5 | Apache-2.0 | 否 |
| `androidx.profileinstaller` | 1.3.1 | 1 | Apache-2.0 | 是 |
| `androidx.room` | 2.6.1 | 3 | Apache-2.0 | 是 |
| `androidx.savedstate` | 1.2.1 | 2 | Apache-2.0 | 否 |
| `androidx.sqlite` | 2.4.0 | 2 | Apache-2.0 | 否 |
| `androidx.startup` | 1.1.1 | 1 | Apache-2.0 | 是 |
| `androidx.tracing` | 1.2.0 | 1 | Apache-2.0 | 否 |
| `androidx.versionedparcelable` | 1.1.1 | 1 | Apache-2.0 | 是 |
| `androidx.webkit` | 1.18.0 | 1 | Apache-2.0 | 否 |
| `androidx.work` | 2.8.1 | 2 | Apache-2.0 | 是 |
| `com.google.guava` | 1.0 | 1 | Apache-2.0 | 否 |
| `com.squareup.okhttp3` | 4.12.0 | 1 | Apache-2.0 | 否 |
| `com.squareup.okio` | 3.6.0 | 2 | Apache-2.0 | 否 |
| `dev.rikka.shizuku` | 13.1.5 | 4 | Apache-2.0 | 是 |
| `org.jetbrains` | 23.0.0 | 1 | Apache-2.0 | 否 |
| `org.jetbrains.kotlin` | 1.9.10 … 2.0.21 | 6 | Apache-2.0 | 否 |
| `org.jetbrains.kotlinx` | 1.7.3 … 1.9.0 | 9 | Apache-2.0 | 否 |
| `org.jspecify` | 1.0.0 | 1 | Apache-2.0 | 否 |
| `org.mozilla` | 1.7.15 | 1 | MPL-2.0 | 是 |

> DEX 实测命中 **19 / 40** 个 group。「否」不代表许可义务消失：这些多为编译期注解、R8 内联后消解的 API，或仅在测试配置中出现。

### 2.1 不进 APK 的依赖（构建/测试期）

| 组件 | 版本 | 许可 | 用途 |
|---|---|---|---|
| `org.xerial:sqlite-jdbc` | 3.41.2.2 | Apache-2.0 | 仅 `testImplementation`：JVM 上跑真实 SQLite 验证分页 SQL |
| `org.jetbrains.kotlin:kotlin-compiler-embeddable` | 2.0.21 | Apache-2.0 | 仅 `testImplementation`：编译旧 Kotlin 二进制插件验兼容性 |
| AGP / KSP / Compose 编译器 | 8.7.3 / 2.0.21-1.0.28 / 2.0.21 | Apache-2.0 | 仅构建期 |

## 3. 非 Gradle 成分：内置 Linux 环境

### 3.1 宿主侧 ELF 二进制（`app/src/main/assets/linux/`）

| 文件 | 大小(B) | md5 | 来源 | 许可 |
|---|---|---|---|---|
| `proot` | 336984 | `1a247bf3617e1ca9e5a76c8be9552495` | [proot-me/proot](https://github.com/proot-me/proot) aarch64 构建 | **GPL-2.0-or-later** |
| `libtalloc.so.2` | 67400 | `685bfc03946dd499256abafdd24db87d` | Samba talloc | **LGPL-2.1-or-later** |
| `accept4shim.so` | 70712 | `fa6768febd19cf009845870c569af28d` | **本项目自研**（`tools/build-with-shim.sh`：自写 syscall 转发，覆盖 accept/accept4/remove） | 项目自有，非第三方 |

**取证**：`strings proot` 命中 `Copyright (C) 2023 PRoot Developers, licensed under GPL v2 or later.`；`proot` 的 `NEEDED` 含 `libtalloc.so.2`，证实 talloc 为动态链接依赖（LGPL 合规前提）。`libtalloc.so.2` 与 `accept4shim.so` 内**无许可字符串**，故按上游项目定性，未凭二进制臆断。

### 3.2 Alpine rootfs（`alpine_rootfs.dat`）

| 项 | 值 |
|---|---|
| 文件大小 | 3831912 B（gzip 压缩 tar） |
| Alpine 版本 | **3.21.8**（`etc/alpine-release`） |
| 已装包数 | **15**（`lib/apk/db/installed` 的 `P:` 计数） |

| 包名 | 版本 | 许可 |
|---|---|---|
| alpine-baselayout | 3.6.8-r1 | GPL-2.0-only |
| alpine-baselayout-data | 3.6.8-r1 | GPL-2.0-only |
| alpine-keys | 2.5-r0 | MIT |
| alpine-release | 3.21.8-r0 | MIT |
| apk-tools | 2.14.6-r3 | GPL-2.0-only |
| busybox | 1.37.0-r14 | GPL-2.0-only |
| busybox-binsh | 1.37.0-r14 | GPL-2.0-only |
| ca-certificates-bundle | 20260909-r0 | MPL-2.0 AND MIT |
| libcrypto3 | 3.3.7-r1 | Apache-2.0 |
| libssl3 | 3.3.7-r1 | Apache-2.0 |
| musl | 1.2.5-r11 | MIT |
| musl-utils | 1.2.5-r11 | MIT AND BSD-2-Clause AND GPL-2.0-or-later |
| scanelf | 1.3.8-r1 | GPL-2.0-only |
| ssl_client | 1.37.0-r14 | GPL-2.0-only |
| zlib | 1.3.2-r0 | Zlib |

**取证**：直接读 apk 数据库 `P:`/`V:`/`L:` 字段，非人工整理。

## 4. 源码获取方式

| 组件 | 获取方式 |
|---|---|
| proot | https://github.com/proot-me/proot （GPL-2.0-or-later；对外分发须提供所用版本完整对应源码） |
| talloc | https://www.samba.org/ftp/talloc/ （LGPL-2.1-or-later） |
| Alpine 各包 | https://gitlab.alpinelinux.org/alpine/aports （各包 `APKBUILD` 内含源码地址） |
| Rhino | https://github.com/mozilla/rhino （MPL-2.0） |
| androidx / Kotlin / OkHttp | 各项目 GitHub 仓库；Maven 坐标见第 2 节 |

## 5. 对外分发前检查清单

- [x] 附本文件与全部许可原文（`licenses/` 目录，含 `GPL-WRITTEN-OFFER.md`）
- [x] `proot` 与 GPL 系 rootfs 包：已提供书面源码获取承诺（见 [`licenses/GPL-WRITTEN-OFFER.md`](licenses/GPL-WRITTEN-OFFER.md)），且发布工作流已自动生成并挂载当版源码归档 `Tolvik-<version>-gpl-source-offer.zip`
- [x] 保留 Rhino 的 MPL-2.0 声明（未修改 Rhino 源码，许可声明见上文）
- [x] 已通过 CI 敏感文件门禁与仓库扫描核验：发行物不含 API Key、token 与私有路径
- [x] `v1.0.0` 依赖清单已与 `gradle/libs.versions.toml`、`app/build.gradle.kts` 及 `alpine_rootfs.dat` 对齐（后续新增依赖或升级版本时请同步更新本文件）
