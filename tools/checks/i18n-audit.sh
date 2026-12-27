#!/bin/sh
# Tolvik i18n 静态自查（只读）。用法：sh tools/checks/i18n-audit.sh
# 退出码：0 = 全通过；1 = 有命中；2 = 脚本自身出错。
# 只读：不修改任何文件，不构建，不跑单测。
#
# 检查的是「构建期才炸 / 运行期才显形」的四类 i18n 坑：
#   1. values-en 里的撇号未写成 \'（aapt2 报 Invalid unicode escape sequence）
#   2. Kotlin 源码里出现 %1$d / %1$s（$ 被当字符串模板 → 编译错）
#   3. 新增用户可见文案只进了 values/ 没进 values-en/（英文模式漏翻）
#   4. 英文侧残留的中文文案（字面量里有 CJK 字符）
# 不含：重复键、中英键集差、DAO、Room —— 那部分由 tolvik-static-check 负责。

set -u

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT" || { echo "无法进入项目根目录"; exit 2; }

# ---- 前置校验：必须是 Tolvik 主开发树 ----
if [ ! -f settings.gradle.kts ] || [ ! -f app/build.gradle.kts ]; then
  echo "当前工作区不是 Tolvik 主开发树（缺 settings.gradle.kts 或 app/build.gradle.kts）"
  echo "根目录内容："
  ls -1 || true
  exit 1
fi
if ! grep -q 'rootProject.name = "MobileAgent"' settings.gradle.kts || ! grep -q 'include(":app")' settings.gradle.kts; then
  echo "当前工作区不是 Tolvik 主开发树（settings.gradle.kts 标识不符）"
  ls -1 || true
  exit 1
fi

FAILED=0
hit() { FAILED=1; }

VAL="app/src/main/res/values"
EN="app/src/main/res/values-en"

# ---------------------------------------------------------------- 1. 英文撇号
check_apostrophe() {
  echo "[1/4] values-en 撇号必须写成 \\'（否则 aapt2 报 Invalid unicode escape sequence）"
  bad=0
  for f in $EN/strings*.xml; do
    [ -f "$f" ] || continue
    # 裸撇号 = 撇号前面不是反斜杠。已转义的 \' 不命中。
    # 用 grep -n 拿行号，再用 sed 剥掉前导的 "路径:行号:" 便于判断。
    grep -n "[^\\]'" "$f" 2>/dev/null | while IFS= read -r row; do
      body=$(echo "$row" | cut -d: -f2-)
      case "$body" in
        *"<!--"*) continue ;;   # 注释里的撇号无所谓
      esac
      echo "  裸撇号 $row"
    done > /tmp/i18n_apos.$$ 2>/dev/null
    if [ -s /tmp/i18n_apos.$$ ]; then
      bad=1
      cat /tmp/i18n_apos.$$
    fi
    rm -f /tmp/i18n_apos.$$
  done
  if [ "$bad" -eq 0 ]; then
    echo "  ✓ 通过（英文资源里的撇号均已转义）"
  else
    hit
    echo "  建议修法：把裸 ' 改成 \\'，只改 values-en/，别动 values/（中文无需转义）。"
  fi
}

# ---------------------------------------------------------------- 2. Kotlin %1$
check_kotlin_format() {
  echo "[2/4] Kotlin 源码不得出现 %1\$d / %1\$s（\$ 被当字符串模板，编译直接失败）"
  bad=0
  # 只扫 Kotlin 源码：XML 资源里 %1$d 是正确写法，res/ 下的命中一律算误报。
  # build/ 已在目录选择时排除。
  kt_files=$(find app/src/main app/src/test -name '*.kt' 2>/dev/null || true)
  if [ -z "$kt_files" ]; then
    echo "  跳过（找不到 .kt 源文件）"
    return
  fi
  raw=$(echo "$kt_files" | xargs grep -Hn '%1\$' 2>/dev/null || true)
  # 整行注释过滤：KDoc/行注释里写 %1$d 不会编译失败，属误报。
  # 判据只有一层：把 "路径:行号:" 前缀剥掉、去掉行首空白后，以 // 、/* 、* 开头的整行视为注释行。
  # 限制（有意为之：不写块注释状态机，避免误伤真实代码）：
  #   - 行尾注释不识别：`val s = "%1$d" // xxx` 这类行仍算命中（它本来就该算命中）；
  #   - 块注释里不以 * 开头的续行（例如注释内 `   %1$d 举例`）仍算命中，因为整行判据只看行首；
  #   - 字符串续行恰好以 * 或 // 开头会被误放行，Kotlin 里极罕见，宁可漏放不误伤。
  filter_kt_hits() {
    awk -v mode="$1" '
      { t = $0
        if (t ~ /^[^:]*:[0-9]+:/) sub(/^[^:]*:[0-9]+:/, "", t)
        sub(/^[ \t]+/, "", t)
        isc = (substr(t, 1, 2) == "//" || substr(t, 1, 2) == "/*" || substr(t, 1, 1) == "*")
        if (mode == "hits") { if (!isc) print }
        else { if (isc) n++ } }
      END { if (mode != "hits") print n + 0 }'
  }
  hits=""
  n_comment=0
  if [ -n "$raw" ]; then
    hits=$(printf '%s\n' "$raw" | filter_kt_hits hits)
    n_comment=$(printf '%s\n' "$raw" | filter_kt_hits count)
  fi
  if [ -n "$hits" ]; then
    bad=1
    echo "$hits" | head -20 | while IFS= read -r row; do echo "  $row"; done
    n=$(printf '%s\n' "$hits" | grep -c . || true)
    [ "$n" -gt 20 ] && echo "  …（共 $n 处，只列前 20）"
    [ "$n_comment" -gt 0 ] && echo "  （另有 $n_comment 处仅出现在注释中，已跳过）"
  fi
  if [ "$bad" -eq 0 ]; then
    if [ "$n_comment" -gt 0 ]; then
      echo "  ✓ 通过（Kotlin 侧格式化参数用 %d/%s，未出现 \$ 形式；另有 $n_comment 处仅出现在注释中，已跳过）"
    else
      echo "  ✓ 通过（Kotlin 侧格式化参数用 %d/%s，未出现 \$ 形式）"
    fi
  else
    hit
    echo "  建议修法：Kotlin 字符串里用 %d / %s；XML 资源里才用 %1\$d / %1\$s。"
  fi
}

# ---------------------------------------------------------------- 3. 单侧缺键
# 与 tolvik-static-check 的键集差不同：这里只回答「本次新增的键翻了吗」，
# 因此按 git 改动的 values/ 文件反查英文侧有没有同名键。
check_new_keys() {
  echo "[3/4] 新增用户可见文案是否同步补了英文版"
  if [ ! -d "$EN" ]; then
    echo "  跳过（找不到 values-en/）"
    return
  fi
  changed=$(git status --porcelain 2>/dev/null | awk '{print $NF}' | grep '^app/src/main/res/values/.*\.xml$' || true)
  if [ -z "$changed" ]; then
    echo "  ✓ 通过（无改动的 values/ 资源文件）"
    return
  fi
  bad=0
  for f in $changed; do
    [ -f "$f" ] || continue
    base=$(basename "$f")
    # 新键 = 本文件里 name="..." 且不在英文同名/任一英文文件中出现
    for k in $(grep -o 'name="[^"]*"' "$f" 2>/dev/null | sed 's/name="//;s/"$//' | sort -u); do
      if ! grep -qh "name=\"$k\"" $EN/strings*.xml 2>/dev/null; then
        bad=1
        echo "  $base 的键 $k 在 values-en/ 里不存在（英文模式会漏翻）"
      fi
    done
  done
  if [ "$bad" -eq 0 ]; then
    echo "  ✓ 通过（改动的 values/ 键在英文侧均有对应）"
  else
    hit
    echo "  建议修法：新键补到 values-en/strings_xxx.xml（约定：新文案单独建分片，别改 strings.xml）。"
  fi
}

# ---------------------------------------------------------------- 4. 英文残留中文
check_cjk_in_en() {
  echo "[4/4] values-en 文案不得残留中文字符（英文用户会看到未翻译文本）"
  # 不使用 grep 的 [一-龥] 字符范围：在 POSIX/C locale 中，字符范围会按
  # 当前排序规则展开，可能把普通 ASCII 英文整行误报。用 Python 按 Unicode
  # 码点检测汉字与 CJK 标点，并解析 XML，跳过注释。
  if ! command -v python3 >/dev/null 2>&1; then
    echo "  无法检查：需要 python3 解析 Android XML 与 Unicode 字符"
    hit
    return
  fi
  hits=$(python3 - "$EN" <<'PY'
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

root = Path(sys.argv[1])
ranges = (
    (0x3000, 0x303F),  # CJK symbols and punctuation
    (0x3400, 0x4DBF),  # CJK unified ideographs extension A
    (0x4E00, 0x9FFF),  # CJK unified ideographs
    (0xF900, 0xFAFF),  # CJK compatibility ideographs
    (0x20000, 0x2FA1F),  # supplementary ideographs and compatibility forms
)

def is_cjk(char):
    point = ord(char)
    return any(start <= point <= end for start, end in ranges)

found = []
for path in sorted(root.glob("strings*.xml")):
    try:
        document = ET.parse(path)
    except ET.ParseError as error:
        print(f"XML 解析失败 {path}: {error}", file=sys.stderr)
        sys.exit(2)
    for element in document.getroot().iter():
        if element.tag not in ("string", "item"):
            continue
        name = element.attrib.get("name", "(array item)")
        # The language selector intentionally shows each language's native name.
        if name in ("appearance_language_zh", "language_zh", "appearance_language_en", "language_en"):
            continue
        value = "".join(element.itertext())
        chars = "".join(sorted(set(char for char in value if is_cjk(char))))
        if chars:
            found.append(f"  含中文 {path}:{name} 字符={chars!r} 文案={value[:160]!r}")

print("\n".join(found))
PY
  )
  python_status=$?
  if [ "$python_status" -ne 0 ]; then
    hit
    echo "  检查器执行失败（退出码 $python_status）"
  elif [ -n "$hits" ]; then
    hit
    printf '%s\n' "$hits"
    echo "  建议修法：确认是漏翻还是刻意保留；英文资源中的语言自称已按规则豁免。"
  else
    echo "  ✓ 通过（英文资源无中文字面量；语言自称按规则豁免）"
  fi
}

# ---------------------------------------------------------------- main
check_apostrophe
check_kotlin_format
check_new_keys
check_cjk_in_en

echo
if [ "$FAILED" -eq 0 ]; then
  echo "i18n 自查通过（撇号转义 / Kotlin 格式串 / 英文缺键 / 英文残留中文）。"
  exit 0
else
  echo "有命中项，见上。是否现在修由用户确认。"
  exit 1
fi
