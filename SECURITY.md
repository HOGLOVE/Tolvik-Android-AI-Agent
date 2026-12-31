# Security Policy

> Language / 语言：[English](SECURITY.md) | [简体中文](SECURITY.zh-CN.md)

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities.

Instead, report security issues privately via **GitHub Security Advisories** (Repository → Security → Advisories → "Report a vulnerability") with:

1. A clear description of the vulnerability and affected component/file.
2. Steps to reproduce or a minimal proof of concept.
3. Potential impact and any suggested mitigation.

## Scope & Threat Model

Tolvik executes user-configured LLM tools, JavaScript plugins, MCP servers, a local WebView browser, and an embedded PRoot Linux environment on Android. Security-sensitive areas include:

- API key / credential storage and redaction in logs and backups
- Path traversal / symlink boundary enforcement in Workspace (`InternalWorkspace`, `SafWorkspace`) and archive extraction (`TarExtractor`, backup/plugin ZIPs)
- SSRF / loopback proxy isolation (`BrowserProxyController`, `LoopbackBrowserProxy`, `AndroidHostBridge`)
- Untrusted input combination risks (see [`docs/security/UNTRUSTED-COMBINATION-RISK.md`](docs/security/UNTRUSTED-COMBINATION-RISK.md))

## Release Signing Verification

Official Release APKs are built and signed exclusively via GitHub Actions (`.github/workflows/release.yml`). Signing keys are never committed to the repository.
