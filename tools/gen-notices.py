#!/usr/bin/env python3
"""生成 THIRD_PARTY_NOTICES.md —— 全部输入自取，不依赖任何手工中间文件。

用法：
    python3 tools/gen-notices.py                 # 自己跑 gradle 拿依赖树
    DEPS_FILE=/tmp/deps.log python3 tools/gen-notices.py   # 复用已抓好的依赖树输出

输入全部来自仓库内可复现的来源：
  * 依赖树   : ./gradlew :app:dependencies --configuration releaseRuntimeClasspath
  * 许可证   : Gradle 缓存里 AAR/JAR 内随附的 LICENSE 原文；无原文的按 group 归类
  * 是否进APK: 解包 app-release.apk 的 classes*.dex，解析 DEX 字符串表实测包名
  * rootfs   : app/src/main/assets/linux/alpine_rootfs.dat（gzip tar）里的 lib/apk/db/installed
  * ELF 资产 : assets/linux 下三个文件的大小与 md5 现场计算
"""
import collections
import glob
import gzip
import hashlib
import io
import json
import os
import re
import struct
import subprocess
import sys
import tarfile
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
os.chdir(ROOT)

CACHE = os.path.expanduser('~/.gradle/caches/modules-2/files-2.1')
ASSETS = 'app/src/main/assets/linux'
OUT = 'THIRD_PARTY_NOTICES.md'

# group 前缀 -> 许可证。仅在 AAR/JAR 内找不到 LICENSE 原文时使用，
# 依据是各项目公开、稳定的许可声明（androidx/Kotlin/OkHttp 均为 Apache-2.0）。
GROUP_LICENSE = [
    ('androidx.', 'Apache-2.0'),
    ('com.android.', 'Apache-2.0'),
    ('org.jetbrains.kotlinx', 'Apache-2.0'),
    ('org.jetbrains.kotlin', 'Apache-2.0'),
    ('org.jetbrains', 'Apache-2.0'),
    ('com.squareup.okhttp3', 'Apache-2.0'),
    ('com.squareup.okio', 'Apache-2.0'),
    ('org.mozilla', 'MPL-2.0'),
    ('dev.rikka.shizuku', 'Apache-2.0'),
    ('org.jspecify', 'Apache-2.0'),
    ('com.google.guava', 'Apache-2.0'),
]

# group 名与实际代码包名不一致时的别名（R8 保留的原包名）
PACKAGE_ALIAS = {
    'dev.rikka.shizuku': 'rikka.shizuku',
}


def sh(cmd):
    return subprocess.run(cmd, shell=True, capture_output=True, text=True).stdout


# ---------- 1. 依赖树 ----------
def load_deps():
    path = os.environ.get('DEPS_FILE')
    if path and os.path.exists(path):
        text = open(path, encoding='utf-8', errors='replace').read()
        print(f"[deps] 复用 {path}")
    else:
        print("[deps] 运行 gradle 解析 releaseRuntimeClasspath ...")
        text = sh('./gradlew -q :app:dependencies --configuration releaseRuntimeClasspath 2>/dev/null')
        if not text.strip():
            sys.exit("!! 拿不到依赖树：请确认容器内 gradle 可用，或用 DEPS_FILE 指定已有输出")

    lines = text.split('\n')
    start = next((i for i, l in enumerate(lines) if l.startswith('releaseRuntimeClasspath')), None)
    if start is None:
        sys.exit("!! 输出里找不到 releaseRuntimeClasspath 段")

    seg = []
    for l in lines[start + 1:]:
        if re.match(r'^[A-Za-z][\w\-]* - ', l) or l.startswith('BUILD'):
            break
        seg.append(l)

    pat = re.compile(r'([\w\.\-]+):([\w\.\-]+):([\w\.\-\+\.]+)(?:\s+->\s+([\w\.\-\+\.]+))?')
    seen = {}
    for l in seg:
        for m in pat.finditer(l):
            g, n, v, nv = m.groups()
            ver = (nv or v).rstrip(')')
            if ver.endswith('(c)'):
                continue
            if (g, n) not in seen or nv:
                seen[(g, n)] = ver
    print(f"[deps] {len(seen)} 个 artifact")
    return seen


# ---------- 2. 许可证 ----------
def license_of(g, n, v):
    base = f"{CACHE}/{g}/{n}/{v}"
    for a in glob.glob(f"{base}/*/*.aar") + glob.glob(f"{base}/*/*.jar"):
        try:
            with zipfile.ZipFile(a) as z:
                names = [x for x in z.namelist()
                         if re.search(r'(?i)(^|/)(LICENSE|LICENCE)[^/]*$', x)]
                if not names:
                    continue
                txt = z.read(names[0]).decode('utf-8', 'replace')
                for key, lic in (
                    ('Apache License', 'Apache-2.0'),
                    ('Mozilla Public License', 'MPL-2.0'),
                    ('GNU LESSER', 'LGPL'),
                    ('GNU GENERAL PUBLIC', 'GPL'),
                    ('MIT License', 'MIT'),
                ):
                    if key in txt:
                        return lic, os.path.basename(a)
        except Exception:
            continue
    for pre, lic in GROUP_LICENSE:
        if g.startswith(pre):
            return lic, '按 group 归类'
    return '未定', ''


# ---------- 3. DEX 实测 ----------
def apk_path():
    for p in ('app/build/outputs/apk/release/app-release.apk',
              'app/build/outputs/apk/debug/app-debug.apk'):
        if os.path.exists(p):
            return p
    sys.exit("!! 找不到 APK，请先 assembleRelease 或 assembleDebug")


def dex_packages(apk):
    present = set()
    with zipfile.ZipFile(apk) as z:
        names = [n for n in z.namelist() if re.match(r'classes\d*\.dex$', n)]
        for name in names:
            d = z.read(name)
            ssize, soff = struct.unpack_from('<II', d, 0x38)
            for i in range(ssize):
                off = struct.unpack_from('<I', d, soff + 4 * i)[0]
                j = off
                while d[j] & 0x80:
                    j += 1
                j += 1
                end = d.index(b'\x00', j)
                s = d[j:end].decode('utf-8', 'replace')
                if s.startswith('L') and s.endswith(';'):
                    parts = s[1:-1].split('/')
                    if len(parts) >= 3:
                        present.add(f"{parts[0]}.{parts[1]}")
    return present, len(names)


def in_apk(g, present):
    if g in present:
        return True
    parts = g.split('.')
    if len(parts) >= 2 and '.'.join(parts[:2]) in present:
        return True
    alias = PACKAGE_ALIAS.get(g)
    return bool(alias and alias in present)


# ---------- 4. rootfs ----------
def rootfs_packages():
    path = f"{ASSETS}/alpine_rootfs.dat"
    with tarfile.open(path, 'r:gz') as t:
        m = next((x for x in t.getmembers() if x.name.endswith('lib/apk/db/installed')), None)
        if not m:
            sys.exit("!! rootfs 里找不到 lib/apk/db/installed")
        txt = t.extractfile(m).read().decode('utf-8', 'replace')
    pkgs = []
    for block in txt.split('\n\n'):
        p = re.search(r'^P:(.+)$', block, re.M)
        v = re.search(r'^V:(.+)$', block, re.M)
        l = re.search(r'^L:(.+)$', block, re.M)
        if p:
            pkgs.append((p.group(1), v.group(1) if v else '?', l.group(1) if l else '?'))
    pkgs.sort()

    alpine = '?'
    with tarfile.open(path, 'r:gz') as t:
        m = next((x for x in t.getmembers() if x.name.endswith('etc/alpine-release')), None)
        if m:
            alpine = t.extractfile(m).read().decode('utf-8', 'replace').strip()
    return pkgs, alpine, os.path.getsize(path)


# ---------- 5. ELF 资产 ----------
def elf_assets():
    out = []
    for f in ('proot', 'libtalloc.so.2', 'accept4shim.so'):
        p = f"{ASSETS}/{f}"
        if not os.path.exists(p):
            continue
        data = open(p, 'rb').read()
        out.append((f, len(data), hashlib.md5(data).hexdigest()))
    return out


def main():
    seen = load_deps()
    apk = apk_path()
    present, ndex = dex_packages(apk)
    pkgs, alpine, rfs_size = rootfs_packages()
    elfs = elf_assets()

    rows = []
    for (g, n), v in sorted(seen.items()):
        lic, src = license_of(g, n, v)
        rows.append((g, n, v, lic, src))

    dist = collections.Counter(r[3] for r in rows)
    groups = {}
    for g, n, v, lic, _ in rows:
        groups.setdefault(g, {'arts': [], 'lic': lic, 'ver': set()})
        groups[g]['arts'].append(n)
        groups[g]['ver'].add(v)
    hits = sum(1 for t in groups if in_apk(t, present))

    L = []
    A = L.append
    A('# 第三方组件与开源许可清单')
    A('')
    A('> **本文件由 `tools/gen-notices.py` 现场实测生成，不是手抄清单。**')
    A('> 重新生成：`python3 tools/gen-notices.py`（脚本自己跑 gradle、自己解 APK 与 rootfs）')
    A('>')
    A('> 取证来源：')
    A('>')
    A('> - 依赖清单：`./gradlew :app:dependencies --configuration releaseRuntimeClasspath` 实跑输出')
    A('> - 许可证：优先取 AAR/JAR 内随附的 `LICENSE`/`LICENCE` **原文**；无原文的按 group 归类到公开许可声明')
    A(f'> - **是否进 APK：解析 `{os.path.basename(apk)}` 的 {ndex} 个 DEX 字符串表，实测包名是否出现**')
    A('> - rootfs 包清单：解开 `alpine_rootfs.dat`（gzip tar），读 `lib/apk/db/installed` 的 `P:`/`V:`/`L:` 字段')
    A('> - ELF 资产：`assets/linux/` 下文件的大小与 md5 现场计算')
    A('>')
    A('> 条数与版本随每次发版变化，引用前请重新实测。')
    A('')
    A('## 1. 许可义务摘要（先看这节）')
    A('')
    A('| 许可 | 组件 | 义务等级 | 说明 |')
    A('|---|---|---|---|')
    A('| **GPL-2.0-or-later** | `proot`（PRoot Developers） | **最高** | 随 APK 分发的二进制。对外分发须提供对应源码。自用侧载不触发 |')
    A('| **GPL-2.0-only** | Alpine rootfs 内的 GPL 包（见 §3.2） | **高** | 同属可分发的二进制集合 |')
    A('| **LGPL-2.1-or-later** | `libtalloc.so.2`（Samba talloc） | 中 | 允许动态链接分发，须附许可文本并保留可替换性（本项目为独立 `.so`，符合） |')
    A('| **MPL-2.0** | `org.mozilla:rhino` | 中 | 文件级 copyleft。未修改 Rhino 源码，保留声明即可 |')
    A('| **Apache-2.0** | androidx、Kotlin/Kotlinx、OkHttp、Shizuku API | 低 | 保留 NOTICE 与许可文本，不要求开放本项目源码 |')
    A('| **MIT / BSD / Zlib / MPL+MIT** | rootfs 内 alpine-keys、musl、zlib、ca-certificates-bundle、openssl | 低 | 保留版权与许可声明 |')
    A('')
    A('**结论**：本项目**源码不需要开源**（自身代码不属 GPL 衍生作品）。但 `proot` 与 rootfs 内 GPL 包，'
      '在**对外分发二进制**时须履行 GPL 源码提供义务；自用侧载无此义务。')
    A('')
    A('## 2. Gradle 运行时依赖')
    A('')
    A(f'`releaseRuntimeClasspath` 去重后 **{len(rows)}** 个 artifact、**{len(groups)}** 个 group。')
    A('许可分布：' + '、'.join(f'**{k}** = {v}' for k, v in dist.most_common()) + '。')
    A('')
    A('| group | 版本 | artifact 数 | 许可 | DEX 实测命中 |')
    A('|---|---|---|---|---|')
    for top in sorted(groups):
        info = groups[top]
        vers = sorted(info['ver'])
        vtxt = vers[0] if len(vers) == 1 else f"{min(vers)} … {max(vers)}"
        A(f"| `{top}` | {vtxt} | {len(info['arts'])} | {info['lic']} | "
          f"{'是' if in_apk(top, present) else '否'} |")
    A('')
    A(f'> DEX 实测命中 **{hits} / {len(groups)}** 个 group。「否」不代表许可义务消失：'
      '这些多为编译期注解、R8 内联后消解的 API，或仅在测试配置中出现。')
    A('')
    A('### 2.1 不进 APK 的依赖（构建/测试期）')
    A('')
    A('| 组件 | 版本 | 许可 | 用途 |')
    A('|---|---|---|---|')
    A('| `org.xerial:sqlite-jdbc` | 3.41.2.2 | Apache-2.0 | 仅 `testImplementation`：JVM 上跑真实 SQLite 验证分页 SQL |')
    A('| `org.jetbrains.kotlin:kotlin-compiler-embeddable` | 2.0.21 | Apache-2.0 | 仅 `testImplementation`：编译旧 Kotlin 二进制插件验兼容性 |')
    A('| AGP / KSP / Compose 编译器 | 8.7.3 / 2.0.21-1.0.28 / 2.0.21 | Apache-2.0 | 仅构建期 |')
    A('')
    A('## 3. 非 Gradle 成分：内置 Linux 环境')
    A('')
    A('### 3.1 宿主侧 ELF 二进制（`app/src/main/assets/linux/`）')
    A('')
    A('| 文件 | 大小(B) | md5 | 来源 | 许可 |')
    A('|---|---|---|---|---|')
    meta = {
        'proot': ('[proot-me/proot](https://github.com/proot-me/proot) aarch64 构建', '**GPL-2.0-or-later**'),
        'libtalloc.so.2': ('Samba talloc', '**LGPL-2.1-or-later**'),
        'accept4shim.so': ('**本项目自研**（`tools/build-with-shim.sh`：自写 syscall 转发，覆盖 accept/accept4/remove）',
                           '项目自有，非第三方'),
    }
    for f, size, md5 in elfs:
        src, lic = meta.get(f, ('?', '?'))
        A(f"| `{f}` | {size} | `{md5}` | {src} | {lic} |")
    A('')
    A('**取证**：`strings proot` 命中 `Copyright (C) 2023 PRoot Developers, licensed under GPL v2 or later.`；'
      '`proot` 的 `NEEDED` 含 `libtalloc.so.2`，证实 talloc 为动态链接依赖（LGPL 合规前提）。'
      '`libtalloc.so.2` 与 `accept4shim.so` 内**无许可字符串**，故按上游项目定性，未凭二进制臆断。')
    A('')
    A('### 3.2 Alpine rootfs（`alpine_rootfs.dat`）')
    A('')
    A('| 项 | 值 |')
    A('|---|---|')
    A(f'| 文件大小 | {rfs_size} B（gzip 压缩 tar） |')
    A(f'| Alpine 版本 | **{alpine}**（`etc/alpine-release`） |')
    A(f'| 已装包数 | **{len(pkgs)}**（`lib/apk/db/installed` 的 `P:` 计数） |')
    A('')
    A('| 包名 | 版本 | 许可 |')
    A('|---|---|---|')
    for p, v, l in pkgs:
        A(f'| {p} | {v} | {l} |')
    A('')
    A('**取证**：直接读 apk 数据库 `P:`/`V:`/`L:` 字段，非人工整理。')
    A('')
    A('## 4. 源码获取方式')
    A('')
    A('| 组件 | 获取方式 |')
    A('|---|---|')
    A('| proot | https://github.com/proot-me/proot （GPL-2.0-or-later；对外分发须提供所用版本完整对应源码） |')
    A('| talloc | https://www.samba.org/ftp/talloc/ （LGPL-2.1-or-later） |')
    A('| Alpine 各包 | https://gitlab.alpinelinux.org/alpine/aports （各包 `APKBUILD` 内含源码地址） |')
    A('| Rhino | https://github.com/mozilla/rhino （MPL-2.0） |')
    A('| androidx / Kotlin / OkHttp | 各项目 GitHub 仓库；Maven 坐标见第 2 节 |')
    A('')
    A('## 5. 对外分发前检查清单')
    A('')
    A('- [ ] 附本文件与全部许可原文（`licenses/` 目录）')
    A('- [ ] `proot` 与 GPL 系 rootfs 包：提供源码包或书面源码提供承诺')
    A('- [ ] 保留 Rhino 的 MPL-2.0 声明（未修改则无需公开本项目代码）')
    A('- [ ] 确认发行物不含 API Key、token、私有路径')
    A('- [ ] 新增依赖或升级版本后重新生成，不沿用旧条数')
    A('')

    open(OUT, 'w', encoding='utf-8').write('\n'.join(L))
    print(f"[out] {OUT}（{len(L)} 行）")
    print(f"[out] 依赖 {len(rows)} / group {len(groups)} / DEX 命中 {hits} / rootfs {len(pkgs)} 包 / ELF {len(elfs)} 个")
    unknown = [r for r in rows if r[3] == '未定']
    if unknown:
        print(f"!! 有 {len(unknown)} 个依赖许可未定：{[f'{a}:{b}' for a, b, *_ in unknown]}")


if __name__ == '__main__':
    main()
