# 安全策略

> Language / 语言：[English](SECURITY.md) | [简体中文](SECURITY.zh-CN.md)

## 报告漏洞

请**不要**为安全漏洞创建公开 GitHub Issue。

请通过 **GitHub Security Advisories**（仓库 → Security → Advisories → "Report a vulnerability"）私密报告安全问题，并提供：

1. 漏洞的清晰描述，以及受影响的组件 / 文件。
2. 复现步骤或最小概念验证。
3. 潜在影响及建议的缓解方案。

## 范围与威胁模型

Tolvik 在 Android 上执行用户配置的 LLM 工具、JavaScript 插件、MCP 服务器、本地 WebView 浏览器以及内置 PRoot Linux 环境。安全敏感区域包括：

- API Key / 凭据的存储，以及在日志与备份中的脱敏
- 工作区（`InternalWorkspace`、`SafWorkspace`）与归档解压（`TarExtractor`、备份 / 插件 ZIP）中的路径穿越与符号链接边界检查
- SSRF 与回环代理隔离（`BrowserProxyController`、`LoopbackBrowserProxy`、`AndroidHostBridge`）
- 不可信输入组合风险（见 [`docs/security/UNTRUSTED-COMBINATION-RISK.md`](docs/security/UNTRUSTED-COMBINATION-RISK.md)）

## 发版签名校验

正式 Release APK 仅通过 GitHub Actions（`.github/workflows/release.yml`）构建并签名。签名密钥永不提交到仓库。
