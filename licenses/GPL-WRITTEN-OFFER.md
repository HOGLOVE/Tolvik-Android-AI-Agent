# GPL / LGPL 对应源码提供声明

本应用（Tolvik）随安装包分发了以下受 GNU GPL / LGPL 许可约束的独立第三方二进制组件：

1. `proot`（GPL-2.0-or-later，上游仓库：https://github.com/proot-me/proot）
2. `libtalloc.so.2`（LGPL-2.1-or-later，上游地址：https://www.samba.org/ftp/talloc/）
3. `alpine_rootfs.dat` 内置的 Alpine Linux 基础包集合（含 GPL-2.0-only / GPL-2.0-or-later / MIT / BSD / Zlib / MPL-2.0 组件；实际包清单与精确版本见 `THIRD_PARTY_NOTICES.md` 与归档内 `MANIFEST.json`，上游源码定义见 https://gitlab.alpinelinux.org/alpine/aports）

上述组件均以独立进程或独立动态库形式运行，不与 Tolvik 主程序代码静态链接。自您收到本软件二进制分发包之日起三年内，如需获取上述 GPL/LGPL 组件所用版本的完整对应源代码，可直接从该版本对应的 GitHub Release 附件下载 `Tolvik-<version>-gpl-source-offer.zip`（由发布工作流按当版随包二进制与 rootfs 实际版本自动生成，并随签名 APK 一同挂载；内含 `proot`、`talloc`、Alpine aports 对应版本的源码/APKBUILD 与补丁、所用 GPL/LGPL 包的精确版本清单与上游源码地址，以及 `MANIFEST.json` 校验信息）；也可从上述各上游项目地址获取对应源码。本声明不依赖联系邮箱，归档随发版长期公开可下载。
