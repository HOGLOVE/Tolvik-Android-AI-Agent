#!/bin/sh
# build-with-shim.sh 的 0A-1（--merge-from 跨次继承测试证据）回归自测。
#
# 为什么要有这个：0A-1 的判据是「双条件同时成立才继承」，多分支 + 安全边界，
#   一旦被后续改动放松（例如把 src 比对删了），出来的 build.status 会带假证据，
#   而 gate 只看 status 字段、看不出证据是伪造的。之前只在 /tmp/sbx 手搭沙盒验过，
#   /tmp 重启即丢 → 改动这段逻辑没有回归保护。
#
# 手法：**不改被测脚本**，复制一份到临时目录后只做最小替换：
#   (1) cd /workspace        → cd "$SB_DIR"   （所有相对路径 ./gradlew、app/build/... 自动落到沙盒）
#   (2) LOG/STATUS/PCLOG 三个 /workspace 绝对路径 → $SB_DIR 下
#   (3) 跳过 LD_PRELOAD 断言块（沙盒不需要 shim，也不该去检查真 shim）
# 沙盒内自建一个独立 git 仓库，使 src_sig() 的 HEAD + git diff HEAD 完全可控。
#
# 隔离保证：全程只在 mktemp -d 里写文件，**绝不触碰** /workspace/build.status、
#   /workspace/build.log、真实 app/build/ 下的 APK 与 TEST-*.xml。
#   收尾还会校验真实 build.status 的 md5 与开跑前一致，不一致即报错。
#
# 用法: sh tools/tests/build-with-shim-selftest.sh [-v]
# 退出码: 0 = 六场景全符合预期；1 = 有用例不符预期或隔离被破坏
set -u

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
SHIM_SRC="$ROOT/tools/build-with-shim.sh"
REAL_STATUS="$ROOT/build.status"
VERBOSE=0
[ "${1:-}" = "-v" ] && VERBOSE=1

[ -f "$SHIM_SRC" ] || { echo "!! 找不到被测脚本: $SHIM_SRC" >&2; exit 2; }

SB=$(mktemp -d /tmp/0a1selftest.XXXXXX) || { echo "!! mktemp 失败" >&2; exit 2; }
export SB_DIR="$SB"
trap 'rm -rf "$SB"' EXIT INT TERM

PASS=0
FAIL=0
NG_NAMES=""

# 真实取证快照：收尾比对，证明没被污染
REAL_STATUS_MD5_BEFORE=$(md5sum "$REAL_STATUS" 2>/dev/null | cut -d' ' -f1)

say()  { printf '%s\n' "$*"; }
vlog() { [ "$VERBOSE" -eq 1 ] && printf '    %s\n' "$*" || true; }

ng() {
	FAIL=$((FAIL + 1))
	NG_NAMES="$NG_NAMES $1"
	say "  [NG] $1 —— $2"
}
ok() { PASS=$((PASS + 1)); say "  [ok] $1"; }

# ---------------------------------------------------------------- 造沙盒
build_sandbox() {
	mkdir -p "$SB/app/build/gradle" "$SB/app/build/xmltdir" "$SB/st3" \
	         "$SB/app/build/outputs/apk/debug" || return 1

	# 假 gradlew：退出码由 FAKE_RC 控制，方便造失败场景
	cat > "$SB/gradlew" <<'EOF'
#!/bin/sh
exit ${FAKE_RC:-0}
EOF
	chmod +x "$SB/gradlew"

	# 假 build.gradle.kts：只为让 vn=/vc= 有值，不影响继承判定
	cat > "$SB/app/build.gradle.kts" <<'EOF'
android {
    defaultConfig {
        versionCode = 236
        versionName = "1.23.92"
        minSdk = 26
    }
}
EOF

	# 假 APK：内容任意，md5 由脚本自己算
	printf 'fake-apk-for-selftest\n' > "$SB/app/build/outputs/apk/debug/app-debug.apk"

	# 假 shim：被测脚本只校验它存在（[ -f "$SHIM" ]），断言块已在本副本里跳过，
	# 所以空文件即可，不需要真 .so，也不碰真实 tools/accept4shim.so。
	: > "$SB/fake-shim.so"

	# 独立 git 仓库：让 src_sig() = sha256(HEAD + git diff HEAD) 完全可控
	(
		cd "$SB" || exit 1
		git init -q . 2>/dev/null
		git config user.email selftest@local
		git config user.name selftest
		printf 'v1\n' > tracked.txt
		git add tracked.txt 2>/dev/null
		git commit -qm base 2>/dev/null
	) || return 1

	make_xml || return 1
}

# 造 TEST-*.xml：总 testcase 数 = 2999，与 tests 属性一致（更贴近真实规模）
# $1 = 变体标记，非空时改动用例名 → test_batch 变化
make_xml() {
	_variant="${1:-}"
	python3 - "$SB/app/build/gradle/xmlout" "$_variant" <<'PY' || return 1
import os, sys
outdir, variant = sys.argv[1], sys.argv[2]
os.makedirs(outdir, exist_ok=True)
for f in os.listdir(outdir):
    os.remove(os.path.join(outdir, f))
# 3 个类共 2999 个用例
specs = [('com.mobileagent.AlphaTest', 1000), ('com.mobileagent.BetaTest', 999), ('com.mobileagent.GammaTest', 1000)]
for cls, n in specs:
    lines = ['<?xml version="1.0" encoding="UTF-8"?>',
             '<testsuite name="%s" tests="%d" failures="0" errors="0">' % (cls, n)]
    for i in range(n):
        name = ('renamed_%d' % i) if (variant and i == 0 and cls.endswith('AlphaTest')) else ('case_%d' % i)
        lines.append('  <testcase classname="%s" name="%s"/>' % (cls, name))
    lines.append('</testsuite>')
    with open(os.path.join(outdir, 'TEST-%s.xml' % cls), 'w') as f:
        f.write('\n'.join(lines) + '\n')
PY
	mkdir -p "$SB/app/build/test-results/testDebugUnitTest" || return 1
	rm -f "$SB"/app/build/test-results/testDebugUnitTest/TEST-*.xml 2>/dev/null
	mv "$SB/app/build/gradle/xmlout"/TEST-*.xml "$SB/app/build/test-results/testDebugUnitTest/" || return 1
}

# ---------------------------------------------------------------- 改造副本
make_shim() {
	python3 - "$SHIM_SRC" "$SB/shim.sh" <<'PY' || return 1
import sys
src, dst = sys.argv[1], sys.argv[2]
lines = open(src, encoding='utf-8').read().split('\n')
out = []
i = 0
skipped_assert = 0
while i < len(lines):
    ln = lines[i]
    # (3) 跳过 LD_PRELOAD 断言块：从注释标记到同块内第一个 kill $P
    if ln.startswith('# --- 断言 LD_PRELOAD'):
        j = i
        while j < len(lines) and not lines[j].startswith('kill $P'):
            j += 1
        if j >= len(lines):
            sys.exit('改造失败: 找不到断言块的结束行 kill $P')
        out.append('true  # (selftest) 跳过 LD_PRELOAD 断言')
        skipped_assert = 1
        i = j + 1
        continue
    # (1) cd /workspace → cd "$SB_DIR"
    if ln.strip() == 'cd /workspace' or ln.strip() == 'cd /workspace || exit 1':
        out.append('cd "$SB_DIR" || exit 1  # (selftest) 全相对路径落到沙盒')
        i += 1
        continue
    # (2) 三个绝对路径
    if ln.startswith('LOG=/workspace/'):
        out.append('LOG="$SB_DIR/build.log"  # (selftest)')
    elif ln.startswith('STATUS=/workspace/'):
        out.append('STATUS="$SB_DIR/build.status"  # (selftest)')
    elif ln.startswith('PCLOG=/workspace/'):
        out.append('PCLOG="$SB_DIR/procwatch-v3.log"  # (selftest)')
    # procwatch 的 /tmp/st3 也挪进沙盒，避免多次运行互相干扰
    elif '/tmp/st3' in ln:
        out.append(ln.replace('/tmp/st3', '"$SB_DIR"/st3'))
    else:
        out.append(ln)
    i += 1

text = '\n'.join(out)
# ---- 改造自检：四处替换必须全部命中，否则宁可报错也不测一个错东西 ----
checks = [
    ('cd "$SB_DIR"', 'cd /workspace 未替换'),
    ('LOG="$SB_DIR/build.log"', 'LOG 路径未替换'),
    ('STATUS="$SB_DIR/build.status"', 'STATUS 路径未替换'),
    ('PCLOG="$SB_DIR/procwatch-v3.log"', 'PCLOG 路径未替换'),
]
for needle, why in checks:
    if needle not in text:
        sys.exit('改造失败: %s（脚本结构可能已变，请更新自测脚本）' % why)
for bad in ['cd /workspace', 'LOG=/workspace/', 'STATUS=/workspace/', 'PCLOG=/workspace/']:
    if bad in text:
        sys.exit('改造后仍残留 %r' % bad)
if not skipped_assert:
    sys.exit('改造失败: 未跳过 LD_PRELOAD 断言块')
open(dst, 'w', encoding='utf-8').write(text)
PY
	[ -f "$SB/shim.sh" ] || return 1
	sh -n "$SB/shim.sh" || { say "!! 改造后的副本语法不通过"; return 1; }
	return 0
}

# ---------------------------------------------------------------- 跑一次
# $1 = 旧 status 文件（可为空）；$2 = TASKS
run_case() {
	_merge="$1"; _tasks="$2"
	: > "$SB/build.log"
	if [ -n "$_merge" ]; then
		ALLOW_LOCAL_BUILD=1 sh "$SB/shim.sh" "$SB/fake-shim.so" --merge-from "$_merge" $_tasks >/dev/null 2>&1
	else
		ALLOW_LOCAL_BUILD=1 sh "$SB/shim.sh" "$SB/fake-shim.so" $_tasks >/dev/null 2>&1
	fi
	_rc=$?
	vlog "rc=$_rc status=[$(cat "$SB/build.status" 2>/dev/null)]"
	return $_rc
}

# 造「基线旧 status」：真跑一次带单测的，得到带 src= / test_batch= 的凭证
baseline_ok() {
	[ -f "$SB/base.status" ] || return 1
	grep -q 'test_fresh=1' "$SB/base.status" || return 1
	grep -q 'test_batch=' "$SB/base.status" || return 1
	grep -q 'src=' "$SB/base.status" || return 1
	return 0
}

deslash() { sed 's/=\([0-9a-f]\{16\}\)/=\1/g'; }

# 从 status 里取字段值
field() { sed -n "s/.*[ ]$1=\([^ ]*\).*/\1/p" "$2" | head -1; }

# ---------------------------------------------------------------- 主流程
say "=============== 0A-1 --merge-from 继承判据自测 ==============="
say "沙盒: $SB"

build_sandbox || { say "!! 沙盒构造失败"; exit 2; }
make_shim     || { say "!! 副本改造失败"; exit 2; }

# 基线：带 testDebugUnitTest 真跑 → 生成合法旧 status
run_case "" ":app:testDebugUnitTest --rerun-tasks"
cp "$SB/build.status" "$SB/base.status" 2>/dev/null
say "基线 status: $(cat "$SB/base.status" 2>/dev/null)"
if ! baseline_ok; then
	say "!! 基线不合格（带单测跑完却没写出 src=/test_batch=/test_fresh=1），后续场景无意义"
	exit 1
fi

BASE_SRC=$(field src "$SB/base.status")
BASE_TB=$(field test_batch "$SB/base.status")
BASE_END=$(field end "$SB/base.status")
say "基线 src=$BASE_SRC test_batch=$BASE_TB end=$BASE_END"
say ""

# --- 场景 1：同 src + 同 batch → 必须继承成功 ---
say "场景 1: 同源码 + 同用例名单 → 应继承成功"
run_case "$SB/base.status" ":app:assembleDebug --rerun-tasks"
if grep -q '继承测试证据成功' "$SB/build.log" \
	&& grep -q 'test_fresh=1' "$SB/build.status" \
	&& grep -q "test_batch=$BASE_TB" "$SB/build.status" \
	&& grep -q "merged_test_from=$BASE_END" "$SB/build.status" \
	&& grep -q 'tests=2999' "$SB/build.status"; then
	ok "场景1 同 src 同 batch 继承成功（tests=2999，merged_test_from=$BASE_END）"
else
	ng "场景1" "应继承却未继承；status=[$(cat "$SB/build.status" 2>/dev/null)]"
fi

# --- 场景 2：源码变了 → 必须拒绝 ---
say "场景 2: 源码已改（未提交改动）→ 应拒绝"
( cd "$SB" && printf 'v2-dirty\n' > tracked.txt )
run_case "$SB/base.status" ":app:assembleDebug --rerun-tasks"
if grep -q '拒绝继承测试证据：源码已变' "$SB/build.log" \
	&& ! grep -q '继承测试证据成功' "$SB/build.log" \
	&& grep -q 'test_fresh=0' "$SB/build.status"; then
	ok "场景2 源码已变被拒（test_fresh=0，旧证据未混入）"
else
	ng "场景2" "源码变了却仍继承；log=[$(grep 'merge-from' "$SB/build.log" | tail -2 | tr '\n' ';')]"
fi
( cd "$SB" && git checkout -q -- tracked.txt )

# --- 场景 3：用例名单变了 → 必须拒绝 ---
say "场景 3: 用例名单被改（XML 内容哈希变）→ 应拒绝"
make_xml renamed >/dev/null 2>&1
run_case "$SB/base.status" ":app:assembleDebug --rerun-tasks"
if grep -q '拒绝继承测试证据：test_batch 不符' "$SB/build.log" \
	&& ! grep -q '继承测试证据成功' "$SB/build.log" \
	&& grep -q 'test_fresh=0' "$SB/build.status"; then
	ok "场景3 用例名单变了被拒（旧 test_batch 不能指向另一套测试）"
else
	ng "场景3" "用例变了却仍继承；log=[$(grep 'merge-from' "$SB/build.log" | tail -2 | tr '\n' ';')]"
fi
make_xml >/dev/null 2>&1

# --- 场景 4：旧 status 无 src= → 必须拒绝（旧格式）---
say "场景 4: 旧 status 无 src= 字段（旧格式）→ 应拒绝"
sed 's/ src=[0-9a-f]\{16\}//' "$SB/base.status" > "$SB/s4.status"
run_case "$SB/s4.status" ":app:assembleDebug --rerun-tasks"
if grep -q '拒绝继承测试证据：旧 status 无 src= 字段' "$SB/build.log" \
	&& ! grep -q '继承测试证据成功' "$SB/build.log"; then
	ok "场景4 无 src= 被拒（旧格式无法证明同源码）"
else
	ng "场景4" "无 src= 却仍继承；log=[$(grep 'merge-from' "$SB/build.log" | tail -2 | tr '\n' ';')]"
fi

# --- 场景 5：旧 test_fresh≠1 → 必须拒绝 ---
say "场景 5: 旧 status test_fresh≠1 → 应拒绝"
sed 's/test_fresh=1/test_fresh=0/' "$SB/base.status" > "$SB/s5.status"
run_case "$SB/s5.status" ":app:assembleDebug --rerun-tasks"
if grep -q '拒绝继承测试证据：旧 status test_fresh≠1' "$SB/build.log" \
	&& ! grep -q '继承测试证据成功' "$SB/build.log"; then
	ok "场景5 test_fresh≠1 被拒"
else
	ng "场景5" "test_fresh=0 却仍继承；log=[$(grep 'merge-from' "$SB/build.log" | tail -2 | tr '\n' ';')]"
fi

# --- 场景 6：旧 status 无 test_batch= → 必须拒绝 ---
say "场景 6: 旧 status 无 test_batch= 字段 → 应拒绝"
sed 's/ test_batch=[0-9a-f]\{16\}//' "$SB/base.status" > "$SB/s6.status"
run_case "$SB/s6.status" ":app:assembleDebug --rerun-tasks"
if grep -q '拒绝继承测试证据：旧 status 无 test_batch= 字段' "$SB/build.log" \
	&& ! grep -q '继承测试证据成功' "$SB/build.log"; then
	ok "场景6 无 test_batch= 被拒"
else
	ng "场景6" "无 test_batch= 却仍继承；log=[$(grep 'merge-from' "$SB/build.log" | tail -2 | tr '\n' ';')]"
fi

# --- 附：无 --merge-from 时不得凭空产生测试证据（旧行为未回归）---
say "附: 未传 --merge-from 且未跑单测 → 必须 test_fresh=0 且不写 test_batch"
run_case "" ":app:assembleDebug --rerun-tasks"
if grep -q 'test_fresh=0' "$SB/build.status" && ! grep -q 'test_batch=' "$SB/build.status"; then
	ok "附 test_fresh=0 且无 test_batch（没有 --merge-from 就不会凭空继承）"
else
	ng "附" "未传 --merge-from 却写出了测试证据；status=[$(cat "$SB/build.status" 2>/dev/null)]"
fi

# --- 隔离校验：真实取证文件必须一字未动 ---
say ""
REAL_STATUS_MD5_AFTER=$(md5sum "$REAL_STATUS" 2>/dev/null | cut -d' ' -f1)
if [ "$REAL_STATUS_MD5_BEFORE" = "$REAL_STATUS_MD5_AFTER" ]; then
	ok "隔离校验 真实 build.status 未变（md5=${REAL_STATUS_MD5_AFTER:-<不存在>}）"
else
	ng "隔离" "真实 build.status 被改动！before=$REAL_STATUS_MD5_BEFORE after=$REAL_STATUS_MD5_AFTER"
fi

say ""
say "=============== 结果: PASS=$PASS FAIL=$FAIL ==============="
if [ "$FAIL" -ne 0 ]; then
	say "不符预期:$NG_NAMES"
	exit 1
fi
say "全部符合预期"
exit 0
