#!/bin/sh
# 自建脚本：单元测试 + 出包（全量日志 append 到 /workspace/build.log）
#
# ⚠️ 必须带 shim（LD_PRELOAD），否则本容器的两个环境缺陷会把构建打死：
#   1) accept(aarch64 #202) 被 seccomp 以 SIGSYS(31) 杀 → Gradle/Kotlin daemon 启动即死
#      （JDK17 的 libnet.so 只导入传统 accept）。musl 对**加载不到**的 LD_PRELOAD 静默忽略，
#      所以下面有「shim 真的被装载」的断言。
#   2) proot 下 musl remove() 删【目录】失败（首个 unlinkat 可能返回 ENOENT）→ JDK 的
#      File.delete()/deleteRecursively() 删构建目录失败（:app:kspDebugKotlin 撞过）。
#   当前 tools/accept4shim.so = v3：一个 .so 覆盖 accept / accept4 / remove 三处，
#   全部直发 syscall（不走 musl 包装）。
#
# ⚠️ 内存：本机 MemTotal 7.4G / 已在用 2.8G swap，同时跑 Gradle daemon(2G) + Kotlin daemon(2G)
#   会被整组 SIGKILL（2026-10-16 08:49:53 实测：脚本连 EXIT trap 都没执行）。
#   故这里降内存：单 JVM + Kotlin 编译器 in-process + --max-workers=1。
#
# 用法: sh tools/build-with-shim.sh [shim路径] [gradle 任务...]
# 产物: /workspace/build.log            全量日志（含 --info，可能几十 MB）
#       /workspace/build.status         构建退出码
#       /workspace/procwatch-v3.log     逐层 LD_PRELOAD + maps 取证
set -u

if [ "${ALLOW_LOCAL_BUILD:-0}" != "1" ]; then
  echo "!! 已切换至 GitHub Actions 发版，禁止本地构建；请用 ci.yml / release.yml 完成编译、单测与签名发包。" >&2
  echo "   （仅脚本自测可设 ALLOW_LOCAL_BUILD=1 显式放行）" >&2
  exit 2
fi

SHIM="${1:-/workspace/tools/accept4shim.so}"
shift 2>/dev/null || true
# --merge-from：与 TASKS 并列，放 shim 路径之后，空格分形式（不支持 --merge-from=path）。
# 逐个剥离该参数，其余参数按原空格语义重建 TASKS；不传时输出与旧 TASKS="$*" 逐字节一致。
MERGE_FROM=""
TASKS=""
while [ "$#" -gt 0 ]; do
	case "$1" in
		--merge-from=*)
			echo "!! 不支持 --merge-from=<path> 形式，请用空格分开: --merge-from <path>" >&2
			exit 2
			;;
		--merge-from)
			shift
			[ "$#" -gt 0 ] || { echo "!! --merge-from 缺少 status 文件路径" >&2; exit 2; }
			[ -z "$MERGE_FROM" ] || { echo "!! --merge-from 重复指定" >&2; exit 2; }
			MERGE_FROM="$1"
			;;
		*)
			TASKS="$TASKS${TASKS:+ }$1"
			;;
	esac
	shift
done
# 默认任务：顺序与 HANDOVER §3.2 文档一致（assemble 在前），且默认带 --rerun-tasks。
# 为什么默认带 --rerun-tasks：gate.sh 第 2 步判据是「那次构建必须 --rerun-tasks」，
#   增量 UP-TO-DATE 不算复核。旧默认值不带它 → 直接跑默认命令必然让 gate FAIL，
#   属于「默认值不满足自家闸门判据」的流程断点（每次都要人工补参数）。
[ -n "$TASKS" ] || TASKS=":app:assembleDebug :app:testDebugUnitTest --rerun-tasks"

LOG=/workspace/build.log
STATUS=/workspace/build.status
PCLOG=/workspace/procwatch-v3.log
HB=30                  # 心跳周期（秒）：时间戳 + app/build 体积增量 + 内存，防慢下载/被内存杀伪装成死锁
# -Xmx1400m / Metaspace 768m：proot 内存紧张时 1280m 会在 :app:compileDebugKotlin 抛
# OutOfMemoryError，1000m 更早；1400m 已实测跑完 assembleDebug + 全量单测（1.23.74 发包轮）
JVMARGS="-Xmx1400m -XX:MaxMetaspaceSize=768m -Dfile.encoding=UTF-8"

cd /workspace || exit 1
[ -f "$SHIM" ] || { echo "!! 找不到 shim: $SHIM" >&2; exit 2; }

export LD_PRELOAD="$SHIM"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk}"
export ANDROID_HOME="${ANDROID_HOME:-/root/android/sdk}"
export PATH="$JAVA_HOME/bin:$PATH"

log() { echo "$@" >> "$LOG"; }

# build.status 语义化：一行一状态，便于 gate.sh / 人一眼判断
#   RUN  pid=.. start=.. tasks=..          构建进行中（若停在 RUN 说明进程被整组杀掉）
#   OK   rc=0 end=.. tests=.. failed=.. errors=..
#   FAIL rc=.. end=.. reason=.. [tests=..]
ts() { date -u +%Y-%m-%dT%H:%M:%SZ; }
status() { echo "$*" > "$STATUS"; }

# 源码指纹（0A-1）：HEAD + 已跟踪文件的未提交改动。
# 用途：跨次继承测试证据时校验「测试对象就是这次要交付的代码」。
# 只覆盖已跟踪文件（git diff HEAD 不含未跟踪文件）；测试用例都在已跟踪的 .kt 里，够用。
# build.status / build.log 未被 git 跟踪，不会自引用。
src_sig() {
	{ git rev-parse HEAD 2>/dev/null; git diff HEAD 2>/dev/null; } | sha256sum | cut -c1-16
}

# --merge-from：写 RUN 前把旧 status 读入内存，防自引用（--merge-from 指向 build.status 自身）
# 时被下面的 status "RUN ..." 覆盖。文件层的 exit 2 全部发生在此处（写 RUN 之前），
# 失败时不写 build.status、保持旧值；内容层的校验在构建结束后的继承块进行。
MERGE_SNAPSHOT=""
if [ -n "$MERGE_FROM" ]; then
	[ -e "$MERGE_FROM" ] || { echo "!! --merge-from 指向的文件不存在: $MERGE_FROM" >&2; exit 2; }
	[ -f "$MERGE_FROM" ] || { echo "!! --merge-from 指向的不是普通文件: $MERGE_FROM" >&2; exit 2; }
	[ -r "$MERGE_FROM" ] || { echo "!! --merge-from 文件不可读: $MERGE_FROM" >&2; exit 2; }
	MERGE_SNAPSHOT=$(cat "$MERGE_FROM") || { echo "!! --merge-from 读取失败: $MERGE_FROM" >&2; exit 2; }
	log "[merge-from] 写 RUN 前已 snapshot: $MERGE_FROM"
fi

status "RUN pid=$$ start=$(ts) tasks=$TASKS"
log ""
log "=================== START $(date) ==================="
log "SHIM=$SHIM"
log "LD_PRELOAD=$LD_PRELOAD"
log "JAVA_HOME=$JAVA_HOME"
log "TASKS=$TASKS"
log "JVMARGS=$JVMARGS  (kotlin.compiler.execution.strategy=in-process, --max-workers=1)"

# --- 断言 LD_PRELOAD 真的生效（防 musl 静默忽略造成的假阴性）---
sleep 5 & P=$!
sleep 1
if grep -q accept4shim "/proc/$P/maps" 2>/dev/null; then
	log "[ok] shim 已装载: $(grep -m1 accept4shim "/proc/$P/maps" | awk '{print $6}')"
else
	log "[!!] shim 未被装载，LD_PRELOAD 无效，拒绝继续"
	kill $P 2>/dev/null
	status "FAIL rc=3 end=$(ts) reason=shim_not_loaded"
	exit 3
fi
kill $P 2>/dev/null

# --- 逐层取证：每个 java 进程首次出现时记下 environ 的 LD_PRELOAD 与 maps 里 shim 出现次数 ---
: > "$PCLOG"
mkdir -p /tmp/st3
: > /tmp/st3/seen
procwatch() {
	n=0
	while : ; do
		n=$((n+1))
		for d in /proc/[0-9]*; do
			pid=${d#/proc/}
			case $pid in *[!0-9]*) continue ;; esac
			[ -r "$d/cmdline" ] || continue
			cl=$(tr '\0' ' ' < "$d/cmdline" 2>/dev/null) || continue
			case "$cl" in *java*) ;; *) continue ;; esac
			grep -qx "$pid" /tmp/st3/seen 2>/dev/null && continue
			echo "$pid" >> /tmp/st3/seen
			case "$cl" in
				*KotlinCompileDaemon*) layer=L3-kotlin-daemon ;;
				*GradleWorkerMain*)    layer=L4-test-worker   ;;
				*GradleDaemon*)        layer=L2-gradle-daemon ;;
				*GradleWrapperMain*)   layer=L1-client        ;;
				*)                     layer=L9-other          ;;
			esac
			maps=$(grep -c accept4shim "$d/maps" 2>/dev/null)
			e=$(tr '\0' '\n' < "$d/environ" 2>/dev/null | grep -m1 '^LD_PRELOAD=')
			{
				echo "[t=+$((n*5))s] pid=$pid $layer"
				echo "    what    : $(echo "$cl" | tr ' ' '\n' | grep -E 'GradleWrapperMain|GradleDaemon|KotlinCompileDaemon|GradleWorkerMain' | head -1)"
				echo "    environ : ${e:-LD_PRELOAD 缺失 !!}"
				echo "    shim_maps=$maps"
			} >> "$PCLOG"
		done
		sleep 5
	done
}
procwatch & PW=$!

# --- 心跳：体积增量 + 内存水位（内存被吃光时的最后一帧是死因证据）---
heartbeat() {
	last=$(du -sm app/build 2>/dev/null | cut -f1); last=${last:-0}
	while : ; do
		sleep "$HB"
		cur=$(du -sm app/build 2>/dev/null | cut -f1); cur=${cur:-0}
		av=$(awk '/^MemAvailable/{print int($2/1024)}' /proc/meminfo 2>/dev/null)
		sf=$(awk '/^SwapFree/{print int($2/1024)}' /proc/meminfo 2>/dev/null)
		t=$(grep '^> Task' "$LOG" 2>/dev/null | tail -1)
		log "[hb $(date +%H:%M:%S)] app/build=${cur}MB (delta=$((cur-last))MB) avail=${av}MB swapfree=${sf}MB | ${t:-<configure>}"
		last=$cur
	done
}
heartbeat & HB_PID=$!

./gradlew $TASKS --no-daemon --info --console=plain --stacktrace --max-workers=1 \
	-Dorg.gradle.jvmargs="$JVMARGS" \
	-Pkotlin.compiler.execution.strategy=in-process \
	-Pkotlin.daemon.jvmargs=-Xmx1024m >> "$LOG" 2>&1
RC=$?

kill $PW $HB_PID 2>/dev/null
wait 2>/dev/null

log "=================== EXIT=$RC $(date) ==================="

# APK 只有在本次任务真包含 assembleDebug 时才算「本次产出」。
# 否则（例如只跑 :app:compileDebugUnitTestKotlin）那时的 app-debug.apk 是上一次的旧包，
# 把它的 md5 记成 apk= 会让 gate 第 2 步误判「status 与 APK 同批次」——假阳性比不记录更危险。
case "$TASKS" in
	*assembleDebug*) APK_FRESH=1 ;;
	*)               APK_FRESH=0 ;;
esac

# 测试汇总先算出来，一并写进 build.status，供 gate.sh 直接读取
T=$(grep -ho 'tests="[0-9]*"' app/build/test-results/testDebugUnitTest/TEST-*.xml 2>/dev/null | grep -o '[0-9]*' | awk '{s+=$1} END{print s+0}')
F=$(grep -ho 'failures="[0-9]*"' app/build/test-results/testDebugUnitTest/TEST-*.xml 2>/dev/null | grep -o '[0-9]*' | awk '{s+=$1} END{print s+0}')
E=$(grep -ho 'errors="[0-9]*"' app/build/test-results/testDebugUnitTest/TEST-*.xml 2>/dev/null | grep -o '[0-9]*' | awk '{s+=$1} END{print s+0}')
# W05：测试批次标识。用「本次任务是否包含 testDebugUnitTest」判定 TEST_FRESH，
# 只有本次真跑了单测，才把 XML 汇总/tests 计入本次证据；否则一律记为陈旧，不给 test_batch。
case "$TASKS" in
	*testDebugUnitTest*) TEST_FRESH=1 ;;
	*)                   TEST_FRESH=0 ;;
esac
# test_batch = 内容哈希：sha256("tests总和|" + 排序后的 "classname.name" 拼接)[:16]，
# 与 gate / check_batch 同一算法；不再用 mtime，touch XML 不再造成误失配。
# 抽成函数：跨次继承时要用同一算法重算当前 XML，逐位比对才算「内容未变」。
test_batch_of() {
	python3 - app/build/test-results/testDebugUnitTest <<'PY'
import sys, os, glob, hashlib
import xml.etree.ElementTree as ET
tdir = sys.argv[1]
xs = sorted(glob.glob(os.path.join(tdir, 'TEST-*.xml')))
if not xs:
    sys.exit(1)
tsum = 0
names = []
for xp in xs:
    rt = ET.parse(xp).getroot()
    tsum += int(rt.get('tests') or 0)
    for tc in rt.iter('testcase'):
        names.append('%s.%s' % (tc.get('classname') or '', tc.get('name') or ''))
names.sort()
print(hashlib.sha256('|'.join(['%d' % tsum] + names).encode()).hexdigest()[:16])
PY
}
# TEST_FRESH=0 或无 XML 时不写入（gate 会拒绝）。
TEST_BATCH=""
if [ "$TEST_FRESH" -eq 1 ]; then
	TEST_BATCH=$(test_batch_of)
fi
# 版本与 APK 指纹一并落盘：gate.sh 据此判断「status 与 APK 是不是同一批次」。
#   （1.21.34 的 status 曾带 apk=/vn=/vc= 字段，后来丢了，导致 gate 无法防串台）
GRADLE_F=app/build.gradle.kts
VC=$(sed -n 's/.*versionCode *= *\([0-9][0-9]*\).*/\1/p' "$GRADLE_F" 2>/dev/null | head -1)
VN=$(sed -n 's/.*versionName *= *"\([^"]*\)".*/\1/p' "$GRADLE_F" 2>/dev/null | head -1)
APK_F=app/build/outputs/apk/debug/app-debug.apk
AM=$(md5sum "$APK_F" 2>/dev/null | cut -d' ' -f1)
EXTRA=""
[ -n "$VN" ] && EXTRA="$EXTRA vn=$VN"
[ -n "$VC" ] && EXTRA="$EXTRA vc=$VC"
# apk 指纹来源：本次真打了包用本次 apk=；否则若传了 --merge-from，从 snapshot 校验后继承。
if [ "$APK_FRESH" -eq 1 ] && [ -n "$AM" ]; then
	EXTRA="$EXTRA apk=$AM"
	# 追加要求：本次已 assemble 且传了 --merge-from，明确写"忽略"，不得静默。
	[ -n "$MERGE_FROM" ] && log "[merge-from] 忽略：本次已 assemble，使用本次真实 apk=，不继承旧值"
elif [ "$APK_FRESH" -eq 0 ] && [ -n "$MERGE_FROM" ]; then
	SNAP_APK=""; SNAP_APK_FRESH=""; SNAP_END=""
	for kv in $MERGE_SNAPSHOT; do
		case "$kv" in
			apk=*)       SNAP_APK=${kv#apk=} ;;
			apk_fresh=*) SNAP_APK_FRESH=${kv#apk_fresh=} ;;
			end=*)       SNAP_END=${kv#end=} ;;
		esac
	done
	if [ -z "$SNAP_APK" ]; then
		log "[merge-from] 拒绝继承：旧 status 无 apk= 字段"
	elif [ "$SNAP_APK_FRESH" != "1" ]; then
		log "[merge-from] 拒绝继承：旧 status apk_fresh≠1（实际值=${SNAP_APK_FRESH:-<缺>}）"
	elif [ "$SNAP_APK" != "$AM" ]; then
		log "[merge-from] 拒绝继承：md5 不符（旧 apk=$SNAP_APK，当前 APK=$AM）"
	else
		EXTRA="$EXTRA apk=$SNAP_APK"
		APK_FRESH=1
		[ -n "$SNAP_END" ] && EXTRA="$EXTRA merged_from=$SNAP_END"
		log "[merge-from] 继承成功：apk=$SNAP_APK merged_from=$SNAP_END"
	fi
fi
# W05：APK 与测试分别记新鲜度；只有本次真跑了单测才写 test_batch 与 tests，
# 未跑单测时 tests 记 0 且不写 test_batch，杜绝旧 XML 数值被当成"本次证据"。
#
# 0A-1 跨次合并（本块）：把「本次没跑单测」时的测试证据继承也变成有证据的继承。
# 动机：proot 内存有限，assembleDebug 与 testDebugUnitTest 必须分开跑；
#   先 assemble 后 test 会让 test_fresh=1 但丢 apk=，反过来丢 test 证据，
#   于是每次出包都要多跑一遍 2999 个用例（约 10 分钟）纯粹为了补齐字段。
# 判据（两条**同时**成立才继承，缺一拒绝）：
#   (1) src=<16位> 与当前源码指纹逐位相同 —— HEAD 与未提交改动都没变，
#       即「测试对象就是这次要交付的代码」，不是"反正以前测过"；
#   (2) 用与 gate 同一算法重算当前 TEST-*.xml 的内容哈希，与旧 test_batch 逐位相同
#       —— 用例名单没被增删改，旧批次数字不能指向另一套测试。
# 两条都过才把 tests/failed/errors/test_batch 一起带过来，并写 merged_test_from=<旧 end> 留痕。
# 任一不过就拒绝继承、打印具体原因，绝不静默沿用旧值（假阳性比多跑一遍危险）。
if [ "$TEST_FRESH" -ne 1 ] && [ -n "$MERGE_FROM" ]; then
	SNAP_SRC=""; SNAP_TF=""; SNAP_TB=""; SNAP_T=""; SNAP_F=""; SNAP_E=""; SNAP_END2=""
	for kv in $MERGE_SNAPSHOT; do
		case "$kv" in
			src=*)        SNAP_SRC=${kv#src=} ;;
			test_fresh=*) SNAP_TF=${kv#test_fresh=} ;;
			test_batch=*) SNAP_TB=${kv#test_batch=} ;;
			tests=*)      SNAP_T=${kv#tests=} ;;
			failed=*)     SNAP_F=${kv#failed=} ;;
			errors=*)     SNAP_E=${kv#errors=} ;;
			end=*)        SNAP_END2=${kv#end=} ;;
		esac
	done
	CUR_SRC=$(src_sig)
	CUR_TB=$(test_batch_of 2>/dev/null)
	if [ -z "$SNAP_TB" ]; then
		log "[merge-from] 拒绝继承测试证据：旧 status 无 test_batch= 字段"
	elif [ "$SNAP_TF" != "1" ]; then
		log "[merge-from] 拒绝继承测试证据：旧 status test_fresh≠1（实际值=${SNAP_TF:-<缺>}）"
	elif [ -z "$SNAP_SRC" ]; then
		log "[merge-from] 拒绝继承测试证据：旧 status 无 src= 字段（旧格式，无法证明同源码）"
	elif [ "$SNAP_SRC" != "$CUR_SRC" ]; then
		log "[merge-from] 拒绝继承测试证据：源码已变（旧 src=$SNAP_SRC，当前 src=$CUR_SRC）"
	elif [ -z "$CUR_TB" ]; then
		log "[merge-from] 拒绝继承测试证据：无 TEST-*.xml，无法重算测试批次"
	elif [ "$SNAP_TB" != "$CUR_TB" ]; then
		log "[merge-from] 拒绝继承测试证据：test_batch 不符（旧=$SNAP_TB，当前=$CUR_TB，用例被改动）"
	else
		TEST_FRESH=1
		T=$SNAP_T; F=$SNAP_F; E=$SNAP_E
		TEST_BATCH=$SNAP_TB
		[ -n "$SNAP_END2" ] && EXTRA="$EXTRA merged_test_from=$SNAP_END2"
		log "[merge-from] 继承测试证据成功：src=$CUR_SRC test_batch=$TEST_BATCH merged_test_from=$SNAP_END2"
	fi
fi
EXTRA="$EXTRA src=$(src_sig) apk_fresh=$APK_FRESH test_fresh=$TEST_FRESH"
ST=$T; SF=$F; SE=$E
if [ "$TEST_FRESH" -ne 1 ]; then
	ST=0; SF=0; SE=0
else
	[ -n "$TEST_BATCH" ] && EXTRA="$EXTRA test_batch=$TEST_BATCH"
fi
if [ "$RC" -eq 0 ]; then
	status "OK rc=0 end=$(ts) tests=$ST failed=$SF errors=$SE$EXTRA"
else
	status "FAIL rc=$RC end=$(ts) tests=$ST failed=$SF errors=$SE$EXTRA"
fi

{
	echo
	echo "--- 逐层 LD_PRELOAD 取证（procwatch-v3.log）---"
	cat "$PCLOG"
	echo
	echo "--- 测试结果汇总 ---"
	echo "总用例=$T 失败=$F 错误=$E"
	ls -l app/build/outputs/apk/debug/ 2>&1
} >> "$LOG" 2>&1

exit $RC
