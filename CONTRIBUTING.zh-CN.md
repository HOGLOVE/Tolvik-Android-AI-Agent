# 参与 Tolvik 贡献

> Language / 语言：[English](CONTRIBUTING.md) | [简体中文](CONTRIBUTING.zh-CN.md)

欢迎参与 Tolvik 的开发与贡献！Tolvik 完全由 AI 制作，非常欢迎社区开发者与 AI 协作审查代码、提交修复与改进建议。

## 开发流程

1. Fork 本仓库，并从 `main` 创建功能或修复分支。
2. 提交聚焦、测试充分的小改动。
3. 推送前运行本地质量门禁：

```sh
STATIC_CHECK_ALL=1 sh tools/checks/static-check.sh
sh tools/checks/i18n-audit.sh
./gradlew :app:testDebugUnitTest --no-daemon
./gradlew :app:lintDebug --no-daemon
```

也可以选择安装 pre-push Git 钩子：

```sh
sh tools/install-git-hooks.sh
```

## 架构约束

- **通用宿主架构**：Tolvik 是通用的 AI Agent 宿主。不得在核心代码（`app/src/main/java/`）中硬编码特定第三方服务的私有端点、凭据或厂商专属绕行逻辑；请改用标准供应商适配器、MCP 服务器或外部插件。
- **`targetSdk = 28`**：为保持内置 PRoot Linux 的执行兼容性而有意维持。未完成 `docs/LINUX-TARGETSDK-STRATEGY.md` 中的迁移方案前，请勿提升 `targetSdk`。
- **凭据不入库**：严禁提交 `.jks`、`.keystore`、`keystore.properties`、`local.properties`、API Key 或个人账号数据。
- **国际化**：保持 `values/strings.xml` 与 `values-en/strings.xml` 同步，避免在代码中硬编码界面文案。

## Pull Request

- 说明问题、修复方式以及验证手段。
- 为 Bug 修复与新增行为在 `app/src/test/` 下补充 JVM 单元测试。
- 确保所有 GitHub Actions CI 检查通过。

## 许可

参与 Tolvik 贡献即表示同意你的贡献以 **Apache License 2.0** 许可发布（见 `LICENSE`）。
