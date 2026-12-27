# `tools/` 脚本说明

本目录包含 Tolvik 的质量门禁、合规审计脚本以及早期容器构建参考脚本。

## 日常开发与 CI 使用（主力脚本）

| 文件 | 用途 |
|---|---|
| `tools/ci.sh` | 编译 + 全量单测（含 XML 强制计数校验）+ Lint + Release 体积对比闸门（`--fast` 用于 CI 与本地快验） |
| `tools/checks/static-check.sh` | 零 Gradle 七项静态门禁（资源一致性、重复 import、DAO 实现、Room 迁移、单测缩进、宿主架构与仓库洁净红线） |
| `tools/checks/i18n-audit.sh` | 中英文字符串资源审计（撇号转义、Kotlin 格式串、缺键与英文残留中文） |
| `tools/install-git-hooks.sh` | 安装分层 `pre-push` Git 钩子（复用 `static-check.sh redline`） |
| `tools/check-imports.py` | 全仓重复 import 辅助检查器 |
| `tools/gen-notices.py` | 辅助生成与核对 `THIRD_PARTY_NOTICES.md` |
| `tools/apk-size-baseline.txt` | Release APK 体积对比基线 |

## 历史 PRoot 容器 shim 参考脚本（非主力构建通道）

正式编译、测试与签名发版均已统一迁移至 GitHub Actions（`.github/workflows/ci.yml` 与 `release.yml`）。以下文件仅作为内置 Linux `accept4shim.so` 的源码留档与历史容器构建研究参考，**外部贡献者日常构建无需使用**：

- `tools/accept4shim.c` —— 随包 `app/src/main/assets/linux/accept4shim.so` 的 C 源码（Apache-2.0）
- `tools/build-with-shim.sh`、`tools/tests/build-with-shim-selftest.sh`、`tools/README-container-shims.md` —— 早期 PRoot 容器本地构建脚本与技术笔记（默认禁用）
- `tools/wp16_elf_audit.py` —— rootfs ELF 二进制依赖审计辅助脚本
