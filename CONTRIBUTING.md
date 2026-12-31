# Contributing to Tolvik

> Language / 语言：[English](CONTRIBUTING.md) | [简体中文](CONTRIBUTING.zh-CN.md)

Thank you for your interest in contributing to Tolvik! Tolvik is built entirely by AI, and community code reviews, bug fixes, and pull requests are warmly welcome.

## Development Workflow

1. Fork the repository and create a feature or fix branch from `main`.
2. Make focused, well-tested changes.
3. Run the local quality gates before pushing:

```sh
STATIC_CHECK_ALL=1 sh tools/checks/static-check.sh
sh tools/checks/i18n-audit.sh
./gradlew :app:testDebugUnitTest --no-daemon
./gradlew :app:lintDebug --no-daemon
```

Optionally install the pre-push git hook:

```sh
sh tools/install-git-hooks.sh
```

## Architectural Constraints

- **Generic Host Architecture**: Tolvik is a generic AI agent host. Do not hardcode proprietary third-party service endpoints, credentials, or vendor-specific workarounds into core app code (`app/src/main/java/`); use standard provider adapters, MCP servers, or external plugins instead.
- **`targetSdk = 28`**: Maintained intentionally for embedded PRoot Linux execution compatibility. Do not bump `targetSdk` without completing the migration plan in `docs/LINUX-TARGETSDK-STRATEGY.md`.
- **No Secrets in Git**: Never commit `.jks`, `.keystore`, `keystore.properties`, `local.properties`, API keys, or personal account data.
- **Internationalization**: Keep `values/strings.xml` and `values-en/strings.xml` in sync and avoid hardcoded UI strings.

## Pull Requests

- Describe the problem, the fix, and how you verified it.
- Include JVM unit tests under `app/src/test/` for bug fixes and new behavior.
- Ensure all GitHub Actions CI checks pass.

## License

By contributing to Tolvik, you agree that your contributions will be licensed under the **Apache License 2.0** (see `LICENSE`).
