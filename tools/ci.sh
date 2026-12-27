#!/bin/sh
# 一键质量闸门：编译 → 全量单测 → lint → release 构建 → APK 体积对比。
#
# 为什么需要它：仓库里有 2500+ 条单测，但此前没有任何自动执行点——
# 测试资产的价值 = 执行频率 × 失败可见性，两者都接近 0 时，改动只会在
# 真正装机那天才暴露问题。本脚本把「每次推送前必须成立的四个条件」固化下来，
# 配合 tools/install-git-hooks.sh 挂到 pre-push，就能在本地拦住回归。
#
# 用法：
#   sh tools/ci.sh            # 全量（约 8-12 分钟）
#   sh tools/ci.sh --fast     # 只编译 + 单测（约 2-3 分钟，日常改逻辑用）
#   sh tools/ci.sh --update-baseline   # 体积基线变更时显式刷新（其余检查照跑）
#   sh tools/ci.sh --skip-lint         # 环境拉不到 lint 构件时临时跳过（CI 上不要用）
#
# 环境变量：
#   GRADLE=./gradlew        # 自定义 gradle 可执行文件
#   GRADLE_ARGS=--offline   # 追加给每次调用的参数（离线缓存已就绪时用）
#   MAX_WORKERS=2
#   JVM_ARGS="-Xmx6144m -Dfile.encoding=UTF-8"
#   LINT_JVM_ARGS="-Xmx6144m"   # lint 单独一档：UAST 分析常驻内存高，与单测共用堆易 OOM
#
# 低内存环境（实测：本容器总内存 7266 MB）：默认的 6144m 堆在 lint 阶段会被系统 OOM
# 杀掉——现象是进程无声消失、日志停在 lintAnalyzeDebug、**没有 RC 输出**，容易被误判成
# 「lint 挂了」。可用内存 < 6 G 时请显式传小堆，实测 2 G 可跑通：
#   LINT_JVM_ARGS="-Xmx2g -Dfile.encoding=UTF-8" sh tools/ci.sh
#   JVM_ARGS="-Xmx3g -Dfile.encoding=UTF-8"      sh tools/ci.sh   # assembleRelease / R8 同理
#
# 退出码：0 = 全部通过；1 = 某项检查失败；2 = 环境/前置不满足。
set -u

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT" || exit 2

MODE=full
UPDATE_BASELINE=0
SKIP_LINT=0
for arg in "$@"; do
  case "$arg" in
    --fast) MODE=fast ;;
    --update-baseline) UPDATE_BASELINE=1 ;;
    --skip-lint) SKIP_LINT=1 ;;
    -h|--help) sed -n '2,28p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "!! 未知参数：$arg（可用：--fast / --update-baseline / --skip-lint）"; exit 2 ;;
  esac
done

# ---- 前置：gradle 可执行文件 ----
GRADLE=${GRADLE:-}
if [ -z "$GRADLE" ]; then
  if [ -x ./gradlew ]; then GRADLE=./gradlew
  elif command -v gradle >/dev/null 2>&1; then GRADLE=gradle
  else echo "!! 找不到 gradle：请设置 GRADLE=/path/to/gradle 或补 gradlew"; exit 2
  fi
fi

MAX_WORKERS=${MAX_WORKERS:-2}
JVM_ARGS=${JVM_ARGS:--Xmx6144m -Dfile.encoding=UTF-8}
GRADLE_ARGS=${GRADLE_ARGS:-}
BASELINE=tools/apk-size-baseline.txt
APK=app/build/outputs/apk/release/app-release.apk

# 普通任务的 JVM 参数按「重活/重活」两档；assembleRelease 在低内存容器里要收窄
START=$(date +%s)

log() { printf '\n==> %s\n' "$*"; }
fail() { printf '\n!! %s\n' "$*" >&2; exit 1; }

run_gradle() {
  # shellcheck disable=SC2086  # GRADLE_ARGS / JVM_ARGS 需要按空格拆开
  $GRADLE "$@" $GRADLE_ARGS --max-workers="$MAX_WORKERS" \
    -Dorg.gradle.jvmargs="$JVM_ARGS"
}

# ---- 1. 编译 ----
log "1/5 编译 :app:compileDebugKotlin"
run_gradle :app:compileDebugKotlin > /tmp/ci-compile.log 2>&1 \
  || { tail -40 /tmp/ci-compile.log; fail "编译失败（完整日志 /tmp/ci-compile.log）"; }

# ---- 2. 单测 ----
log "2/5 全量单测 :app:testDebugUnitTest"
run_gradle :app:testDebugUnitTest > /tmp/ci-test.log 2>&1 \
  || { grep -E "FAILED|tests? completed" /tmp/ci-test.log | head -30; fail "单测失败（完整日志 /tmp/ci-test.log）"; }

# 直接读 XML 统计：Gradle 的 "BUILD SUCCESSFUL" 不区分「0 条测试」和「2579 条全过」，
# 而测试被整体跳过（例如误加 --tests 过滤、或测试任务 from-cache）时必须报错。
STATS=$(python3 - <<'EOF'
import glob, sys, xml.etree.ElementTree as ET
files = glob.glob("app/build/test-results/testDebugUnitTest/*.xml")
t = f = s = 0
for p in files:
    r = ET.parse(p).getroot()
    t += int(r.get("tests", 0)); f += int(r.get("failures", 0)) + int(r.get("errors", 0)); s += int(r.get("skipped", 0))
print(f"{t} {f} {s} {len(files)}")
EOF
) || fail "无法读取单测结果 XML"
set -- $STATS
TESTS=$1; FAILS=$2; SKIPS=$3; CLASSES=$4
echo "    tests=$TESTS failures=$FAILS skipped=$SKIPS classes=$CLASSES"
[ "$TESTS" -gt 0 ] || fail "单测结果为空：测试被跳过或未执行"
[ "$FAILS" -eq 0 ] || fail "有 $FAILS 条失败"

if [ "$MODE" = fast ]; then
  printf '\n✓ 快速检查通过（编译 + %s 条单测），lint / release / 体积检查已跳过\n' "$TESTS"
  exit 0
fi

# ---- 3. lint ----
# 存量告警冻结在 app/lint-baseline.xml，这里只拦**新增**问题。
# 误报确认后跑 `gradle :app:updateLintBaseline` 收缩基线，并在提交信息里说明原因。
if [ "$SKIP_LINT" = 1 ]; then
  log "3/5 lint（--skip-lint，已跳过）"
else
  log "3/5 lint :app:lintDebug"
  # 单独一档堆：lint 的 UAST 分析要整包常驻，与 2500 条单测共用 4G 堆时 daemon 会被 OOM 杀掉。
  LINT_JVM_ARGS=${LINT_JVM_ARGS:--Xmx6144m -Dfile.encoding=UTF-8}
  # shellcheck disable=SC2086  # GRADLE_ARGS / LINT_JVM_ARGS 需要按空格拆开
  $GRADLE :app:lintDebug $GRADLE_ARGS --max-workers="$MAX_WORKERS" \
    -Dorg.gradle.jvmargs="$LINT_JVM_ARGS" > /tmp/ci-lint.log 2>&1 \
    || {
      grep -E "Error:|Lint found|daemon disappeared" /tmp/ci-lint.log | head -20
      fail "lint 未通过（新增告警须修掉；确认误报后跑 gradle :app:updateLintBaseline）"
    }
fi

# ---- 4. release 构建 ----
log "4/5 构建 :app:assembleRelease"
# lint 已在第 3 关跑过；build.gradle 里 checkReleaseBuilds = false，release 不再重复分析
# （离线环境常缺 lint-gradle 构件，曾让 R8 之后的打包平白失败）。
run_gradle :app:assembleRelease > /tmp/ci-release.log 2>&1 \
  || { tail -40 /tmp/ci-release.log; fail "release 构建失败（完整日志 /tmp/ci-release.log）"; }
[ -f "$APK" ] || fail "构建成功但没有产物：$APK"

# ---- 5. 体积对比 ----
NOW=$(wc -c < "$APK" | tr -d ' ')
if [ "$UPDATE_BASELINE" = 1 ] || [ ! -f "$BASELINE" ]; then
  printf '%s\n' "$NOW" > "$BASELINE"
  echo "    已写入体积基线：$BASELINE = $NOW B"
else
  BASE=$(tr -dc '0-9' < "$BASELINE")
  [ -n "$BASE" ] || fail "基线文件损坏：$BASELINE"
  if ! python3 - "$BASE" "$NOW" <<'EOF'
import sys
base, now = int(sys.argv[1]), int(sys.argv[2])
delta = now - base
pct = abs(delta) / base * 100
print(f"    baseline={base} now={now} delta={delta:+d} ({pct:.3f}%)")
# 门槛与计划书一致：体积变化 < 2%。超了多半意味着误引入资源/依赖，先解释再加白名单。
sys.exit(0 if pct < 2 else 1)
EOF
  then
    fail "APK 体积变化 ≥ 2%（确认无误后跑 sh tools/ci.sh --update-baseline 并说明原因）"
  fi
fi

END=$(date +%s)
printf '\n✓ 全部通过（%s 条单测 / %s 秒 / APK %s B）\n' "$TESTS" "$((END - START))" "$NOW"
