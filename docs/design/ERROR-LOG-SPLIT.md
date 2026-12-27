# 错误日志拆分 —— 现状研究与修改方案（待拍板，未施工）

> 说明：本文为设计期调研与取舍记录，文中调用点统计为设计期快照，不代表最新代码行数。

## 1. 现状（实测）

### 1.1 唯一的落盘文件

`util/AppLog.kt`（188 行）把**所有模块、所有级别**写进同一个 `filesDir/logs/app.log`：

| 项 | 实测值 | 位置 |
|---|---|---|
| 目录 | `filesDir/logs/` | `AppLog.kt:49` |
| 文件名 | `app.log` | `AppLog.kt:50` |
| 单文件上限 | `MAX_BYTES = 256 * 1024` | `AppLog.kt:32` |
| 超限裁剪 | 只保留尾部 `KEEP_BYTES = 128 * 1024` | `AppLog.kt:33, 139-160` |
| 行格式 | `MM-dd HH:mm:ss [LEVEL] tag: message` | `AppLog.kt:121, 162` |
| 级别 | 只有 `ERROR` / `INFO` | `AppLog.kt:55, 62` |
| 写线程 | 单线程 `applog-writer` FIFO；崩溃走 `errorBlocking` 同步直写 | `AppLog.kt:41, 81` |
| 读 | `read(maxBytes)` 读全文件 `takeLast` | `AppLog.kt:84-90` |
| 清 | `clear()` 清空**这一个文件** | `AppLog.kt:92-98` |
| 脱敏 | `redact()` 7 条正则，写线程上求值 | `AppLog.kt:181-188` |

### 1.2 调用面：166 处 / 40 个 tag / 35 个文件

> 注：下列调用点统计为设计期快照，后续收编 `android.util.Log` 后已增长，仅作结构参考。

```
find app/src/main -name '*.kt' | xargs grep -hoE 'AppLog\.(error|info|errorBlocking)\(' | ...
  error 79 · info 86 · errorBlocking 1  = 166
distinct tag = 40
grep -l 'AppLog\.' | wc -l = 35
```

高频 tag 前几名：`PluginAuth` 28、`chat-title` 25、`agent` 15、`chat` 10、`js` 9、`JsPlugin` 8、`ExtensionRepository` 5。

**tag 命名不统一**（同一块业务多个写法、大小写混用）：
- `js`（JsRuntime）与 `JsPlugin`（AndroidHostBridge）
- `plugin` / `PluginProvider` / `PluginAuth` / `ExtensionRepository`
- `key_pool`（SettingsViewModel）与 `api-key-pool`（ServiceLocator）
- 大写开头：`JsPlugin`、`PluginAuth`、`ChatViewModel`、`SettingsViewModel`、`BrowserEngine`、`BrowserProxy`；小写：`agent`、`chat`、`http`……

### 1.3 另一个通道：19 处 `android.util.Log` 不落盘

7 个文件 19 处只进 logcat，用户在「错误日志」页看不到：

| 文件 | 处数 |
|---|---|
| `browser/BrowserEngine.kt` | 8 |
| `data/prefs/SettingsStore.kt` | 4 |
| `ui/nav/SafeNavigation.kt` | 2 |
| `data/linux/LinuxEnvironment.kt` | 2 |
| `device/ShellDeviceController.kt` | 1 |
| `device/ForegroundPackageReader.kt` | 1 |
| `agent/plugin/js/AndroidHostBridge.kt` | 1 |

其中 `SettingsStore.kt:418/423/484/523` 是「API Key 解密失败 / provider_configs 解码失败」这类**真错误**，恰恰应该进错误日志。

### 1.4 量级最大的来源：`trace`

`net/RequestTrace.kt:263` 每次 `publish` 都 `AppLog.info("trace", record.render())`：

- 一次模型请求 `publish` 3~5 条（`recordBuilt` → `recordCompleted`/`recordFailed` → `recordSettled`，或 `recordBudgetBlocked`）
- 单条 `render()` 拼接 42 个字段（`RequestTrace.kt:101-147`）
- 一个 20 轮的对话 ≈ 60~100 条 trace × 每条数百字符 ≈ 几十 KB

也就是说，**几十次对话就能把 256KB 的环形窗口冲一遍**，把真正的 `error`（插件加载失败、工具异常）挤出去。`RequestTrace` 自己还有一个 64 条的环形缓冲 `recentTraces()`（`RequestTrace.kt:155, 252`），但全仓**没有任何调用方**——唯一出口就是 `AppLog.info("trace", …)`。

### 1.5 UI 与清理

- `ui/settings/screens/LogScreen.kt`（110 行）：只吃一个 `content: String`，`content.lines().forEach { Text(...) }` 逐行组合（`LogScreen.kt:97`），无级别/模块/日期筛选，无文件列表。
- 入口：设置 → 关于 → 错误日志（`AboutScreen.kt:125`）→ 路由 `logs`（`AccountRoutes.kt:121`）。
- 「清空」是 `IconButton(onClick = onClear)` 直接调 `vm.clearLog()`（`LogScreen.kt:60-62`），**没有确认弹窗**。
- `SettingsViewModel.refreshLog()` / `clearLog()` 走 `AppLog.read()` / `AppLog.clear()`（`SettingsViewModel.kt:1355-1360, 1436-1440`）。
- `CacheCleaner.LOGS_SUBDIR = "logs"` 被放进 `cacheRoots`（`StorageUsage.kt:81`）→ 用户点「清理缓存」会**整目录删掉日志**（`CacheCleaner.clear` 删直接子项，递归删除）。
- 备份不包含 logs（`BackupManager` 只导设置 + Room 表）。

### 1.6 崩溃路径

`MobileAgentApp.kt:56-71`：`AppLog.errorBlocking("crash", …)` + 往 3 个目录各写一份 `crash.txt`（`File(dir, crashLogFileName(...)).writeText(text)`，**覆盖写**）。同一目录只留最后一次崩溃；上一次崩溃现场没了。

### 1.7 已有测试

`AppLogRedactTest` 3 例、`CacheCleanerTest` 10 例、`CrashLogFileNameTest` 2 例。**没有**任何针对 AppLog 落盘/裁剪/轮转的测试（`AppLog` 是 object + 依赖 `Context.filesDir`，JVM 单测无从注入）。

## 2. 问题清单（「所有错误日志弄在一起」到底坏在哪）

1. **容量单点**：全部模块共享一个 256KB 环形窗口。`trace` 一类噪声即可把窗口冲满，真 error 被挤掉 → 用户报障时日志里已经没有出错那一刻。
2. **级别混装**：86 条 info（含 trace / budget / chat-title 等流程日志）与 79 条 error 同文件。页面叫「错误日志」，打开却要肉眼筛。
3. **模块不可分流**：40 个 tag 无层级、命名不统一，无法按「插件 / 网络 / 对话 / 记忆」定位。
4. **无时间维度**：行时间戳 `MM-dd HH:mm:ss` 没有年份；无按天切分；超限直接丢，无历史可查。
5. **崩溃只有最后一份**：`crash.txt` 覆盖写；上一次崩溃现场不可恢复。
6. **两套日志通道**：19 处 `android.util.Log` 不进文件，用户在设置页看不到。
7. **读/清/展示粗糙**：`read()` 用 `takeLast(字符)` 会截在半行；`clear()` 只清一个文件；清空无确认；`LogScreen` 逐行 `Text` 全量组合。

## 3. 设计目标与约束

- **不改 Room schema、不加 Gradle 依赖**（`minSdk 26`，`java.time` / `java.util.zip` 可用）。
- **原有 166 处调用点中 165 处不改**：`AppLog.error/info/errorBlocking/read/clear/init` 签名保持；唯一改动的是 `RequestTrace` 那处 `AppLog.info("trace", …)` 改走 `AppLog.trace`。
- **调用线程不碰磁盘**：沿用现有单线程 FIFO 写线程 + `errorBlocking` 同步直写。
- **脱敏不绕路**：所有落盘路径统一走 `redact()`。
- **总量有上限**：不是单文件封顶，而是整个 `logs/` 目录有预算。
- **向后兼容**：升级后旧 `app.log` 不丢；`CacheCleaner` 不再管 `logs/`（已移出 `cacheRoots`，见 §8 第 4 条）。
- **可单测**：路径/命名/轮转/清理判定抽成纯函数或可注入根目录的类（参考 `CacheCleaner` 的做法）。

## 4. 方案

### 4.1 目录与命名：`logs/<级别>/<模块>-<日期>.log`

```
filesDir/logs/
├── error/                       # 只有 ERROR（含崩溃）
│   ├── agent-2026-12-15.log
│   ├── chat-2026-12-15.log
│   ├── net-2026-12-15.log
│   ├── plugin-2026-12-15.log
│   ├── memory-2026-12-15.log
│   ├── data-2026-12-15.log
│   ├── ui-2026-12-15.log
│   └── system-2026-12-15.log   # crash 与未映射 tag 兜底
├── info/
│   └── （同上 8 个）
└── trace/
    └── trace-2026-12-15.log     # RequestTrace 请求快照，单独一类
```

- **第一层 = 级别**（`error` / `info` / `trace`）：直接对应「错误日志页默认看什么」。
- **第二层 = 模块**：文件名 `<模块>-<yyyy-MM-dd>.log`，日期用本地时区 `LocalDate.now()`。
- **跨天不 rename**：日期变了自然换文件名，崩溃路径（同步直写）也能直接算出路径，不需要在崩溃现场做文件搬移。
- **行格式不变**：`MM-dd HH:mm:ss [LEVEL] tag: message`（模块已由路径表达，行内不再重复，省体积）。
- 备选（不推荐）：`error/<module>.log` 活跃文件 + 跨天 rename 到 `archive/`。活跃文件数固定（17 个），但崩溃直写与 rename 冲突、实现更绕。

### 4.2 模块映射表（40 个 tag → 8 个模块 + trace）

| 模块 | tag（实测全量） | 个数 |
|---|---|---|
| `agent` | agent, tools, tool, tool-output, budget, compress, context, planner, request, team-budget, cache, persona, web, image, translate, ocr | 16 |
| `chat` | chat, chat-title, ChatViewModel | 3 |
| `net` | http, model-capabilities, api-key-pool, key_pool | 4 |
| `plugin` | plugin, PluginProvider, PluginAuth, JsPlugin, js, ExtensionRepository, BrowserEngine, BrowserProxy | 8 |
| `memory` | memory, memory-embed | 2 |
| `data` | data, stats, backup, task | 4 |
| `ui` | SettingsViewModel | 1 |
| `system` | crash（+ 任何未列出的 tag） | 1 |
| `trace` | trace（独立级别，不是模块） | 1 |

映射集中在一处纯函数 `LogModule.of(tag: String): LogModule`（`when` + `else -> SYSTEM`），**不改调用点**；单测断言「现存 40 个 tag 全部有归属、没有落到 SYSTEM 的漏网」。

### 4.3 级别

| 级别 | 来源 | 说明 |
|---|---|---|
| `ERROR` | `AppLog.error`、`AppLog.errorBlocking` | 失败、异常、崩溃 |
| `INFO` | `AppLog.info` | 流程/状态，默认保留期短 |
| `TRACE` | 新增 `AppLog.trace(tag, message)`；`RequestTrace.publish` 那 1 处从 `info` 改过来 | 请求诊断快照，量大、保留最短 |

`trace` 单列的理由：它是最大噪声源（1.4），且 `RequestTrace` 已有 64 条环形缓冲却没人读。改造后 `trace/` 保留 1 天即可，不再挤占 error 的窗口。

### 4.4 写入路径

```
调用点 → AppLog.error/info/trace
       → 写线程（单线程 FIFO，不变）
       → redact()（不变）
       → LogPaths.file(level, module, today)  ← 纯函数
       → appendText + trimToCap（单文件 256KB → 保留尾部 128KB，不变）
```

- `errorBlocking` 同步直写 `error/system-<date>.log`（`crash` 映射到 system），跳过 `trimToCap`（保持现有注释里的理由：进程马上没了）。
- 单文件上限沿用 256KB/128KB；**新增整个目录的总预算**（4.4）。
- 跨天判定：写线程持有 `lastDate`，每次写比较 `LocalDate.now()` 字符串，变了就换文件（无需 rename，无需扫描）。
- 队列仍是无界 `LinkedBlockingQueue`；trace 移出 info 后量级可控，不另加丢弃策略。

写入封装改造示例（统一入口：调用点不变，模块由 `tag` 推导，日期在写线程内取同一份）：

```kotlin
// util/LogPaths.kt —— 纯 Kotlin，无 Android 依赖，可单测
enum class LogLevel(val dir: String) { ERROR("error"), INFO("info"), TRACE("trace") }
enum class LogModule(val dir: String) {
    AGENT("agent"), CHAT("chat"), NET("net"), PLUGIN("plugin"),
    MEMORY("memory"), DATA("data"), UI("ui"), SYSTEM("system"),
    TRACE("trace");                                   // 只用于 LogLevel.TRACE → logs/trace/trace-<date>.log
    companion object {
        fun of(tag: String): LogModule = when (tag.lowercase()) {
            "trace" -> TRACE
            "agent", "tools", "tool", "tool-output", "budget", "compress",
            "context", "planner", "request", "team-budget", "cache", "persona",
            "web", "image", "translate", "ocr" -> AGENT
            // …40 个 tag 全表见 §4.2；未知 tag → SYSTEM
            else -> SYSTEM
        }
    }
}
object LogPaths {
    fun file(root: File, level: LogLevel, module: LogModule, date: LocalDate): File {
        val dir = File(root, level.dir).apply { mkdirs() }
        return File(dir, "${module.dir}-$date.log")   // logs/<级别>/<模块>-<日期>.log
    }
}

// util/AppLog.kt —— 门面签名保持（原有 166 处中 165 处零改动，仅 RequestTrace 改走 AppLog.trace）
fun error(tag: String, body: () -> String, t: Throwable? = null) =
    enqueue(LogLevel.ERROR, tag, body, t)
fun info(tag: String, body: () -> String) = enqueue(LogLevel.INFO, tag, body, null)
fun trace(tag: String, body: () -> String) = enqueue(LogLevel.TRACE, tag, body, null)

private fun enqueue(level: LogLevel, tag: String, body: () -> String, t: Throwable?) {
    executor.execute {                      // 仍在单线程 applog-writer 里求值/脱敏/落盘
        val date = LocalDate.now()          // 同一份日期给时间戳与文件名，跨天不错位
        val line = format(level, tag, body, t, date)   // 现有 format + redact() 不动
        val f = LogPaths.file(root, level, LogModule.of(tag), date)
        appendText(f, line); trimToCap(f)
    }
}
```

### 4.5 轮转、归档、清理

| 项 | 建议值 | 说明 |
|---|---|---|
| 切分 | 按天（文件名带日期） | 跨天自然切新文件 |
| 保留期 ERROR | 7 天 | 出错现场要能回看几天 |
| 保留期 INFO | 2 天 | 流程日志看当天为主 |
| 保留期 TRACE | 1 天 | 只保当天 |
| 归档 | 原地保留（不搬目录） | 日期文件名本身即归档 |
| 压缩 | 超过 24h 的 `.log` 在启动维护时 gzip 为 `.log.gz`（可选，默认关） | `GZIPOutputStream`；开启后读文件要 `GZIPInputStream` 分流 |
| 总预算 | `logs/` 合计 4 MB 硬上限 | 超了从**最旧**文件删起，直到达标 |
| 触发时机 | `MobileAgentApp.onCreate` 的 `maintenance` 协程里调 `AppLog.prune()`（与 `TokenStatsRetention.prune` 同款做法，失败只记日志） | 不阻塞启动 |

`prune()` 的逻辑（纯函数，可测）：
1. 扫 `error/` `info/` `trace/` 下所有 `*.log` / `*.log.gz`，从文件名解析 `(level, module, date)`。
2. 删 `date < today - 保留期(level)` 的文件。
3. 若剩余总量 > 4MB，按日期从旧到新删，直到 ≤ 4MB。
4. 任何一步 `runCatching`，失败不影响启动。

### 4.6 读取与 UI

**AppLog 侧**（新增，旧 `read()` 保留）：

```kotlin
data class LogFileMeta(val level: LogLevel, val module: LogModule, val date: String,
                       val file: File, val sizeBytes: Long)

fun files(level: LogLevel? = null, module: LogModule? = null, days: Int = 7): List<LogFileMeta>
fun readFile(meta: LogFileMeta, maxChars: Int = 128 * 1024): String
fun read(maxBytes: Int = KEEP_BYTES): String   // 兼容：今天所有 ERROR + 今天 INFO 尾部，按行截断
fun clear()                                     // 清 error/ info/ trace/ 下全部文件（不再只清一个）
```

- `read()` 的 `takeLast(字符)` 改为**按行截断**（从尾部找第一个 `\n`），修掉「截在半行/半个代理对」的问题。
- `clear()` 从「清一个文件」改为「清三个目录下的全部文件」，语义与按钮「清空」一致。

**LogScreen 侧**：
- 顶部加两级筛选：级别（`错误` / `全部`，默认 `错误`）、模块（`全部` / 8 个模块）。
- 列表改为**逐条卡片**：一条日志一张 `LogEntryCard`，自带「复制」「删除」；详见 §10（第 2 轮补充，取代早期「文件 → 内容」列表）。
- 把 `Column(verticalScroll)` 里的逐行 `Text` 换成 `LazyColumn`（去掉外层 `verticalScroll`，避免嵌套滚动冲突），解决上千行全量组合。
- 「清空」加确认弹窗（`AlertDialog`），避免误触。
- 文案新增键要中英同步（`values/strings.xml` + `values-en/strings.xml`，现有 `logs_*` 在 `strings.xml:301-304`、`strings_diag.xml:4`）。
- 「分享」改为分享当前筛选出的内容（或按文件分享），不再只分享 128KB 单串。

### 4.7 崩溃日志

- `AppLog.errorBlocking("crash", …)` 落到 `error/system-<date>.log`（与 `error()` 同一套路径）。
- 三处 `crash.txt` 的**覆盖写**改为：保留 `crash.txt` 写最新（兼容既有 `crash.txt` 排查习惯），同时另存一份带时间戳的 `crash-<yyyy-MM-dd-HH-mm-ss>.txt`，只保留最近 5 份；清理放在下次启动的 `maintenance` 里做（崩溃现场不做多余 IO）。
- `crashLogFileName()` 及其 2 例单测保持不变（共享存储 `crash-mobileagent.txt` / 内部 `crash.txt` 的约定不动）。

### 4.8 迁移（升级不丢旧日志）

`AppLog.init(context)` 首次执行时：
- 若 `logs/app.log` 存在 → 移到 `logs/error/system-legacy-<yyyy-MM-dd>.log`（不删、不改内容）。
- 若 `logs/app.log` 不存在 → 无事发生。
- 之后 `app.log` 不再写入。

### 4.9 向后兼容

- 原有 166 处调用点中 165 处零改动（`error/info` 签名不变；仅 `RequestTrace` 改走 `AppLog.trace`）。
- `AppLogRedactTest` 3 例不动（`redact` 逻辑不动）。
- `CacheCleaner` 已把 `logs/` 从 `cacheRoots` 移出：`filesDir/logs` 由日志页「清空」与 `LogPaths.prune` 管，不再随「清理缓存」被整目录删掉（已落地）。
- `SettingsViewModel.refreshLog/clearLog` 签名不变，内部换成新读取 API。

## 5. 改动清单（按施工顺序）

| 步骤 | 文件 | 内容 |
|---|---|---|
| S1 纯逻辑 | 新 `util/LogPaths.kt`（或并入 AppLog.kt） | `LogLevel` / `LogModule` / `LogModule.of(tag)` / 路径与文件名生成 / 日期解析 / 保留期判定；全纯函数 |
| S2 存储 | `util/AppLog.kt` | 改为按 `(level, module, date)` 定位文件；`read/clear` 适配；新增 `trace` / `files` / `readFile`；旧 `app.log` 迁移；`prune()` |
| S3 崩溃 | `MobileAgentApp.kt` | `crash.txt` 加时间戳历史（最近 5 份）+ 启动清理 |
| S4 接线 | `net/RequestTrace.kt:263` | `AppLog.info("trace", …)` → `AppLog.trace("trace", …)` |
| S5 清理 | `MobileAgentApp.kt`（maintenance） | 启动调 `AppLog.prune()` |
| S6 UI | `LogScreen.kt` / `LogEntryCard.kt` / `SettingsViewModel.kt` / `AccountRoutes.kt` / strings 中英 | 级别+模块筛选、逐条卡片 `LogEntryCard`（复制/删除，见 §10）、`LazyColumn`、清空确认、视觉规格按 §11 |
| S7 测试 | 新 `LogPathsTest` / `LogRotationTest` / `LogMigrationTest` | 路径命名、40 tag 映射全覆盖、按天切分、保留期、总预算、迁移 |
| S8 可选 | 7 个文件 19 处 `android.util.Log` | 收编到 `AppLog.error/info`（`SettingsStore` 那 4 处真错误尤其值得） |

**S1+S2 是核心**，做完即可解决「混在一起」；S3~S8 是配套。S8 可单独砍掉。

## 6. 测试计划

- `LogPathsTest`：`moduleOf` 覆盖 40 个现存 tag；未知 tag → `system`；文件名/目录格式；日期解析往返。
- `LogRotationTest`（临时目录，注入 `File` 根）：跨天切文件；单文件 256KB 裁剪保留尾部；`prune` 按保留期删；总预算 4MB 兜底删最旧。
- `LogMigrationTest`：旧 `app.log` 存在时被移到 `error/system-legacy-<date>.log`，内容不变。
- `AppLogRedactTest`：不动（3 例）。
- `CacheCleanerTest`：已改名/补 `logsDirIsNotPartOfCacheRoots`、`clearDoesNotTouchLogsDir`（10 例仍全绿）。
- 构建：`assembleDebug` + `testDebugUnitTest`（参考 `build.status` 现为 3466 例）。

## 7. 风险与取舍

| 风险 | 说明 | 处置 |
|---|---|---|
| 文件数变多 | 8 模块 × 2 级别 × 7 天 ≈ 112 个文件 | 每个都很小；`totalBytes` 递归统计无压力；`LazyColumn` 按文件分组展示 |
| 总预算误删 | 4MB 上限可能删掉刚过 7 天的 error | 删最旧优先；保留期与预算取「先到期删，再预算兜底」 |
| gzip 复杂度 | 读 `.gz` 要分流解压 | 默认关；开的话 `readFile` 按后缀分流 |
| 跨天边界 | 23:59:59 写一条、00:00:00 写一条 | 按 `LocalDate.now()` 字符串比较，无竞态（单写线程） |
| 崩溃现场 | `errorBlocking` 不走写线程，可能读到未 rotate 的路径 | 文件名带日期 → 直接算，不依赖任何状态 |
| `clear` 语义变化 | 以前只清一个文件，现在清全部 | 与按钮文案「清空」一致；加确认弹窗 |
| 日志与「清理缓存」重叠 | `CacheCleaner` 曾会把 logs 整目录删 | 已拍板 (b)：`logs/` 移出 `cacheRoots`，由日志页「清空」与 `LogPaths.prune` 管（已落地，见 §8） |

## 8. 已拍板（1.23.113 / 1.23.114 结论）

> 原文是施工前的待确认项，现按实际决定回填；1.23.113 实施前 3 项，1.23.114 收尾后 3 项。

1. **模块粒度**：采用 8 个模块（agent / chat / net / plugin / memory / data / ui / system）+ `trace` 单列。
2. **保留期与预算**：ERROR 7 天 / INFO 2 天 / TRACE 1 天、总预算 4MB（已实现于 `LogPaths`）。
3. **gzip 归档**：**默认关**（`AppLog.gzipArchiveEnabled = false`）。开启后启动维护把超过 24h 的 `.log` 压成 `.log.gz`；读侧按后缀自动解压；`.gz` 文件不支持单条删除（返回 false）。
4. **「清理缓存」是否继续删日志**：选 **(b)**——`CacheCleaner` 不再把 `logs/` 放进 `cacheRoots`，`filesDir/logs` 只由日志页「清空」与 `LogPaths.prune` 管（已落地）。
5. **`android.util.Log` 19 处**（S8）：**已收编**——`BrowserEngine` 8、`SettingsStore` 4、`SafeNavigation` 2、`LinuxEnvironment` 2、`ShellDeviceController` 1、`ForegroundPackageReader` 1、`AndroidHostBridge` 1，另删 7 个孤儿 `import android.util.Log`（1.23.114）。
6. **`clear()` 是否连历史一起清**：是，清三个目录下全部文件（含 legacy）。

## 9. 一句话结论

把「一个 `app.log` 装下所有」拆成 **`logs/<级别>/<模块>-<日期>.log`** 两层：`ERROR` 与 `INFO` 分目录、`trace` 单列、8 个模块分流、按天切分、保留期 + 总预算清理；调用点零改动，`AppLog` 门面与 `redact()` 不动，旧 `app.log` 迁移到 `error/system-legacy-<date>.log`。

---

## 10. 第 2 轮补充：每条报错一张卡片（单条复制 / 单条删除），保留总清空

> 需求：每条报错独立成卡；卡片上带「复制」「删除」；顶栏的总清空（总删除）保留不删。

### 10.1 现状与差距

`LogScreen.kt:80-105` 现在把整份 `content: String` 塞进**一张** Surface 卡片里逐行 `Text`（`content.lines()` 在 97 行），没有条目概念：

- 没有「一条日志」这个模型，无法定位/删除单条；
- 顶栏 `onCopy` 复制整串、`onShare` 分享整串；
- `onClear` 直接调 `vm.clearLog()`（`SettingsViewModel.kt:1436`），**无确认弹窗**；
- `SettingsViewModel.kt:302` 只有 `logContent: StateFlow<String>`。

### 10.2 数据模型：`LogEntry`（新，纯解析产物）

```kotlin
data class LogEntry(
    val id: String,        // "<文件名>#<startByte>"，删除或刷新后失效重建
    val level: String,     // ERROR / INFO / TRACE（来自行首 [LEVEL]）
    val module: String,    // 由文件名或 tag 映射得到（v1 的 8 模块）
    val date: String,      // "2026-12-16"（来自文件名，补全年份）
    val time: String,      // "12-16 12:00:00"（来自行首时间戳）
    val tag: String,
    val message: String,   // 首行正文 + 后续堆栈全文（原样，不截）
    val file: File,
    val start: Long,       // 条目在文件中的起始字节偏移（含）
    val end: Long          // 结束字节偏移（不含，含结尾 \n）
)
```

解析规则（`LogParser.parse(bytes: ByteArray, file: File): List<LogEntry>`，纯函数）：

1. 按 `\n` 切字节行，记录每行起止偏移；
2. 行首匹配 `^\d{2}-\d{2} \d{2}:\d{2}:\d{2} \[(ERROR|INFO|TRACE)\] (\S+): ` → **开一条新条目**；
3. 不匹配的行 → 作为上一条的堆栈续行，并进 `message`；
4. 文件开头的孤立续行（256KB 裁剪后的残段）→ 独立一条 `level=UNKNOWN`、`time=""`、`tag="?"` 的卡片（可看可删，不按时间排序）；
5. `id = "${file.name}#$start"`；`limit` 默认 300（新→旧）。

「一条报错」= 一次 `AppLog.error(tag, msg, throwable)` 写出的块（首行 + 堆栈），不是「一行」。

### 10.3 单条删除的实现（核心难点）

日志是 append-only 文本、没有主键。**删除一条 = 在写线程里重写该文件，去掉 `[start, end)` 字节区间，其余字节原样保留。**

```kotlin
object AppLog {
    fun entries(limit: Int = 300): List<LogEntry>   // 新增：flush → 解析 error/ 下所有文件 → 新→旧
    fun deleteEntry(entry: LogEntry): Boolean       // 新增：按 offset 删区间，成功 true
    fun clear()                                      // 保留：总清空（清 error/ info/ trace/ 全部文件）
}
```

`deleteEntry` 步骤（提交到现有 `applog-writer` 单线程 executor，与 append 同一队列 → 天然串行，无锁竞争）：

1. `flush()` 后 `synchronized(lock)` 读该文件；
2. **指纹校验**：`entry.start` 处的行必须仍是同一时间戳 + 同一 tag + 同一级别，且 `entry.end` 处是 `\n` 或 EOF；不一致（文件被 256KB 裁剪、跨天轮转、别的删除改过）→ 返回 `false`，不删；
3. 读全文件字节 → 拼 `[0,start) + (end,len)` → 写同目录 `xxx.log.tmp` → `renameTo` 原文件（同目录原子替换）；
4. 返回 `true`；`entries()` 重新解析得到新的 offset。

其它语义：

- 删到 0 字节也保留空文件，下次 append 继续写；
- 删除**不碰** `info/`、`trace/` 或其它模块文件；
- 删除后 UI 重新 `refreshLog()` 刷新（id 全量重算）；
- `read()` / `entries()` 与 `clear()` 同样先 `flush()`，读到的都是排空队列后的稳定内容。

### 10.4 UI：LogScreen 重做

```
Scaffold(topBar = TopAppBar(
    title = 错误日志,
    navigationIcon = 返回,
    actions = [复制全部, 分享全部, 清空(总删除，保留)]   // 现有 3 个动作原样保留
))
LazyColumn(key = entry.id) {
    item { 提示文案 logs_hint + 级别/模块筛选（v1） }
    items(entries) { LogEntryCard(entry, onCopyEntry, onDeleteEntry) }
    item { 空态 logs_empty / 到底提示 }
}
```

`LogEntryCard`（每条 ERROR 独立一张卡，`OutlinedCard` / `Surface(border)`）：

| 区域 | 内容 |
|---|---|
| 头行 | 时间 `12-16 12:00:00`、级别徽标 `ERROR`、`tag`、模块小标签 |
| 正文 | `message`，等宽字体；默认折叠前 3 行，超出显示「展开」按钮 → 展开显示堆栈全文 |
| 动作 | 卡片右下角：`复制`（ContentCopy → 复制该条全文 `time [LEVEL] tag: message`，Snackbar「已复制」）、`删除`（Delete → 确认弹窗） |

- 删除确认：`AlertDialog`「删除这条日志？」→「只删除这一条，其他日志不受影响」→ 确认后调 `onDeleteEntry(entry)`；取消不动。
- 顶栏「清空」保留，并**加确认弹窗**（v1 已规划）：`清空全部日志？`「将删除所有模块和日期的日志，不可恢复」。
- `LazyColumn(key = entry.id)`：删掉一条后其余卡片不会错位/复用错内容。
- 空态：`entries.isEmpty()` → 显示 `logs_empty`。
- 筛选：`错误`（默认）/ `全部`；模块筛选沿用 v1 的 8 模块。
- 卡片外观（尺寸、配色、字阶、徽标、动效）见 §11 视觉设计。

### 10.5 ViewModel 与路由接线

`SettingsViewModel`（新状态放这里）：

```kotlin
private val _logEntries = MutableStateFlow<List<LogEntry>>(emptyList())
val logEntries: StateFlow<List<LogEntry>> = _logEntries.asStateFlow()

fun refreshLog()                              // withContext(IO) { AppLog.entries() } → _logEntries
fun deleteLogEntry(entry: LogEntry)           // withContext(IO) { AppLog.deleteEntry(entry) } → refreshLog()
fun clearLog()                                // 保留：AppLog.clear() → _logEntries = emptyList()
```

- `logContent: StateFlow<String>`（`SettingsViewModel.kt:302`）保留给顶栏「复制全部/分享全部」用，或由 `entries` 拼回；两者都行，建议保留原字段不动（现有 `LogsRoute` 的 `onCopy`/`onShare` 不用改）。
- `AccountRoutes.kt` 的 `LogsRoute`：
  - 新增 `onCopyEntry = { entry -> 剪贴板 setPrimaryClip(entry 全文) }`；
  - 新增 `onDeleteEntry = { vm.deleteLogEntry(it) }`；
  - `onClear = vm::clearLog` 仍接，确认弹窗放 `LogScreen` 内部（`remember { mutableStateOf(false) }`）。

### 10.6 文案（中英同步，新 key）

| key | 中文 | English |
|---|---|---|
| `logs_entry_copy` | 复制 | Copy |
| `logs_entry_delete` | 删除 | Delete |
| `logs_entry_expand` | 展开 | Show details |
| `logs_entry_collapse` | 收起 | Hide details |
| `logs_delete_confirm_title` | 删除这条日志？ | Delete this entry? |
| `logs_delete_confirm_message` | 只删除这一条，其他日志不受影响。 | Only this entry will be deleted. |
| `logs_clear_confirm_title` | 清空全部日志？ | Clear all logs? |
| `logs_clear_confirm_message` | 将删除所有模块和日期的日志，不可恢复。 | This removes logs of every module and date and cannot be undone. |
| `logs_copied` | 已复制 | Copied |

已有可复用：`logs_copy`(301)、`logs_clear`(302)、`logs_hint`(303)、`logs_empty`(304)、`logs_share`(`strings_diag.xml:4`)。新 key 放 `values/strings.xml` + `values-en/strings.xml`，注意英文撇号/引号转义（`don\'t` 类写法）。不新增 `%1$d` 之类占位符（如需要条目计数再补）。

### 10.7 改动清单（在 v1 的 S1~S8 之上的增量）

| 文件 | 改动 |
|---|---|
| 新 `util/LogParser.kt` | `LogEntry`、`parseEntries(bytes, file)`、`removeRange(bytes, start, end)` 纯函数 |
| `util/AppLog.kt` | 新增 `entries()` / `deleteEntry()`；沿用单写线程队列；`clear()` 保留；`read()` 不动 |
| 新 `ui/settings/components/LogEntryCard.kt` | 单条卡片组件（徽标/时间/模块·tag/折叠正文/展开/复制/删除），视觉规格见 §11.3 |
| `ui/settings/screens/LogScreen.kt` | 单卡文本块 → `LazyColumn` + `LogEntryCard`（复制/删除/展开）+ 筛选区 + 空态；顶栏复制/分享/清空保留，加确认框 |
| `ui/settings/SettingsViewModel.kt` | `logEntries` StateFlow、`deleteLogEntry()`、`refreshLog()` 改读 entries |
| `ui/nav/AccountRoutes.kt` | LogsRoute 传 `entries`、`onCopyEntry`、`onDeleteEntry` |
| `res/values/strings.xml` + `res/values-en/strings.xml` | §10.6 的 9 个新 key |

### 10.8 测试计划（增量）

- `LogParserTest`（新，JVM）：单行 error；带堆栈多行；同文件 3 条；空文件；开头孤立续行；CRLF；`id` 唯一；`limit` 截断。
- `LogEntryDeleteTest`（新，临时目录 + 注入 root）：删第一条 / 中间 / 最后一条；唯一一条删完 → 0 字节；指纹不符 → 返回 false 且文件字节不变；删除后再 append 能正常追加；删除后再 `entries()` offset 重算正确。
- 回归：`AppLogRedactTest`(3)、`CacheCleanerTest`(10)、`CrashLogFileNameTest`(2) 不动。

### 10.9 风险与处置

| 风险 | 处置 |
|---|---|
| 删除时文件已被裁剪/轮转/改过 | `deleteEntry` 指纹校验失败 → 返回 false + 刷新列表，绝不误删 |
| 删除与 append 并发 | 同一单线程 executor 串行 |
| id 依赖字节偏移 | 删除/刷新后全量重算；`LazyColumn key = id` |
| 重写非原子 | `.tmp` + `renameTo`（同目录），失败保留原文件 |
| 堆栈里出现仿时间戳行被拆成两条 | 正则要求 `[ERROR|INFO|TRACE]` 级别段；误判只影响展示粒度，不丢内容 |
| 条目太多 | `entries(limit = 300)` 默认上限 |

### 10.10 一句话

把「一整块文本」拆成「一条报错一张卡」：卡片带**复制**与**删除（确认）**，删除按字节区间在写线程里重写文件（带指纹校验防误删）；顶栏的**清空（总删除）保留**并补确认弹窗。

---

## 11. 第 3 轮补充：视觉设计（既要能用，也要好看）

> 需求：日志页不能只是功能可用，视觉上要有层次、有质感。

### 11.1 原则与硬约束

- **全部复用现有令牌**：`Spacing`（4/8/12/16/24/32）、`Radius`（8/12/20/28）、`Motion`（120/220/320ms）、`AppShapes`、`AppTypography`（`ui/theme/Tokens.kt:11-83`）、`MaterialTheme.colorScheme.*` 与 `LocalSemanticColors`（`ui/theme/Theme.kt:318-359`）。**不新增色值字面量、不打包字体**。
- **一屏可扫**：级别徽标 → 时间 → 模块·tag → 摘要，四级信息一行/两行读完；「复制 / 删除」每张卡位置固定。
- **不整屏红**：错误语义只落在徽标（`errorContainer` / `onErrorContainer`），卡片底色沿用现有日志卡 `surfaceContainerLow` + 1dp `outlineVariant` 描边，长列表不刺眼。
- **48dp 触控下限、字体 200% 不破版、深浅色 + 五套主题 + 动态取色都成立**（只引用角色，不引用固定色）。

### 11.2 线框（列表态）

```
错误日志                                  ⧉  ↗  🗑   ← TopAppBar 三动作保留
──────────────────────────────────────────────────────
网络请求失败、工具异常、崩溃等会记录在这里（已自动隐藏密钥）
[ 错误 12 ] [ 全部 ]            [ 全部模块 ▾ ]        ← 级别分段 + 模块 chips
──────────────────────────────────────────────────────
┌───────────────────────────────────────────────┐
│ ERROR  12-16 12:00:00              ⧉   🗑      │  ← 头行：徽标·等宽时间·动作
│ chat · RequestTrace                             │  ← 模块(primary) · tag(onSurfaceVariant)
│ java.net.SocketTimeoutException: Failed to …   │  ← 正文等宽，默认 3 行省略
│                                         展开 ⌄  │
└───────────────────────────────────────────────┘
┌───────────────────────────────────────────────┐
│ ERROR  12-16 11:58:31              ⧉   🗑      │
│ plugin · JsPlugin                               │
│ …                                              │
└───────────────────────────────────────────────┘
```

展开态：正文 `maxLines` 放开显示堆栈全文，底部按钮变「收起 ⌃」。

### 11.3 `LogEntryCard` 规格表

| 部件 | 规格（令牌/角色） |
|---|---|
| 容器 | `Surface(shape = RoundedCornerShape(Radius.md), color = surfaceContainerLow, border = 1.dp outlineVariant)`；左右 `Spacing.page`(16dp)，卡间距 `Spacing.sm`(8dp)，内边距 `Spacing.md`(12dp) |
| 级别徽标 | `Surface(shape = RoundedCornerShape(Radius.sm), color = errorContainer)` + `Text("ERROR", labelSmall, SemiBold, letterSpacing 0.3sp, color = onErrorContainer)`，padding 6dp×2dp；INFO 用 `secondaryContainer/onSecondaryContainer`；TRACE 用 `LocalSemanticColors.infoContainer/onInfoContainer`；UNKNOWN 用 `outlineVariant` |
| 时间 | `labelSmall` + `FontFamily.Monospace` + `onSurfaceVariant` |
| 模块·tag | 第二行 `labelMedium`：模块用 `primary`，`·` 分隔，tag 用 `onSurfaceVariant` |
| 正文 | `bodySmall`（行高 18sp）+ `FontFamily.Monospace`，`onSurface`，`maxLines = 3`、`overflow = Ellipsis`；仅 `onTextLayout { it.hasVisualOverflow }` 为真时显示「展开」 |
| 展开/收起 | `TextButton` + `Icons.Outlined.ExpandMore / ExpandLess`（18dp）+ `logs_entry_expand` / `logs_entry_collapse`；展开时 `animateContentSize(tween(Motion.normal))` |
| 动作按钮 | 头行右侧两个 `IconButton`（48dp 触控区，图标 20dp，`onSurfaceVariant`，按压 `primary`）：`Icons.Outlined.ContentCopy`（cd=`logs_entry_copy`）、`Icons.Outlined.DeleteOutline`（cd=`logs_entry_delete`）；不常驻红色 |
| 头行布局 | `Row(CenterVertically)`：徽标 → 8dp → 时间 → `Spacer(weight 1f)` → 复制 → 删除；360dp 窄屏放不下时时间折行（`FlowRow`） |

### 11.4 筛选区

- 级别：`SingleChoiceSegmentedButtonRow` 两项（`错误` 默认选中 / `全部`），高 40dp，选中 `secondaryContainer`，未选透明 + `outline` 描边。
- 模块：`LazyRow` + `FilterChip`（`全部模块` + 8 模块），选中 `primaryContainer`，未选 `outline` 描边；横向滚动，不顶动主列表。
- 顶部 `logs_hint` 保持 `bodySmall / onSurfaceVariant`；右侧可选「共 N 条」（`labelSmall`）。
- 切换筛选后列表项用 `animateItem()`，不加复杂过渡。

### 11.5 空态与反馈

- 空态：居中 `Column`，`Icons.Outlined.CheckCircle` 48dp（`LocalSemanticColors.current.success`）+ `logs_empty`（`bodyMedium`, `onSurfaceVariant`），上下留白 `Spacing.xxl`。
- 复制成功：`Scaffold(snackbarHost = SnackbarHost(...))`（与 `WorkspaceScreen.kt:152` 同法）弹 `logs_copied`（短时长）；可选图标 200ms 变 `Check` 再切回。
- 删除确认 `AlertDialog`：标题 `logs_delete_confirm_title`、正文 `logs_delete_confirm_message`，确认按钮文字 `logs_entry_delete`（`color = error`），取消 `common_cancel`（`strings.xml:10`）；危险按钮在右、取消在左。
- 清空确认：同款，确认按钮 `logs_clear`（error 色）。
- 删除项：卡片 `Modifier.animateItem()` 淡出 + 收起；删完最后一条 → 空态。

### 11.6 动效

- 展开/收起：`animateContentSize(tween(Motion.normal))`（220ms）。
- 列表重排/删除：`Modifier.animateItem()`（Compose Foundation 1.7，BOM `2024.12.01` 已含）。
- 不做循环/装饰动画，不整页 `animateContentSize`。

### 11.7 可访问性与大字体

- `IconButton` 全部带 `contentDescription`（`logs_entry_copy` / `logs_entry_delete`）；展开/收起本身带文字。
- 触控目标 ≥ 48dp（`IconButton` 默认，不缩小）；整卡不设点击（避免误触，只有按钮可点）。
- 字体 200%：头行可折行、正文可展开、不写固定高度。
- 对比度：`onErrorContainer on errorContainer`、`onSecondaryContainer on secondaryContainer`、`onInfoContainer on infoContainer` 均在 `ThemeContrastTest`（`app/src/test/.../ui/theme/ThemeContrastTest.kt`）覆盖内。
- TalkBack 顺序：级别 → 时间 → 模块·tag → 摘要 → 展开 → 复制 → 删除。

### 11.8 深浅色与主题一致性

- 只用 `MaterialTheme.colorScheme` + `LocalSemanticColors`，不写 `Color(0x…)`。
- 深色下 `surfaceContainerLow(#211C18)` 与 background `#1C1916` 明度接近，靠 1dp `outlineVariant` 描边分层（现有日志卡同做法）。
- 动态取色/五套主题切换不改语义：ERROR 徽标由 M3 `errorContainer` 角色恒定驱动。
- 保留 `ResponsiveContentFrame`，宽屏下卡片限宽不拉满。

### 11.9 验收（视觉）

- 落地：新组件 `ui/settings/components/LogEntryCard.kt` + `LogScreen.kt` 组装（对应 §10.7 的增量改动）。
- 手工截图对照 §11.3 逐项打勾：浅色列表态、深色列表态、展开态、删除确认、字体 200%、空态，共 6 张。
- 不做骨架屏/开场动画（300 条内瞬时出）。
