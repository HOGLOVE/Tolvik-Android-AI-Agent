# 第三方开源许可证原文索引

本目录存放 Tolvik 所依赖或随 APK 分发的第三方开源组件对应的完整许可证原文，配合根目录 `THIRD_PARTY_NOTICES.md` 使用：

- `Apache-2.0.txt`：AndroidX、Kotlin/Kotlinx、OkHttp、Okio、Shizuku API、libcrypto3/libssl3 等
- `MPL-2.0.txt`：`org.mozilla:rhino`（未修改上游源码）、`ca-certificates-bundle`
- `GPL-2.0.txt`：`app/src/main/assets/linux/proot`（GPL-2.0-or-later）及 Alpine rootfs 中的 GPL-2.0-only 软件包
- `LGPL-2.1.txt`：`app/src/main/assets/linux/libtalloc.so.2`（Samba talloc，动态链接独立 `.so`）
- `BSD.txt`：rootfs 内含 BSD 条款组件（如 `musl-utils`）
- `GPL-WRITTEN-OFFER.md`：对外分发含 GPL/LGPL 二进制的 APK 时附带的对应源码书面提供声明；各版本对应源码归档 `Tolvik-<version>-gpl-source-offer.zip` 由 `.github/workflows/release.yml` 自动生成并随 GitHub Release 挂载
