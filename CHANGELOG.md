# Changelog

All notable changes to **Tolvik** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.0.0] - 2026-12-27

> Formerly known as ActMind. Renamed to Tolvik in 2026-12.

### Added
- Initial public release of **Tolvik** (`applicationId = com.tolvik.app`), an open-source Android-native AI Agent application built with Kotlin and Jetpack Compose.
- Multi-provider LLM chat, tool calling, sub-agent delegation, MCP (Model Context Protocol), JS/ZIP plugin extensibility, embedded PRoot Alpine Linux terminal, workspace file management, and on-device browser/accessibility automation.
- Local AES-GCM encrypted backup (`TOLVIK01` format), Room database (`tolvik.db`), and Android Keystore-backed API key storage.
- In-app update checker, SHA-256 verifier, and installer flow (`HOGLOVE/tolvik` GitHub Releases) with ETag 304 caching.
- Automated CI and release workflows with `CN=Tolvik` signing, GPL corresponding source archive (`Tolvik-1.0.0-gpl-source-offer.zip`), and `SHA256SUMS.txt`.
