# Tolvik

**Tolvik — Android 原生 AI Agent 应用**

> Formerly known as ActMind. Renamed to Tolvik in 2026-12.
>
> **独立项目声明 / Independence Notice**：Tolvik is an independent open-source project. It is not affiliated with, endorsed by, or connected to any other company, brand, or product with a similar name.

[![CI](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/actions/workflows/ci.yml/badge.svg)](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/HOGLOVE/Tolvik-Android-AI-Agent)](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases)
[![License](https://img.shields.io/github/license/HOGLOVE/Tolvik-Android-AI-Agent)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%2B)-3DDC84?logo=android&logoColor=white)](docs/LINUX-TARGETSDK-STRATEGY.md)

> 语言 / Language：[中文](README.md) | [English](README.en.md)

Tolvik 是一款使用 Kotlin 与 Jetpack Compose 构建的开源 Android AI Agent 应用，将多供应商大模型对话、工具调用、子代理委派、MCP（Model Context Protocol）、JS/ZIP 插件扩展、内置 PRoot Alpine Linux 终端、工作区文件管理，以及端侧浏览器 / 无障碍自动化整合到一个自托管的移动端客户端中。

> **关于开发方式（AI 全程构建声明）**
> **Tolvik 完全由 AI 制作**：本项目的架构设计、Kotlin / Compose 代码、单元测试、CI/CD 工作流与文档均由 AI 全程编写与迭代完成（人类负责提出需求、方向把控与真机验收）。欢迎社区开发者审阅代码、提交 Issue 或 PR 共同完善。

## 下载与安装

普通用户无需自行编译，可直接从 [GitHub Releases](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases) 下载最新正式版 APK：

1. 在最新 Release 页面下载 `Tolvik-<version>-release.apk`（支持 Android 8.0 / API 26 及以上设备）。
2. （可选）下载同页的 `SHA256SUMS.txt` 核对文件完整性，并可对照 [`docs/RELEASE-BUILD.md`](docs/RELEASE-BUILD.md) 中的正式签名证书 SHA-256 指纹验签。
3. 在手机上安装后，打开 **设置 → 模型供应商** 填入你自己的 API Key 即可使用。

> 提示：如需贡献实机界面截图或演示动图，欢迎放在 `docs/assets/` 并提交 PR 补充至本页。

## 核心功能

- **多供应商与 API Key 池**：支持 OpenAI 兼容、Anthropic、Gemini 及自定义插件供应商，具备自动轮换 Key、故障转移与按角色分配模型的能力。
- **Agent 与子代理执行引擎**：多轮工具执行、上下文预算与压缩、记忆检索、定时后台任务，以及受控的子代理编排。
- **可扩展插件与 MCP 架构**：支持 Model Context Protocol（MCP）服务器与沙箱化的 JavaScript / ZIP 插件。
- **内置 Linux 环境**：随包提供 Alpine Linux rootfs 与 PRoot（`targetSdk = 28` 以保持 W^X 执行兼容性；详见 [`docs/LINUX-TARGETSDK-STRATEGY.md`](docs/LINUX-TARGETSDK-STRATEGY.md)）。
- **本地优先存储与加密备份**：对话、记忆、设置与工作区均通过 Room（`version = 41`）保存在设备本地，并支持加密备份 / 导出。
- **端侧自动化与浏览器**：内置 WebView 浏览器引擎，支持站点白名单与回环代理；可选启用无障碍 / Shizuku / Root 设备控制。

## 技术栈与环境要求

- **语言 / UI**：Kotlin、Jetpack Compose（Material 3）
- **Android SDK**：`compileSdk = 35`、`minSdk = 26`、`targetSdk = 28`
- **包名（`applicationId`）**：`com.mobileagent`（为保持历史版本覆盖升级兼容而保留）
- **构建系统**：Gradle Wrapper + JDK 17
- **数据库**：AndroidX Room

> **为什么保持 `targetSdk = 28`？**
> Android 10+（API 29+）对从应用数据目录执行的二进制施加 W^X 限制。Tolvik 有意保持 `targetSdk = 28`，使内置 PRoot Linux 运行时能够正常执行用户安装的二进制文件。详见 [`docs/LINUX-TARGETSDK-STRATEGY.md`](docs/LINUX-TARGETSDK-STRATEGY.md)。

## 构建与测试

### 1. 前置条件

- JDK 17（推荐 Temurin）
- Android SDK Platform 35 与 Build Tools `35.0.0`

创建本地 `local.properties`（已被 git 忽略），指向你的 Android SDK：

```properties
sdk.dir=/path/to/Android/sdk
```

### 2. 静态检查与单元测试

```sh
# 快速静态与 i18n 检查（无需 Gradle）
STATIC_CHECK_ALL=1 sh tools/checks/static-check.sh
sh tools/checks/i18n-audit.sh

# 编译 + 完整 JVM 单元测试
./gradlew :app:testDebugUnitTest --no-daemon

# Android Lint（执行基线）
./gradlew :app:lintDebug --no-daemon
```

### 3. 构建 APK

```sh
# Debug APK
./gradlew :app:assembleDebug --no-daemon

# Release APK（未配置 keystore.properties 时产出未签名 APK；正式签名参见 keystore.properties.example）
./gradlew :app:assembleRelease --no-daemon
```

> 如在 PRoot 容器内本地编译遇到 JVM 清理 KSP 输出目录异常，可附加 `-Ptolvik.prootKspClean=true`（或设置 `TOLVIK_PROOT_KSP_CLEAN=1`）。

### 4. GitHub Actions CI 与发版

- **CI（`.github/workflows/ci.yml`）**：每次向 `main` 推送或发起 PR 时运行静态检查（含宿主架构与仓库洁净红线）、i18n 审计、全量单元测试（`tools/ci.sh --fast`）与 `:app:lintDebug`。
- **Release（`.github/workflows/release.yml`）**：手动触发，或推送与 `app/build.gradle.kts` 中 `versionName` 一致的 `v*` tag 时，构建并签名 `Tolvik-<version>-release.apk`，同时自动生成 `Tolvik-<version>-gpl-source-offer.zip`、`SHA256SUMS.txt` 与应用内更新清单 `update.json`。请在 **Settings → Secrets and variables → Actions** 配置以下 4 个仓库 Secrets：
  - `TOLVIK_KEYSTORE_BASE64`
  - `TOLVIK_STORE_PASSWORD`
  - `TOLVIK_KEY_ALIAS`
  - `TOLVIK_KEY_PASSWORD`

## 文档

- [`docs/README.md`](docs/README.md) —— 公开技术文档索引
- [`docs/RELEASE-BUILD.md`](docs/RELEASE-BUILD.md) —— 发版构建与签名流程
- [`docs/LINUX-TARGETSDK-STRATEGY.md`](docs/LINUX-TARGETSDK-STRATEGY.md) —— 内置 Linux 与 `targetSdk = 28` 策略
- [`docs/SETTINGS-TABLE.md`](docs/SETTINGS-TABLE.md) —— 设置项参考
- [`docs/security/UNTRUSTED-COMBINATION-RISK.md`](docs/security/UNTRUSTED-COMBINATION-RISK.md) —— 不可信输入威胁模型
- [`CHANGELOG.md`](CHANGELOG.md) —— 版本变更日志

## 反馈、贡献与安全

- **问题反馈与交流**：反馈 Bug 或提交功能建议请优先使用 [GitHub Issues](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/issues/new/choose)，日常交流与问答请前往 [GitHub Discussions](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/discussions)；如不便使用 GitHub，也可发送邮件至专用反馈邮箱 [`tolvik.app@outlook.com`](mailto:tolvik.app@outlook.com)。
- **参与贡献**：提交 Pull Request 前请阅读 [`CONTRIBUTING.md`](CONTRIBUTING.md) 与 [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md)。
- **安全漏洞披露**：请勿在公开 Issue 或普通邮件中披露安全漏洞，务必按 [`SECURITY.md`](SECURITY.md) 指引走私密报告通道。

## 许可与第三方声明

- Tolvik 源码采用 **Apache License 2.0** 许可（见 [`LICENSE`](LICENSE)）。
- 随包分发的第三方库与内置 Linux 二进制（包括 PRoot、talloc 等 GPL-2.0 / LGPL-2.1 组件）详见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)、[`licenses/README.md`](licenses/README.md) 与 [`licenses/GPL-WRITTEN-OFFER.md`](licenses/GPL-WRITTEN-OFFER.md)。
