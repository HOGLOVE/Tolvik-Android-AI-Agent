#!/usr/bin/env python3
"""粗校验 Kotlin 文件中「用到但未 import」的顶层符号（只读，不发包）。

用途：拆分/搬移 Compose 文件后，手工挑 import 极容易漏（尤其 Offset/Path/Stroke
这类只作为构造函数参数出现的符号），本脚本把它们捞出来当编译前的第一道筛子。

判定方式：
  1. 收集白名单：同文件 import 的最后一节符号、同包内其它文件的顶层声明、Kotlin 关键字与基础类型。
  2. 扫描正文里所有「首字母大写 + 后面不紧跟 .」的标识符。
  3. 去掉白名单后剩下的即「疑似未 import」——只是提示，不是编译结论。

用法: python3 tools/check-imports.py app/src/main/java/com/mobileagent/ui/settings/screens/TokenStatsParts.kt
"""
import os
import re
import sys

KOTLIN_BUILTINS = {
    'String', 'Int', 'Long', 'Double', 'Float', 'Boolean', 'Char', 'Byte', 'Short',
    'Unit', 'Any', 'Nothing', 'List', 'Map', 'Set', 'MutableList', 'MutableMap',
    'Array', 'Pair', 'Triple', 'Result', 'Exception', 'Throwable', 'Regex',
    'IntArray', 'LongArray', 'DoubleArray', 'BooleanArray', 'StringBuilder',
    'Number', 'Comparable', 'Iterable', 'Sequence', 'Lazy', 'Enum', 'Suppress',
}

KEYWORDS = {
    'I', 'TODO', 'OK', 'LOG', 'CPU', 'AI', 'JSON', 'HTTP', 'URL', 'APK', 'DB', 'UI',
    'OptIn', 'OptInRequiresApi', 'Suppress', 'JvmStatic', 'Deprecated', 'JvmField',
}

# 只在委托/运算符/DSL 里隐式生效、正文里根本不会出现符号名的 import：
# 删掉它们编译会报「Property delegate must have a getValue(..)」这类离奇错误。
IMPLICIT_ONLY = {
    'import androidx.compose.runtime.getValue',
    'import androidx.compose.runtime.setValue',
    'import androidx.compose.runtime.produceState',
    'import kotlin.properties.Delegates',
    'import androidx.compose.foundation.layout.PaddingValues',
}


def implicit_needed(body):
    """按正文特征推断哪些隐式 import 必须保留。"""
    need = set()
    # by remember { mutableStateOf(...) } / by mutableStateOf(...) / by lazy
    if re.search(r'\bby\s+(?:remember\s*\{|remember\b|mutableStateOf|mutableIntStateOf|'
                 r'mutableLongStateOf|mutableFloatStateOf|derivedStateOf)', body):
        need.add('getValue')
        need.add('setValue')
    return need


def top_level_decls(path):
    """抓同包其它文件的顶层 fun / val / class / object 名。"""
    names = set()
    pat = re.compile(
        r'^(?:@\w+(?:\([^)]*\))?\s*)*'
        r'(?:internal |private |public |inline |suspend |data |sealed |abstract |open |enum |annotation |const |lateinit |override |operator |tailrec |infix |external )*'
        r'(fun|val|var|class|object|interface|typealias)\s+'
        r'(?:<[^>]*>\s*)?'
        r'([A-Za-z_]\w*)'
    )
    for line in open(path, encoding='utf-8'):
        m = pat.match(line)
        if m and line[:1] not in (' ', '\t'):
            names.add(m.group(2))
    return names


def check(path):
    text = open(path, encoding='utf-8').read()
    lines = text.split('\n')

    imported = set()
    for line in lines:
        if line.startswith('import '):
            tail = line.split()[-1]
            if tail.endswith('.*'):
                imported.add('*')
            else:
                imported.add(tail.split('.')[-1])

    pkgdir = os.path.dirname(path)
    siblings = set()
    for name in os.listdir(pkgdir):
        if name.endswith('.kt') and os.path.join(pkgdir, name) != path:
            siblings |= top_level_decls(os.path.join(pkgdir, name))

    if '*' in imported:
        print(f'{path}: 含星号 import，跳过')
        return 0

    # 本文件自身的顶层声明（含嵌套 fun/val/class）也在白名单里
    local = top_level_decls(path)
    local |= set(re.findall(r'^\s*(?:private |internal |public )?(?:inline |suspend |data |sealed )*'
                            r'(?:fun|val|var|class|object|interface)\s+([A-Za-z_]\w*)', text, re.M))

    body = '\n'.join(l for l in lines if not l.startswith('import ') and not l.startswith('package '))
    # 剔除字符串字面量与注释，否则 'HH:mm:ss' 或注释里的单词会被当成符号
    body = re.sub(r'"(?:\\.|[^"\\])*"', '""', body)
    body = re.sub(r'/\*.*?\*/', '', body, flags=re.S)
    body = re.sub(r'//[^\n]*', '', body)

    used = set(re.findall(r'(?<![\w.])([A-Z]\w*)\b(?!\s*\.)', body))

    unknown = sorted(
        s for s in used
        if s not in imported and s not in siblings and s not in local
        and s not in KOTLIN_BUILTINS and s not in KEYWORDS
    )
    if unknown:
        print(f'{path}: 疑似缺少 import -> {", ".join(unknown)}')
        return 1

    missing_implicit = implicit_needed(body) - imported
    if missing_implicit:
        print(f'{path}: 缺少隐式 import -> {", ".join(sorted(missing_implicit))}')
        return 1

    print(f'{path}: 通过（{len(imported)} 个 import）')
    return 0


if __name__ == '__main__':
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(2)
    sys.exit(max(check(p) for p in sys.argv[1:]))
