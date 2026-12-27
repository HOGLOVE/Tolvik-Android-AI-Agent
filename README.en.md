# Tolvik

**Tolvik — Android-native AI Agent**

> Formerly known as ActMind. Renamed to Tolvik in 2026-12.
>
> **Independence Notice**: Tolvik is an independent open-source project. It is not affiliated with, endorsed by, or connected to any other company, brand, or product with a similar name.

[![CI](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/actions/workflows/ci.yml/badge.svg)](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/HOGLOVE/Tolvik-Android-AI-Agent)](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases)
[![License](https://img.shields.io/github/license/HOGLOVE/Tolvik-Android-AI-Agent)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%2B)-3DDC84?logo=android&logoColor=white)](docs/LINUX-TARGETSDK-STRATEGY.md)

> 语言 / Language：[中文](README.md) | [English](README.en.md)

Tolvik is an open-source Android AI Agent application built with Kotlin and Jetpack Compose. It brings multi-provider LLM chat, tool calling, sub-agent delegation, MCP (Model Context Protocol), JS/ZIP plugin extensibility, an embedded PRoot Alpine Linux terminal, workspace file management, and on-device browser/accessibility automation into a single self-hosted mobile client.

> **Built Entirely by AI**
> **Tolvik is built entirely by AI**: its architecture, Kotlin/Compose source code, unit tests, CI/CD workflows, and documentation are authored and iterated end-to-end by AI (with human direction, review, and on-device verification). Community audits, issues, and pull requests are warmly welcome.

## Download & Install

End users do not need to build from source—download the latest signed APK from [GitHub Releases](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases):

1. Download `Tolvik-<version>-release.apk` from the latest release (Android 8.0 / API 26 or higher).
2. *(Optional)* Verify file integrity against `SHA256SUMS.txt` and compare the signing certificate SHA-256 fingerprint documented in [`docs/RELEASE-BUILD.md`](docs/RELEASE-BUILD.md).
3. Install the APK and configure your own API key under **Settings → Model Providers**.

> Tip: Community UI screenshots or demo GIFs are welcome via PRs under `docs/assets/`.

## Key Features

- **Multi-Provider & API Key Pool**: Supports OpenAI-compatible, Anthropic, Gemini, and custom plugin providers with automatic key rotation, failover, and per-role model routing.
- **Agent & Sub-Agent Execution Engine**: Multi-round tool execution, context budgeting and compression, memory retrieval, scheduled background tasks, and gated sub-agent orchestration.
- **Extensible Plugin & MCP Architecture**: Supports Model Context Protocol (MCP) servers and sandboxed JavaScript/ZIP plugins.
- **Embedded Linux Environment**: Bundles an Alpine Linux rootfs with PRoot (`targetSdk = 28` to preserve W^X execution compatibility; see [`docs/LINUX-TARGETSDK-STRATEGY.md`](docs/LINUX-TARGETSDK-STRATEGY.md)).
- **Local-First Storage & Encrypted Backup**: Conversations, memories, settings, and workspaces are stored locally on device using Room (`version = 41`) with encrypted backup/export support.
- **On-Device Automation & Browser**: Built-in WebView browser engine with site allowlist/loopback proxy, plus optional Accessibility / Shizuku / Root device control.

## Tech Stack & Requirements

- **Language / UI**: Kotlin, Jetpack Compose (Material 3)
- **Android SDK**: `compileSdk = 35`, `minSdk = 26`, `targetSdk = 28`
- **Application ID**: `com.mobileagent` (intentionally retained for in-place upgrade compatibility)
- **Build System**: Gradle Wrapper + JDK 17
- **Database**: AndroidX Room

> **Why `targetSdk = 28`?**
> Android 10+ (API 29+) enforces W^X restrictions on binaries executed from app data directories. Tolvik intentionally keeps `targetSdk = 28` so the embedded PRoot Linux runtime can execute user-installed binaries cleanly. See [`docs/LINUX-TARGETSDK-STRATEGY.md`](docs/LINUX-TARGETSDK-STRATEGY.md) for details.

## Building & Testing

### 1. Prerequisites

- JDK 17 (Temurin recommended)
- Android SDK Platform 35 & Build Tools `35.0.0`

Create a local `local.properties` (ignored by git) pointing to your Android SDK:

```properties
sdk.dir=/path/to/Android/sdk
```

### 2. Run Static Checks & Unit Tests

```sh
# Fast static & i18n checks (no Gradle required)
STATIC_CHECK_ALL=1 sh tools/checks/static-check.sh
sh tools/checks/i18n-audit.sh

# Compile + full JVM unit test suite
./gradlew :app:testDebugUnitTest --no-daemon

# Android Lint (baseline enforced)
./gradlew :app:lintDebug --no-daemon
```

### 3. Build APKs

```sh
# Debug APK
./gradlew :app:assembleDebug --no-daemon

# Release APK (produces an unsigned APK if keystore.properties is not configured; see keystore.properties.example)
./gradlew :app:assembleRelease --no-daemon
```

> If you build inside a PRoot container where JVM directory deletion fails on KSP outputs, pass `-Ptolvik.prootKspClean=true` (or set `TOLVIK_PROOT_KSP_CLEAN=1`).

### 4. GitHub Actions CI & Release

- **CI (`.github/workflows/ci.yml`)**: Runs static checks (including host-architecture and repo-cleanliness redlines), i18n audit, full unit tests (`tools/ci.sh --fast`), and `:app:lintDebug` on every push/PR to `main`.
- **Release (`.github/workflows/release.yml`)**: Builds and signs `Tolvik-<version>-release.apk` alongside `Tolvik-<version>-gpl-source-offer.zip`, `SHA256SUMS.txt` and the in-app update manifest `update.json` when triggered manually or by pushing a `v*` tag matching `versionName` in `app/build.gradle.kts`. Configure these 4 repository secrets under **Settings → Secrets and variables → Actions**:
  - `TOLVIK_KEYSTORE_BASE64`
  - `TOLVIK_STORE_PASSWORD`
  - `TOLVIK_KEY_ALIAS`
  - `TOLVIK_KEY_PASSWORD`

## Documentation

- [`docs/README.md`](docs/README.md) — Public documentation index
- [`docs/RELEASE-BUILD.md`](docs/RELEASE-BUILD.md) — Release build & signing workflow
- [`docs/LINUX-TARGETSDK-STRATEGY.md`](docs/LINUX-TARGETSDK-STRATEGY.md) — Embedded Linux & `targetSdk = 28` strategy
- [`docs/SETTINGS-TABLE.md`](docs/SETTINGS-TABLE.md) — Settings reference
- [`docs/security/UNTRUSTED-COMBINATION-RISK.md`](docs/security/UNTRUSTED-COMBINATION-RISK.md) — Untrusted input threat model
- [`CHANGELOG.md`](CHANGELOG.md) — Release changelog

## Feedback, Contributing & Security

- **Feedback & Discussions**: Please report bugs or feature requests via [GitHub Issues](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/issues/new/choose) or join [GitHub Discussions](https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/discussions). If you prefer not to use GitHub, you can email [`tolvik.app@outlook.com`](mailto:tolvik.app@outlook.com).
- **Contributing**: Please read [`CONTRIBUTING.en.md`](CONTRIBUTING.en.md) and [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md) before opening a pull request.
- **Security**: Please do not disclose security vulnerabilities in public issues or regular email; report them privately via [`SECURITY.en.md`](SECURITY.en.md).

## License & Third-Party Notices

- Tolvik source code is licensed under the **Apache License 2.0** (see [`LICENSE`](LICENSE)).
- Bundled third-party libraries and embedded Linux binaries (including GPL-2.0 / LGPL-2.1 components such as PRoot and talloc) are documented in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md), [`licenses/README.md`](licenses/README.md), and [`licenses/GPL-WRITTEN-OFFER.md`](licenses/GPL-WRITTEN-OFFER.md).
