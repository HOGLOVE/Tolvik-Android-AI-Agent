# Changelog

All notable changes to **Tolvik** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed
- Container credentials (the GitHub PAT used by `git push` inside the PRoot environment) are now passed through `ProcessBuilder.environment()` instead of `env -i KEY=value` command-line arguments, so the token is no longer visible to `ps` on the host; the container still receives a clean environment because the inherited host environment is cleared first.
- The PAT creation link in settings now pre-fills the `repo,workflow` scopes instead of `read:user`, matching what container-side git needs.

### Fixed
- Release workflow now publishes the in-app update manifest `update.json` (versionCode / apkSize / sha256 / downloadUrls) as a GitHub Release asset and uploads it with the other release artifacts, so in-app updates get a checksummed manifest instead of only the unchecksummed Releases-API fallback.

## [1.0.1] - 2026-12-27

### Added
- Adaptive launcher icon (`ic_launcher_background` / `ic_launcher_foreground` / `ic_launcher_monochrome`) plus per-density round-icon PNGs; `android:roundIcon` now points at `@mipmap/ic_launcher_round`.
- Regression tests covering the plugin-provider lifecycle (`PluginProviderDeleteRegressionTest`).

### Changed
- Deleting a plugin now also removes its `plugin:<id>` provider entry, and switches away to an available slot when that provider was active.
- A plugin provider whose plugin is uninstalled or unavailable can now be deleted from the provider list, the provider detail screen and `settings(delete_provider)`; switching to it, or undoing a switch back to it, is refused, and its API key pool is dropped together with the entry.
- Trusting a plugin now distinguishes "plugin files missing (e.g. after restoring a backup)" from a failed integrity write, with its own message.
- Compose state holders for ints/floats switched to `mutableIntStateOf` / `mutableFloatStateOf` to avoid per-frame boxing.

### Fixed
- WebView renderer crashes no longer take down the host activity (`onRenderProcessGone` now destroys the dead view safely).
- Proxy teardown only calls `clearProxyOverride` when `WebViewFeature.PROXY_OVERRIDE` is actually supported.
- Number formatting pinned to `Locale.ROOT` for video-image size errors and chat duration labels, so decimal separators no longer follow the device locale.
- `Continuation.resume` updated to the current three-argument signature.
- Chat role row uses `Icons.AutoMirrored.Filled.Chat`.

## [1.0.0] - 2026-12-27

> Formerly known as ActMind. Renamed to Tolvik in 2026-12.

### Added
- Initial public release of **Tolvik** (`applicationId = com.tolvik.app`), an open-source Android-native AI Agent application built with Kotlin and Jetpack Compose.
- Multi-provider LLM chat, tool calling, sub-agent delegation, MCP (Model Context Protocol), JS/ZIP plugin extensibility, embedded PRoot Alpine Linux terminal, workspace file management, and on-device browser/accessibility automation.
- Local AES-GCM encrypted backup (`TOLVIK01` format), Room database (`tolvik.db`), and Android Keystore-backed API key storage.
- In-app update checker, SHA-256 verifier, and installer flow (`HOGLOVE/tolvik` GitHub Releases) with ETag 304 caching.
- Automated CI and release workflows with `CN=Tolvik` signing, GPL corresponding source archive (`Tolvik-1.0.0-gpl-source-offer.zip`), and `SHA256SUMS.txt`.
