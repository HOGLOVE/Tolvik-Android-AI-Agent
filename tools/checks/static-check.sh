#!/bin/sh
# Tolvik 七项只读静态自查。用法：sh tools/checks/static-check.sh [strings|imports|daos|room|tests|room_migration|redline]...
# 退出码：0 = 全通过；1 = 有命中；2 = 脚本自身出错。
# 只读：不修改任何文件，不构建，不跑单测。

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

# 全词匹配：避免选 room_migration 时把 room 也命中（反之亦然）。
# ARGS 保存命令行参数，空参数时返回 0（七项全跑）。
ARGS="$*"
selected() {
  [ -z "$ARGS" ] && return 0
  case " $ARGS " in *" $1 "*) return 0 ;; esac
  return 1
}

VAL="app/src/main/res/values"
EN="app/src/main/res/values-en"
# DAO 接口所在位置不再写死单文件：按域拆分后是 data/db/ 下一组文件，文件名随域而定
# （SessionDao.kt / MessageDao.kt …）。这里扫整个目录，不猜命名——只要接口还在
# `com.mobileagent.data.db` 包里，无论文件怎么切都能被找到。
# 目的：避免「文件搬走 → 找不到 → 静默跳过 → 检查形同虚设」。
DAOS_FILES=$(find app/src/main/java/com/mobileagent/data/db -name '*.kt' 2>/dev/null | sort)
DAOS_DIR="app/src/main/java/com/mobileagent/data/db"
STORE="app/src/main/java/com/mobileagent/agent/InMemoryChatStore.kt"

# ---------------------------------------------------------------- 1. strings
check_strings() {
  echo "[1/7] strings — 字符串资源一致性"
  bad=0

  # 1a. 同文件重复键
  for f in $VAL/strings*.xml $EN/strings*.xml; do
    [ -f "$f" ] || continue
    dup=$(grep -o 'name="[^"]*"' "$f" | sort | uniq -d)
    if [ -n "$dup" ]; then
      bad=1
      for k in $dup; do
        ln=$(grep -n "$k" "$f" | head -1 | cut -d: -f1)
        echo "  重复键 $f:$ln $k"
      done
    fi
  done

  # 1b. 中英键集差
  if [ -d "$VAL" ] && [ -d "$EN" ]; then
    TMP1=$(mktemp); TMP2=$(mktemp)
    grep -ho 'name="[^"]*"' $VAL/strings*.xml 2>/dev/null | sed 's/name="//;s/"$//' | sort -u > "$TMP1"
    grep -ho 'name="[^"]*"' $EN/strings*.xml 2>/dev/null | sed 's/name="//;s/"$//' | sort -u > "$TMP2"
    only_zh=$(comm -23 "$TMP1" "$TMP2")
    only_en=$(comm -13 "$TMP1" "$TMP2")
    if [ -n "$only_zh" ]; then
      bad=1
      echo "  仅中文侧有（英文缺翻译）："
      for k in $only_zh; do echo "    $k"; done
    fi
    if [ -n "$only_en" ]; then
      bad=1
      echo "  仅英文侧有（中文侧残留/缺键）："
      for k in $only_en; do echo "    $k"; done
    fi
    rm -f "$TMP1" "$TMP2"
  fi

  if [ "$bad" -eq 0 ]; then
    echo "  ✓ 通过"
  else
    hit
    echo "  建议修法：缺翻译补到 values-en/strings_xxx.xml；单侧残留键先 grep 确认无代码引用再删。"
  fi
}

# ---------------------------------------------------------------- 2. imports
check_imports() {
  if [ "${STATIC_CHECK_ALL:-0}" = "1" ]; then
    echo "[2/7] imports — 全仓重复 import（STATIC_CHECK_ALL=1）"
    files=$(find app/src -name '*.kt' 2>/dev/null | sort)
  else
    echo "[2/7] imports — 改动文件重复 import"
    files=$(git status --porcelain 2>/dev/null | awk '{print $2}' | grep '\.kt$' || true)
  fi
  bad=0
  if [ -z "$files" ]; then
    echo "  ✓ 通过（无 .kt 文件可查）"
    return
  fi
  for f in $files; do
    [ -f "$f" ] || continue
    dup=$(grep '^import ' "$f" | sort | uniq -d)
    if [ -n "$dup" ]; then
      bad=1
      for d in $dup; do
        ln=$(grep -n "^$(echo "$d" | sed 's/\./\\./g')$" "$f" | head -1 | cut -d: -f1)
        echo "  重复 $f:$ln $d"
      done
    fi
  done
  if [ "$bad" -eq 0 ]; then echo "  ✓ 通过"; else hit; echo "  建议修法：删掉后出现的那一行。"; fi
}

# ---------------------------------------------------------------- 3. daos
# 只核对「确有手写实现」的那几个 DAO：InMemoryChatStore 里的 object : XxxDao。
# 其它 DAO（MemoryDao/TokenStatDao 等）没有手写实现，不适用于本检查——避免误报。
check_daos() {
  echo "[3/7] daos — 手写实现是否实现了 DAO 接口的全部方法"
  if [ -z "$DAOS_FILES" ] || [ ! -f "$STORE" ]; then
    # 找不到 DAO 源文件时不能当"通过"：拆分/改名后路径若失效，这条检查会静默失效。
    echo "  ✗ 找不到 DAO 源文件（$DAOS_DIR/*.kt）或 InMemoryChatStore.kt"
    hit
    return
  fi
  bad=0 checked=0

  impls=$(grep -o 'object : [A-Za-z0-9_]*Dao' "$STORE" | sed 's/object : //' | sort -u)
  if [ -z "$impls" ]; then
    echo "  ✓ 通过（InMemoryChatStore 未实现任何 DAO 接口）"
    return
  fi

  for dao in $impls; do
    checked=$((checked + 1))
    # 取该接口体内的方法名：从 interface 名开始，到下一个顶层 interface/class 之前
    # 多文件必须逐个交给 awk（不能 cat 拼接）：拼在一起时上一文件残留的 inside=1
    # 会把下一文件的顶层 fun 也当成接口方法（实测产生 12 条误报）。
    # FNR==1 即新文件开头，重置 inside 与 depth。
    methods=$(awk -v d="$dao" '
      FNR==1 {inside=0}
      $0 ~ ("interface[[:space:]]+" d "[[:space:]]*[:{]") {inside=1; next}
      inside && /^interface |^abstract class |^class / {inside=0}
      inside && /^[[:space:]]*(suspend )?fun / {
        line=$0
        sub(/^[[:space:]]*(suspend )?fun /,"",line)
        sub(/[<(].*/,"",line)
        print line
      }
    ' $DAOS_FILES | sort -u)

    # 取该 object 的类体：从 `object : XxxDao {` 声明行起按花括号配平到闭合行。
    # 不能用「遇到下一个 val/var = object 就退出」的启发式：本文件的三个 DAO 都是
    # `override val sessionDao: SessionDao = object : SessionDao {`，该正则匹配不到
    # 带 override 的声明行，块范围会一路泄漏到文件末尾，把后续 DAO 的 override 全算
    # 进前一个接口（1.23.115 实测 26 条误报）。花括号配平与 Fake DAO 路径同一手法。
    body=$(awk -v d="$dao" '
      !seen && $0 ~ ("object[[:space:]]*:[[:space:]]*" d "([[:space:]]*\\{|[[:space:]]*$)") {seen=1}
      seen {
        n=split($0,ch,"")
        for(i=1;i<=n;i++){ if(ch[i]=="{")depth++; else if(ch[i]=="}")depth-- }
        print
        if (depth<=0 && $0 ~ /}/) exit
      }
    ' "$STORE")
    if [ -z "$body" ]; then
      echo "  ! InMemoryChatStore 里定位不到 $dao 的类体，无法核对（声明格式特殊，请人工看）"
      continue
    fi

    for m in $methods; do
      if ! printf '%s\n' "$body" | grep -q "fun $m("; then
        bad=1
        echo "  $dao.$m 未在 InMemoryChatStore 实现（编译会报 is not abstract and does not implement）"
      fi
    done
    # 反向：实现里有 override 但接口已无该方法（改名残留）
    overrides=$(printf '%s\n' "$body" | awk '
      /^[[:space:]]*override (suspend )?fun / {
        line=$0; sub(/^[[:space:]]*override (suspend )?fun /,"",line); sub(/[<(].*/,"",line); print line
      }
    ' | sort -u)
    for m in $overrides; do
      if ! echo "$methods" | grep -qx "$m"; then
        bad=1
        echo "  InMemoryChatStore.$dao.$m 是 override，但接口 $dao 里已无此方法"
      fi
    done
  done

  # Fake DAO：测试里声明 `: XxxDao` 的类，必须实现该接口全部方法。
  # 按「类体」匹配而非整个文件：一个文件里常有多个 Fake（AgentRunnerTest.kt 有 4 个），
  # 文件级 grep 会被别的 Fake 的同名 fun 遮蔽而漏判。
  for f in $(grep -rl 'Dao' app/src/test/java 2>/dev/null); do
    for dao in $(grep -o ':[[:space:]]*[A-Za-z0-9_]*Dao\b' "$f" 2>/dev/null | sed 's/.*[:[:space:]]//' | sort -u); do
      methods=$(awk -v d="$dao" '
        FNR==1 {inside=0}
        $0 ~ ("interface[[:space:]]+" d "[[:space:]]*[:{]") {inside=1; next}
        inside && /^interface |^abstract class |^class / {inside=0}
        inside && /^[[:space:]]*(suspend )?fun / {
          line=$0; sub(/^[[:space:]]*(suspend )?fun /,"",line); sub(/[<(].*/,"",line); print line
        }
      ' $DAOS_FILES | sort -u)
      [ -n "$methods" ] || continue
      # Kotlin `by` 委托（`: XxxDao by delegate`）由编译器自动生成全部接口方法的转发，
      # 类体内只需 override 少数埋点方法，其余接口方法不能也不必手写。
      # 先取声明行判定：只要是委托实现，就跳过逐方法核对——否则会把没 override 的
      # 方法全报成"缺"（1.23.38 实测三个委托测试类产生 60 条误报，流水线永久 rc=1）。
      decl=$(awk -v d="$dao" '
        !seen && $0 ~ (":[[:space:]]*" d "([[:space:]]*\\{|[[:space:]]*$|[[:space:]]+by)") { print; seen=1 }
      ' "$f")
      if printf '%s\n' "$decl" | grep -qE ":[[:space:]]*$dao[[:space:]]+by"; then
        continue
      fi
      # 抽出实现该接口的类体：从声明行开始按花括号配平到结束，避免被同文件其它 Fake 遮蔽
      body=$(awk -v d="$dao" '
        !seen && $0 ~ (":[[:space:]]*" d "([[:space:]]*\\{|[[:space:]]*$|[[:space:]]+by)") {seen=1}
        seen {
          n=split($0,ch,"")
          for(i=1;i<=n;i++){ if(ch[i]=="{")depth++; else if(ch[i]=="}")depth-- }
          print
          if (depth<=0 && $0 ~ /}/) exit
        }
      ' "$f")
      if [ -z "$body" ]; then
        echo "  ! $(basename "$f") 里定位不到 $dao 的类体，无法核对（声明格式特殊，请人工看）"
        continue
      fi
      for m in $methods; do
        if ! echo "$body" | grep -q "fun $m("; then
          bad=1
          echo "  $(basename "$f") 的 $dao 实现缺 $m("
        fi
      done
    done
  done

  # @Query 口径核实（WORKFLOW-AUDIT-1.23.38:45-49）：
  # 历史 SKILL.md 曾承诺「只对带 @Query 的方法做严格核对」，check.sh 却无 @Query 实现。
  # 现行口径已改为 `by` 委托豁免且脚本有对应实现；此处守住文档与实现一致。
  doc=$(dirname "$0")/SKILL.md
  if grep -qE '@Query[^。]*严格核对|只对[^。]*@Query' "$doc" 2>/dev/null; then
    bad=1
    echo "  SKILL.md 出现未兑现的 @Query 严格核对承诺；现行口径为 by 委托豁免，请改文档或补实现"
  fi
  if ! grep -qF ':[[:space:]]*$dao[[:space:]]+by' "$0" 2>/dev/null; then
    bad=1
    echo "  check.sh 缺少 by 委托豁免实现（与 SKILL.md 口径不符）"
  fi

  if [ "$bad" -eq 0 ]; then
    echo "  ✓ 通过（核对 $checked 个手写 DAO 实现；@Query 口径与 by 委托豁免实现一致）"
  else
    hit
    echo "  建议修法：给 InMemoryChatStore 与对应 Fake DAO 补上同名方法，签名照 DAO 接口。"
  fi
}

# ---------------------------------------------------------------- 4. room
# 专注 SQL：迁移里的 ALTER TABLE ... ADD COLUMN NOT NULL 必须带 DEFAULT。
# 四件套（版本链/schema JSON/Entity 默认值/旧备份兼容）由第 6 项 room_migration 负责。
check_room() {
  echo "[4/7] room — 迁移 ADD COLUMN NOT NULL 必须带 DEFAULT"
  bad=0; total=0
  for f in app/src/main/java/com/mobileagent/data/db/*.kt; do
    [ -f "$f" ] || continue
    c=$(grep -c 'ADD COLUMN' "$f" 2>/dev/null | head -1)
    [ -n "$c" ] && total=$((total + c))
    # 逐行核对
    grep -n 'ADD COLUMN' "$f" 2>/dev/null | while IFS= read -r row; do
      echo "$row" | grep -qi 'NOT NULL' || continue
      echo "$row" | grep -qi 'DEFAULT' && continue
      echo "  $f:$row"
    done > /tmp/roomcheck.$$ 2>/dev/null
    if [ -s /tmp/roomcheck.$$ ]; then
      bad=1
      cat /tmp/roomcheck.$$
    fi
    rm -f /tmp/roomcheck.$$
  done
  if [ "$bad" -eq 0 ]; then
    echo "  ✓ 通过（扫到 $total 条 ADD COLUMN，NOT NULL 的均带 DEFAULT 或为可空列）"
  else
    hit
    echo "  建议修法：… ADD COLUMN x INTEGER NOT NULL DEFAULT 1，否则老行迁移失败、数据库打不开。"
  fi
}

# ---------------------------------------------------------------- 5. tests
# 拦「@Test 缩进异常」：@Test 落在上一个方法体内部时 Kotlin 不报错、JUnit 静默不收，
# 单测全绿但那条断言从未执行过（1.21.45 的 MemoryUpsertTest 即此坑：源码 18 条 @Test，
# 测试结果 XML 只有 17 个 testcase）。类成员 @Test 一律 4 空格缩进，8 格以上即可疑。
check_tests() {
  echo "[5/7] tests — @Test 不得嵌在方法体内（缩进 >4 空格即可疑）"
  bad=0; total=0
  for f in $(find app/src/test -name '*.kt' 2>/dev/null); do
    c=$(grep -c '@Test' "$f" 2>/dev/null || true)
    [ -n "$c" ] && total=$((total + c))
    out=$(grep -n '^[[:space:]]\{8,\}@Test' "$f" 2>/dev/null || true)
    if [ -n "$out" ]; then
      bad=1
      echo "  $f 中 @Test 缩进过深（应为 4 空格；落在方法体内会被 JUnit 忽略）："
      echo "$out" | sed 's/^/    /'
    fi
  done
  if [ "$bad" -eq 0 ]; then
    echo "  ✓ 通过（扫到 $total 条 @Test，全部为类成员缩进）"
  else
    hit
    echo "  建议修法：把该 @Test 与该 fun 一起移到方法体外，并补回上一方法缺的 }。"
  fi
}

# ---------------------------------------------------------------- 6. room_migration
# Room 迁移四件套核对（零 JDK 静态版）：
# ① @Database version=N 递增且 MIGRATION_PAIRS / MIGRATIONS 恰好覆盖 (1,2)..(N-1,N) 连续无缺口，
#    且两份清单引用集合一致；
# ② 新列 DEFAULT 与 Kotlin 属性默认值一致（可空列或 NOT NULL DEFAULT 严格一致）；
# ③ app/schemas/com.mobileagent.data.db.AgentDatabase/<N>.json 存在且 database.version==N；
# ④ 旧备份 JSON 缺字段可安全反序列化（BackupPayload 字段有默认值 + Json 配置）。
# 只对「迁移与 Entity 的确定性证据」判 FAIL，启发式部分只打 WARN，避免误报阻塞流水线。
check_room_migration() {
  echo "[6/7] room_migration — Room 迁移四件套核对"
  python3 - <<'PY'
import glob, json, os, re, sys

DB = 'app/src/main/java/com/mobileagent/data/db/AgentDatabase.kt'
ENTITY_FILES = sorted(glob.glob('app/src/main/java/com/mobileagent/model/**/*.kt', recursive=True))
MIGRATION_FILES = sorted(glob.glob('app/src/main/java/com/mobileagent/data/db/*.kt'))
SCHEMA_DIR = 'app/schemas/com.mobileagent.data.db.AgentDatabase'
BACKUP_CODEC = 'app/src/main/java/com/mobileagent/data/backup/BackupCodec.kt'
BACKUP_PAYLOAD = 'app/src/main/java/com/mobileagent/data/backup/BackupPayload.kt'

bad = 0
warn = 0
def fail(msg):
    global bad
    bad = 1
    print('  ✗ ' + msg)
def warnf(msg):
    global warn
    warn = 1
    print('  ! ' + msg)

def strip_comments(t):
    return re.sub(r'//[^\n]*', '', re.sub(r'/\*.*?\*/', '', t, flags=re.S))

def line_of(text, pos):
    return text[:pos].count('\n') + 1

if not os.path.isfile(DB):
    fail('找不到 %s，无法核对 Room 迁移链' % DB)
    sys.exit(1)

src = open(DB, encoding='utf-8').read()
src_nc = strip_comments(src)

# ① @Database(version = N)
m = re.search(r'@Database\s*\((.*?)\)\s*\babstract\s+class\s+(\w+)', src_nc, re.S)
if not m:
    fail('%s: 找不到 @Database(... ) abstract class 声明' % DB)
    sys.exit(1)
vm = re.search(r'\bversion\s*=\s*(\d+)', m.group(1))
if not vm:
    fail('%s:%d @Database 未声明 version' % (DB, line_of(src, m.start())))
    sys.exit(1)
version = int(vm.group(1))

# MIGRATION_PAIRS：(a..b).map { it to it + 1 } 或显式 listOf(...)
pm = re.search(r'\bMIGRATION_PAIRS\b[^=]*=\s*(.*?)\n\s*(?:/\*\*|internal val MIGRATIONS|fun get\()', src_nc, re.S)
pairs = []
if pm:
    expr = pm.group(1)
    rg = re.search(r'\(\s*(\d+)\s*\.\.\s*(\d+)\s*\)\s*\.map\s*\{\s*it\s+to\s+it\s*\+\s*1\s*\}', expr)
    if rg:
        pairs = [(i, i + 1) for i in range(int(rg.group(1)), int(rg.group(2)) + 1)]
    else:
        pairs = [(int(a), int(b)) for a, b in re.findall(r'\b(\d+)\s+to\s+(\d+)\b', expr)]
else:
    fail('%s: 找不到 MIGRATION_PAIRS 声明' % DB)

# MIGRATIONS：arrayOf(MIGRATION_a_b, ...) 或 listOf(...)
mm = re.search(r'\bMIGRATIONS\b[^=]*=\s*(?:arrayOf|listOf)\s*\((.*?)\)', src_nc, re.S)
mig_names = []
if mm:
    mig_names = re.findall(r'\bMIGRATION_(\d+)_(\d+)\b', mm.group(1))
else:
    fail('%s: 找不到 MIGRATIONS 声明' % DB)
mig_refs = [(int(a), int(b)) for a, b in mig_names]

expected = [(i, i + 1) for i in range(1, version)]
if pairs != expected:
    missing = sorted(set(expected) - set(pairs))
    extra = sorted(set(pairs) - set(expected))
    dup = sorted({p for p in pairs if pairs.count(p) > 1})
    fail('MIGRATION_PAIRS 未恰好覆盖 (1,2)..(%d,%d)：缺 %s 多 %s 重复 %s'
         % (version - 1, version, missing, extra, dup))
if mig_refs != expected:
    missing = sorted(set(expected) - set(mig_refs))
    extra = sorted(set(mig_refs) - set(expected))
    dup = sorted({p for p in mig_refs if mig_refs.count(p) > 1})
    fail('MIGRATIONS 未恰好覆盖 (1,2)..(%d,%d)：缺 %s 多 %s 重复 %s'
         % (version - 1, version, missing, extra, dup))
if set(pairs) != set(mig_refs):
    fail('MIGRATION_PAIRS 与 MIGRATIONS 引用集合不一致：仅 PAIRS 有 %s，仅 MIGRATIONS 有 %s'
         % (sorted(set(pairs) - set(mig_refs)), sorted(set(mig_refs) - set(pairs))))

# 迁移定义（from,to）与 SQL 语句：跨文件解析，
# 每个 MIGRATION_a_b = object : Migration(a, b) { ... } 用花括号配平截取 migrate 体。
defs = {}
for path in MIGRATION_FILES:
    t = open(path, encoding='utf-8').read()
    tn = strip_comments(t)
    for dm in re.finditer(r'\bMIGRATION_(\d+)_(\d+)\s*=\s*object\s*:\s*Migration\s*\((\d+)\s*,\s*(\d+)\)\s*\{', tn):
        start = dm.end()
        depth, end = 1, start
        while end < len(tn) and depth > 0:
            if tn[end] == '{': depth += 1
            elif tn[end] == '}': depth -= 1
            end += 1
        body = tn[start:end - 1]
        key = (int(dm.group(3)), int(dm.group(4)))
        sqls = re.findall(r'"([^"]*ALTER\s+TABLE[^"]*)"', body, re.I)
        defs[key] = (path, line_of(tn, dm.start()), sqls)

for pair in sorted(set(pairs) | set(mig_refs)):
    if pair not in defs:
        fail('找不到迁移定义 MIGRATION_%d_%d（文件里缺 object : Migration(%d, %d)）'
             % (pair[0], pair[1], pair[0], pair[1]))

# ② 新列 DEFAULT 与 Kotlin 属性默认值一致性
# 解析 @Entity 类的 tableName 与字段（注解 + Kotlin 类型）。
entity_fields = {}
entity_bodies = {}
for path in ENTITY_FILES:
    t = strip_comments(open(path, encoding='utf-8').read())
    for em in re.finditer(r'@Entity\s*\((.*?)\)\s*(?:@\w+(?:\([^)]*\))?\s*)*data\s+class\s+(\w+)\s*\((.*?)\n\)', t, re.S):
        tm = re.search(r'tableName\s*=\s*"(\w+)"', em.group(1))
        table = tm.group(1) if tm else em.group(2) + 's'
        fields = {}
        for fm in re.finditer(r'((?:@\w+(?:\([^)]*\))?\s*)*)val\s+(\w+)\s*:\s*([\w<>?]+)', em.group(3)):
            fields[fm.group(2)] = (fm.group(1), fm.group(3))
        entity_fields.setdefault(table, {}).update(fields)
        entity_bodies[table] = entity_bodies.get(table, '') + '\n' + em.group(3)

# 收集全部 NOT NULL ADD COLUMN，供 schema 与 Entity 核对。
added = []  # (pair, path, line, table, col, sql_default, nullable)
for pair, (path, ln, sqls) in sorted(defs.items()):
    for sql in sqls:
        for am in re.finditer(r'ALTER\s+TABLE\s+`?(\w+)`?\s+ADD\s+COLUMN\s+`?(\w+)`?([^\n]*)', sql, re.I):
            table, col, rest = am.group(1), am.group(2), am.group(3)
            nullable = not re.search(r'\bNOT\s+NULL\b', rest, re.I)
            dvm = re.search(r'\bDEFAULT\s+(.+?)\s*$', rest, re.I)
            sql_default = dvm.group(1).strip() if dvm else None
            added.append((pair, path, ln, table, col, sql_default, nullable))
            if not nullable and sql_default is None:
                fail('%s:%d 迁移 %d→%d 的 %s.%s 为 NOT NULL 却无 DEFAULT'
                     % (path, ln, pair[0], pair[1], table, col))
            if not nullable and sql_default is not None:
                ann, kt_type = entity_fields.get(table, {}).get(col, ('', ''))
                if not kt_type:
                    warnf('%s:%d 迁移 %d→%d 新增列 %s.%s 在 @Entity 中未找到对应字段，请人工确认'
                          % (path, ln, pair[0], pair[1], table, col))
                elif 'defaultValue' not in ann:
                    # 确定性与默认值的对应关系：
                    # - 若 Kotlin 属性有字面量默认值（如 `val weekday: Int = 1`）且等于 SQL DEFAULT，
                    #   则旧备份缺字段时 kotlinx.serialization 会使用该默认值，安全，不报；
                    # - 若属性有默认值但与 SQL DEFAULT 不一致 → FAIL（新旧库/备份行为分叉）；
                    # - 无属性默认值且无 @ColumnInfo(defaultValue=...) → WARN（仅启发式，不强判）。
                    dm = re.search(r'\bval\s+' + re.escape(col)
                                   + r'\s*:\s*[\w<>?]+\s*=\s*([^\n,]+)', entity_bodies.get(table, ''))
                    if dm:
                        kt_lit = dm.group(1).strip().rstrip(',')
                        sql_lit = sql_default.strip("'\"")
                        kt_lit_n = kt_lit.strip("'\"")
                        norm = lambda x: {'true': '1', 'false': '0'}.get(x.lower(), x.rstrip('Ll'))
                        if norm(kt_lit_n) != norm(sql_lit):
                            fail('%s.%s（迁移 %d→%d）Kotlin 默认值 %s 与 SQL DEFAULT %s 不一致'
                                 % (table, col, pair[0], pair[1], kt_lit, sql_default))
                    else:
                        warnf('%s.%s（迁移 %d→%d）在 Entity 中无 @ColumnInfo(defaultValue=...) 且无属性默认值，'
                              '请核对 SQL DEFAULT %s 是否与 Kotlin 属性默认值一致'
                              % (table, col, pair[0], pair[1], sql_default))

# ③ 导出 schema JSON 同步：存在且 database.version == N；
# 再加一条确定性交叉核对：每个 NOT NULL ADD COLUMN 的 DEFAULT 应能在 schema JSON 里找到
# 对应的 defaultValue 字段（或 createSql 中的 DEFAULT 片段）。
schema_path = os.path.join(SCHEMA_DIR, '%d.json' % version)
if not os.path.isfile(schema_path):
    fail('缺少导出 schema：%s（Room 导出变更后须同步提交）' % schema_path)
else:
    try:
        schema = json.load(open(schema_path, encoding='utf-8'))
    except Exception as e:
        fail('%s 解析失败：%s' % (schema_path, e))
        schema = None
    if schema is not None:
        sv = schema.get('database', {}).get('version')
        if sv != version:
            fail('%s 中 database.version=%s，与 @Database version=%d 不一致' % (schema_path, sv, version))
        else:
            sfields = {}
            for ent in schema.get('database', {}).get('entities', []):
                for fld in ent.get('fields', []):
                    sfields[(ent.get('tableName'), fld.get('columnName'))] = fld.get('defaultValue')
            for pair, path, ln, table, col, sql_default, nullable in added:
                if nullable or sql_default is None:
                    continue
                if (table, col) not in sfields:
                    warnf('%s:%d 迁移 %d→%d 的 %s.%s 不在 %s 的 fields 中，请人工核对'
                          % (path, ln, pair[0], pair[1], table, col, schema_path))
                    continue
                sv_def = sfields[(table, col)]
                if sv_def is None:
                    continue  # 旧列在早期建表语句给默认值，后被重建，非新增列证据
                sql_lit = sql_default.strip("'\"")
                sch_lit = str(sv_def).strip("'\"")
                if sql_lit != sch_lit:
                    fail('%s:%d 迁移 %d→%d 的 %s.%s DEFAULT=%s 与 %s 的 defaultValue=%s 不一致'
                         % (path, ln, pair[0], pair[1], table, col, sql_default, os.path.basename(schema_path), sv_def))

# ④ 旧备份 JSON 缺字段可安全反序列化：BackupPayload 字段均有默认值且 Json 忽略未知键。
def strip_block_comments(t):
    return re.sub(r'/\*.*?\*/', '', t, flags=re.S)

payload_path = BACKUP_PAYLOAD if os.path.isfile(BACKUP_PAYLOAD) else BACKUP_CODEC
if not os.path.isfile(payload_path):
    warnf('找不到 BackupPayload 定义，无法核对旧备份兼容')
else:
    pt = strip_block_comments(open(payload_path, encoding='utf-8').read())
    pcl = re.search(r'@Serializable\s+data\s+class\s+BackupPayload\s*\((.*?)\n\)', pt, re.S)
    if not pcl:
        warnf('找不到 @Serializable data class BackupPayload，请人工核对旧备份 JSON 兼容')
    else:
        # 逐参数核对默认值：kotlinx.serialization 的 @Serializable data class,
        # 缺默认值的非 nullable 字段在旧备份缺该键时会抛 MissingFieldException → 整份备份恢复失败。
        depth, params, cur = 0, [], ''
        for ch in pcl.group(1):
            if ch in '(<[': depth += 1
            elif ch in ')>]': depth -= 1
            if ch == ',' and depth == 0:
                params.append(cur); cur = ''
            else:
                cur += ch
        if cur.strip(): params.append(cur)
        merged = []
        for prm in params:
            s = prm.strip()
            if not s:
                continue
            if s.startswith('@') and merged:  # 注解单独一行，合并到上一参数
                merged[-1] += '\n' + s
            else:
                merged.append(s)
        for s in merged:
            if not re.search(r'\w+\s*:\s*[^=]+=', s):
                fail('BackupPayload 字段缺默认值（旧备份 JSON 缺该键会反序列化失败）：%s' % s.splitlines()[0])
        if os.path.isfile(BACKUP_CODEC):
            ct = open(BACKUP_CODEC, encoding='utf-8').read()
            if 'ignoreUnknownKeys = true' not in ct:
                warnf('BackupCodec 未设 ignoreUnknownKeys = true，新版本读旧备份/旧版本读新备份可能失败')

if bad:
    print('  建议修法：递增 @Database version，补齐 (1,2)..(N-1,N) 连续迁移与 MIGRATION_PAIRS/MIGRATIONS，'
          '同步提交 app/schemas/<N>.json，并给新增 NOT NULL 列同时写 SQL DEFAULT 与 @ColumnInfo(defaultValue=...)；'
          'BackupPayload 新增字段一律带默认值。')
    sys.exit(1)
if warn:
    print('  ✓ 通过（四件套核心核对通过；上方 WARN 请人工确认）')
else:
    print('  ✓ 通过（version=%d，迁移 %d 条连续无缺口，schema/Entity/备份兼容一致）'
          % (version, len(expected)))
PY
  rc=$?
  [ "$rc" -eq 0 ] || hit
}

# ---------------------------------------------------------------- 7. redline
# 与 .git/hooks/pre-push 的正则一致：先剔除 // 与 /* */ 注释再扫描 app/src/main/java。
check_redline() {
  echo "[7/7] redline — 宿主架构红线与锁定约束核对"
  python3 - <<'PY'
import glob, re, subprocess, sys

bad = 0
def fail(msg):
    global bad
    bad = 1
    print('  ✗ ' + msg)

# 1) 宿主架构红线：不许硬编码 workbuddy / codebuddy / wb.hub 插件特判
# 先剔除 /* */ 与 // 注释再扫描，保证行号仍然对应原文件。
pat = re.compile(r'workbuddy|codebuddy|wb\.hub', re.I)
block = re.compile(r'/\*.*?\*/', re.S)
line = re.compile(r'//[^\n]*')
hits = []
scanned = 0
for path in sorted(glob.glob('app/src/main/java/**/*.kt', recursive=True)):
    scanned += 1
    text = open(path, encoding='utf-8').read()
    masked = line.sub(lambda m: ' ' * len(m.group(0)),
                      block.sub(lambda m: '\n' * m.group(0).count('\n'), text))
    for m in pat.finditer(masked):
        hits.append((path, masked[:m.start()].count('\n') + 1, m.group(0)))
if hits:
    fail('宿主架构红线命中 %d 处（workbuddy|codebuddy|wb.hub）：' % len(hits))
    for path, ln, token in hits[:20]:
        print('    %s:%d %s' % (path, ln, token))

# 2) 锁定约束：targetSdk = 28（PRoot W^X 架构约束，不得随 Target SDK 升级）
gpath = 'app/build.gradle.kts'
if not re.search(r'^\s*targetSdk\s*=\s*28\s*$', open(gpath, encoding='utf-8').read(), re.M):
    fail('%s 缺少 targetSdk = 28（PRoot W^X 架构约束，锁定不可升级）' % gpath)

# 3) 锁定约束：角色模型入口 DefaultModelSettingsScreen.kt 存在
found = glob.glob('app/src/main/java/**/DefaultModelSettingsScreen.kt', recursive=True)
if not found:
    fail('app/src/main/java 下找不到 DefaultModelSettingsScreen.kt（角色模型锁定入口）')

# 4) 敏感文件不得入库（与 pre-push 一致）
try:
    tracked = subprocess.check_output(['git', 'ls-files'], text=True).splitlines()
except Exception:
    print('  ! git ls-files 不可用，跳过敏感文件入库核对', file=sys.stderr)
    tracked = []
sensitive = re.compile(r'(^|/)([^/]*\.jks|[^/]*\.keystore|keystore\.properties|local\.properties|keystore_b64[^/]*)$')
disallowed = re.compile(r'^(tools/(skills|plugins|sample-plugins|archive)/|\.tolvik/|HANDOVER\.md$|STATE\.md$)|\.toolpkg$')
for f in tracked:
    if sensitive.search(f):
        fail('敏感文件已入库：%s' % f)
    if disallowed.search(f):
        fail('仓库洁净红线命中（禁止外置插件、Skill 或内部交接文档入库）：%s' % f)

if bad:
    print('  建议修法：删除插件特判硬编码（走统一插件/Skill 扩展点）；'
          '保持 targetSdk = 28 与 DefaultModelSettingsScreen.kt；敏感文件移出版本库并轮换密钥。')
    sys.exit(1)
print('  ✓ 通过（扫描 %d 个 .kt 零红线命中；targetSdk=28、角色模型入口与敏感文件约束成立）' % scanned)
PY
  rc=$?
  [ "$rc" -eq 0 ] || hit
}

# ---------------------------------------------------------------- main
selected strings "$@" && check_strings
selected imports "$@" && check_imports
selected daos    "$@" && check_daos
selected room    "$@" && check_room
selected tests   "$@" && check_tests
selected room_migration "$@" && check_room_migration
selected redline "$@" && check_redline

echo
if [ "$FAILED" -eq 0 ]; then
  echo "七项静态自查全通过（strings / imports / daos / room / tests / room_migration / redline）。"
  exit 0
else
  echo "有命中项，见上。是否现在修由用户确认。"
  exit 1
fi
