# Release 构建与签名（GitHub Actions 私有正式签名口径）

## 一句话

**唯一构建、单测、lint 与私有签名发版通道是 GitHub Actions**。本地 PRoot 容器不运行
`assembleDebug` / `assembleRelease` / `tools/build-with-shim.sh` / `tools/publish-apk.sh`；
Release APK 由 `.github/workflows/release.yml` 在云端用 4 个 Secrets 与私有正式证书 `CN=Tolvik`
签名产出，构建产物（APK、`Tolvik-<version>-gpl-source-offer.zip` 与 `SHA256SUMS.txt`）可从 GitHub Actions Artifact 或 Release 页面下载验收。
`targetSdk` 有意保持 28，原因是内置 PRoot Linux 依赖 ≤28 的 W^X 豁免。

---

## 1. 云端构建与单测

### 1.1 持续集成（`ci.yml`）

推送 `main`、对 `main` 的 PR 或手动 `workflow_dispatch` 触发 `.github/workflows/ci.yml`：

1. 快速门禁（零 Gradle）：`STATIC_CHECK_ALL=1 sh tools/checks/static-check.sh`、
   `sh tools/checks/i18n-audit.sh`、
   敏感文件入库检查、剔除注释后的宿主架构红线检查；
2. `sh tools/ci.sh --fast`（`JVM_ARGS='-Xmx4g -Dfile.encoding=UTF-8'`、`MAX_WORKERS='2'`、`GRADLE_ARGS='--no-daemon'`）；
3. `./gradlew :app:lintDebug --max-workers=2 --no-daemon`。

### 1.2 发版（`release.yml`）

`workflow_dispatch`（`ref=main`，可选 `run_tests=true/false`）或推送 `v*` tag 触发
`.github/workflows/release.yml`：

- `concurrency.group = release-${{ github.ref }}`、`cancel-in-progress: false`，防止并发发版；
- tag 触发时校验 `github.ref_name` == `v` + `app/build.gradle.kts` 的 `versionName`；
- 默认（或 `run_tests != false`）运行 `sh tools/ci.sh --fast` ；
- 云端 `:app:assembleRelease` 用私有正式签名；验签步骤输出 `apksigner verify --print-certs`、
  `aapt2 dump badging`、`wc -c`、`md5sum`、`sha256sum`；
- 上传 `Tolvik-<version>-release.apk` Artifact，以及 `Tolvik-<version>-mapping`（`mapping.txt` 存在时）；
- 下载 `Tolvik-<version>-release.apk` 与 `SHA256SUMS.txt` 后，可执行 `sha256sum -c SHA256SUMS.txt`、`unzip -t` 与证书指纹核对。

### 1.3 提交前门禁与推送（不装 = 门禁静默不存在）

```sh
sh tools/install-git-hooks.sh    # 写分层 .git/hooks/pre-push
git push origin main             # 推送触发 GitHub Actions CI
```

`.git/hooks/` **不被 git 跟踪**，新机器 clone 后需手动装一次；脚本幂等（`# tolvik-ci-hook` 标记）。
pre-push 必跑零 JDK 检查（敏感文件 + 宿主红线）；仅当本机有 `java` 且 `SKIP_LOCAL_GRADLE != 1`
时才追加 `sh tools/ci.sh --fast`，手机 PRoot 无 JDK 时交由 GitHub Actions CI 验收并放行。

## 2. 私有正式签名

| 项 | 值 |
|---|---|
| 证书 DN | `CN=Tolvik` |
| 证书 SHA-256 | `B4:78:BA:94:8F:8D:B4:06:48:4A:E3:18:ED:BE:2A:7F:8D:B4:70:E3:BB:AB:37:9B:B0:B8:5A:C5:8D:5F:3C:F8`（无冒号 `b478ba948f8db406484ae318edbe2a7f8db470e3bbab379bb0b85ac58d5f3cf8`） |
| 使用方式 | 仅 GitHub Actions `release.yml` 通过 Secrets 注入，不入库、不在本地构建链路使用 |
| GitHub Secrets | `TOLVIK_KEYSTORE_BASE64`、`TOLVIK_STORE_PASSWORD`、`TOLVIK_KEY_ALIAS`、`TOLVIK_KEY_PASSWORD` |
| 设备备份 | 离线安全备份（绝不入库、绝不提交到仓库） |

旧 debug keystore（`62:0B:79:59…`，`C=US, O=Android, CN=Android Debug`）与更早旧 key
（`8A:60:04:E2…`）**均已退役**，仅作历史记录，不得用于覆盖安装校验。

**为什么换私有签名**：公开 debug key 任何人都能签出同签名包；正式装机统一使用私有证书，
签名密钥仅托管于云端 Secrets，设备备份仅用于灾备恢复。

## 3. R8 与 keep 规则

`app/proguard-rules.pro` 只保留「按名字解析」的契约，其余交给 R8：

| 保留项 | 原因 |
|---|---|
| `AgentTool` / `AgentTool$DefaultImpls` / `ToolOutputPolicy` / `ToolOutputMetadata` / `ToolResult` | 第三方插件是独立 dex，按类名实现接口、调默认实现；混淆即全部插件失效 |
| `org.mozilla.javascript.**` | Rhino 大量反射与动态类查找 |
| `rikka.shizuku.**` | Binder + 反射访问系统服务 |
| Room 实体字段 / `*_Impl` / `RoomDatabase` 子类 | 列名映射与 schema 校验 |
| kotlinx.serialization 的 `Companion` / `serializer` | 序列化器按名查找 |

新增反射型依赖时，在 `proguard-rules.pro` 追加一条并写明原因；不要整段复制别家规则。
release 构建的 `mapping.txt` 由 `release.yml` 上传为 Artifact，便于排查 R8 混淆堆栈。

## 4. targetSdk 为什么还是 28

这不是遗漏，是**架构约束**：

- Android 10（API 29）起，`targetSdk ≥ 29` 的应用被禁止执行私有目录中的可执行文件（W^X）。
- 内置 Linux 环境（PRoot + Alpine rootfs）正是把 `proot` 与整套 rootfs 二进制释放到
  `filesDir/linux/` 下执行。`targetSdk` 一旦 ≥ 29，`exec` 会被系统拒绝，**整个 Linux 功能失效**。
- 同时 `/sdcard` 挂载依赖 legacy 存储模型（`WRITE_EXTERNAL_STORAGE`），targetSdk 33+ 后同样失效。

**升级路径（按顺序，缺一不可）**：
1. 把 Linux 运行方式改为「独立进程 + nativeLibraryDir 可执行」或「Shizuku/Root 通道执行」；
2. 共享存储改 SAF 或 `MANAGE_EXTERNAL_STORAGE`（后者上架受限）；
3. 处理 Android 13 通知权限、Android 14 前台服务类型（本轮已提前声明 `FOREGROUND_SERVICE_DATA_SYNC`
   与 `SystemForegroundService` 的 `dataSync` 类型，为升级铺路）；
4. 真机回归 Linux、定时任务、分享导入、备份恢复四条链路。

在上述改造完成前强行升 `targetSdk` = 用「能装新系统」换「Linux 直接不可用」，不做。

## 5. 定时任务前台服务

`ScheduledTaskWorker` 对 AI 类任务调用 `setForeground`（`FOREGROUND_SERVICE_TYPE_DATA_SYNC`）：

- 绕开 WorkManager 普通 Worker 约 10 分钟的执行上限；
- 前台服务启动被系统拒绝时**退化为普通 Worker 继续跑**，不把任务一起拖死；
- shell 任务仍走 120s 超时，不额外发常驻通知。
