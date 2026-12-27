## 改动摘要 / Summary

<!-- 简明说明本 PR 解决的问题、改动范围及核心思路。 -->

## 关联 Issue / Related Issues

<!-- 例如 Closes #123 -->

## 变更类型 / Type of Change

- [ ] Bug 修复 / Bug fix
- [ ] 新功能 / New feature
- [ ] 重构或性能优化 / Refactor or performance improvement
- [ ] 文档或 CI 维护 / Documentation or CI

## 验证方式 / Verification

- [ ] `STATIC_CHECK_ALL=1 sh tools/checks/static-check.sh` 通过
- [ ] `sh tools/checks/i18n-audit.sh` 通过
- [ ] `./gradlew :app:testDebugUnitTest --no-daemon` 通过
- [ ] `./gradlew :app:lintDebug --no-daemon` 无新增告警

## 仓库红线自查 / Repository Checklist

- [ ] 未提交任何密钥、keystore、个人路径、外置 `.toolpkg` 插件包或内部交接文件
- [ ] 保持通用宿主架构（`app/src/main/java` 不硬编码特定第三方插件分支）
- [ ] 保持 `targetSdk = 28`（PRoot W^X 架构约束）
- [ ] 若修改了用户可见设置或架构行为，已同步更新相关文档
