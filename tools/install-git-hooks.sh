#!/bin/sh
# 把分层 pre-push 钩子装进本仓库。
#
# 必跑（零 JDK 依赖）：复用 tools/checks/static-check.sh redline
#   （覆盖敏感文件入库拦截、仓库洁净红线、剔除注释后的宿主架构红线与 targetSdk=28 约束）。
# 条件运行：仅当本机存在 java 且 SKIP_LOCAL_GRADLE != 1 时才跑 `sh tools/ci.sh --fast`；
#           无 JDK 环境（如手机 PRoot）直接提示交由 GitHub Actions CI 验收并放行推送。
# 唯一编译、单测、lint 与私有签名发版通道是 GitHub Actions（ci.yml + release.yml）。
#
# 用法：sh tools/install-git-hooks.sh
# 退出码：0 = 已安装；1 = 跳过（已有非本脚本的钩子）；2 = 不在 git 仓库里。
set -u

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT" || exit 2

[ -d .git ] || { echo "!! 不是 git 仓库（缺 .git）：$ROOT"; exit 2; }

HOOK=.git/hooks/pre-push
MARK="# tolvik-ci-hook"

if [ -f "$HOOK" ] && ! grep -q "$MARK" "$HOOK" 2>/dev/null; then
  echo "!! 已存在自定义 pre-push 钩子：$HOOK"
  echo "   为避免覆盖你的脚本，安装已跳过。如需接管，请先备份并删除该文件。"
  exit 1
fi

cat > "$HOOK" <<'EOF'
#!/bin/sh
# tolvik-ci-hook：由 tools/install-git-hooks.sh 生成，可随时删除或改写。
set -u
ROOT=$(git rev-parse --show-toplevel)
echo "[pre-push] 分层门禁（零 JDK 必跑，编译/单测交 GitHub Actions）"

# 1) 统一复用 static-check.sh redline（宿主架构红线 / targetSdk / 敏感文件 / 仓库洁净）
sh "$ROOT/tools/checks/static-check.sh" redline || exit 1

# 2) 条件运行本地编译+单测（无 JDK / SKIP_LOCAL_GRADLE=1 时直接放行）
if [ "${SKIP_LOCAL_GRADLE:-0}" = "1" ] || ! command -v java >/dev/null 2>&1; then
  echo "[pre-push] 本机无 JDK 或 SKIP_LOCAL_GRADLE=1，编译/单测/lint 交由 GitHub Actions CI 验收"
  exit 0
fi

echo "[pre-push] 本机检测到 java，执行 sh tools/ci.sh --fast"
JVM_ARGS="-Xmx3g -Dfile.encoding=UTF-8" MAX_WORKERS="2" GRADLE_ARGS="--no-daemon" \
  exec sh "$ROOT/tools/ci.sh" --fast
EOF
chmod +x "$HOOK"
echo "已安装分层 pre-push：$HOOK"
echo "  必跑：tools/checks/static-check.sh redline（零 JDK）"
echo "  条件：本机有 java 且 SKIP_LOCAL_GRADLE != 1 时追加 sh tools/ci.sh --fast"
