#!/usr/bin/env python3
"""WP-1.6 rootfs ELF 静态对齐审计（可重跑）。

用法：
  gzip -dc app/src/main/assets/linux/alpine_rootfs.dat > /tmp/rootfs.tar
  mkdir -p /tmp/rootfs && tar -xf /tmp/rootfs.tar -C /tmp/rootfs
  python3 tools/wp16_elf_audit.py /tmp/rootfs

口径沿用计划书附录 H：ELF 的每个 PT_LOAD p_align >= 0x4000 (16 KB) 才算静态对齐通过。
同时打印 e_machine 以核实架构一致性；跳过悬空符号链接。
本脚本只做静态检查，不证明 loader / 全部文件 / 真实 16 KB 设备运行正常。
"""
import os
import struct
import sys

ROOT = sys.argv[1] if len(sys.argv) > 1 else "."
MIN_ALIGN = 0x4000
MACHINE = {0x03: "x86", 0x28: "ARM", 0x3E: "x86_64", 0xB7: "aarch64"}


def elf_info(path):
    """返回 (class, machine, aligns, err)；非 ELF 返回 None。"""
    with open(path, "rb") as f:
        h = f.read(64)
    if len(h) < 20 or h[:4] != b"\x7fELF":
        return None
    cls = h[4]  # 1=ELF32, 2=ELF64
    endian = "<" if h[5] == 1 else ">"
    machine = struct.unpack_from(endian + "H", h, 18)[0]
    try:
        if cls == 2:
            phoff = struct.unpack_from(endian + "Q", h, 32)[0]
            phentsize, phnum = struct.unpack_from(endian + "HH", h, 54)
            align_fmt, align_off = endian + "Q", 48
        elif cls == 1:
            phoff = struct.unpack_from(endian + "I", h, 28)[0]
            phentsize, phnum = struct.unpack_from(endian + "HH", h, 42)
            align_fmt, align_off = endian + "I", 28
        else:
            return (cls, machine, [], "未知 ELF class=%d" % cls)
        with open(path, "rb") as f:
            f.seek(phoff)
            aligns = []
            for _ in range(phnum):
                ph = f.read(phentsize)
                if len(ph) < phentsize:
                    return (cls, machine, [], "PT_LOAD 表截断")
                if struct.unpack_from(endian + "I", ph, 0)[0] == 1:  # PT_LOAD
                    aligns.append(struct.unpack_from(align_fmt, ph, align_off)[0])
        return (cls, machine, aligns, "")
    except Exception as e:  # noqa: BLE001
        return (cls, machine, [], str(e))


rows = []
for dirpath, _dirs, files in os.walk(ROOT):
    for name in files:
        full = os.path.join(dirpath, name)
        # 只审计实体文件：跳过所有符号链接（含悬空的 etc/mtab 与指向 busybox/loader 的别名），
        # 它们与 target 同一 ELF，重复计入只会放大路径数而非实体数。
        if os.path.islink(full):
            continue
        info = elf_info(full)
        if info is None:
            continue
        cls, machine, aligns, err = info
        rel = os.path.relpath(full, ROOT)
        if err:
            verdict, reason = "FAIL", "解析失败: " + err
        elif not aligns:
            verdict, reason = "FAIL", "无 PT_LOAD 段"
        elif all(a >= MIN_ALIGN for a in aligns):
            verdict, reason = "OK", ""
        else:
            verdict, reason = "FAIL", "存在 p_align < 0x4000"
        rows.append((rel, cls, machine, aligns, verdict, reason))

# 按 inode 去重硬链接，得到唯一 ELF 实体数
seen_ino = {}
uniq = []
for rel, cls, machine, aligns, verdict, reason in rows:
    ino = os.stat(os.path.join(ROOT, rel)).st_ino
    if ino not in seen_ino:
        seen_ino[ino] = rel
        uniq.append((rel, machine, aligns, verdict, reason))

print("MIN_ALIGN=%s" % hex(MIN_ALIGN))
print("ELF_PATHS=%d" % len(rows))
print("ELF_UNIQUE=%d" % len(uniq))
fail_paths = [r for r in rows if r[4] == "FAIL"]
print("FAIL_PATHS=%d" % len(fail_paths))
machines = sorted({MACHINE.get(r[1], hex(r[1])) for r in uniq})
print("MACHINES=%s" % ",".join(machines))
print("--- UNIQUE ELF ENTITIES (rel|machine|aligns|verdict|reason) ---")
for rel, machine, aligns, verdict, reason in sorted(uniq):
    print("%s|%s|%s|%s|%s" % (
        rel, MACHINE.get(machine, hex(machine)),
        ",".join(hex(a) for a in aligns), verdict, reason))
print("--- FAILED PATHS ---")
for rel, cls, machine, aligns, verdict, reason in sorted(fail_paths):
    print("%s|%s|%s" % (rel, verdict, reason))
