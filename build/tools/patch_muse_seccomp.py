#!/usr/bin/env python3
"""
patch_muse_seccomp.py - Replace Android-seccomp-trapped AArch64 syscalls in static muse.elf
with inline `mov x0, #-38` (-ENOSYS) so Rust/musl runtimes cleanly take their built-in
POSIX fallback paths without dying with SIGSYS under Android untrusted_app seccomp-bpf.

Dynamic ELF scan (no hardcoded offsets), fail-closed on unexpected match counts, idempotent.
Targets verified via in-app seccomp_probe on Android 14 (Xiaomi Pad 6, untrusted_app_27):
  - openat2    (SYS_437): 8 sites -> SIGSYS on Android 14 -> falls back to openat
  - faccessat2 (SYS_439): 3 sites -> SIGSYS on Android 14 -> falls back to faccessat
  - fchmodat2  (SYS_452): 1 site  -> SIGSYS on Android 14 -> falls back to fchmodat
"""
import struct
import sys
from pathlib import Path

SVC_0 = 0xD4000001
# movn x0, #37  =>  x0 = ~37 = -38 (-ENOSYS)
MOV_X0_MINUS_ENOSYS = 0x928004A0

TARGETS = {
    437: ("openat2", 8),
    439: ("faccessat2", 3),
    452: ("fchmodat2", 1),
}


def find_exec_segments(data: bytes | bytearray):
    if data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        raise ValueError("Not a 64-bit little-endian ELF")
    e_machine = struct.unpack_from("<H", data, 18)[0]
    if e_machine != 183:  # EM_AARCH64
        raise ValueError(f"Expected EM_AARCH64 (183), got {e_machine}")
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    segs = []
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, _p_align = struct.unpack_from(
            "<IIQQQQQQ", data, off
        )
        if p_type == 1 and (p_flags & 1):  # PT_LOAD + PF_X
            segs.append((p_offset, p_vaddr, p_filesz))
    if not segs:
        raise ValueError("No executable PT_LOAD segment found")
    return segs


def find_const_syscall_nr(seg: bytes | bytearray, pos: int) -> int | None:
    for back in range(4, 80, 4):
        if pos < back:
            break
        insn = struct.unpack_from("<I", seg, pos - back)[0]
        if insn == SVC_0:
            break
        if (insn & 0xFFE0001F) in (0xD2800008, 0x52800008):
            return (insn >> 5) & 0xFFFF
    return None


def patch_elf(src_path: Path, dst_path: Path) -> None:
    data = bytearray(src_path.read_bytes())
    segs = find_exec_segments(data)
    svc_hits: dict[int, list[tuple[int, int]]] = {nr: [] for nr in TARGETS}
    already_hits: dict[int, list[tuple[int, int]]] = {nr: [] for nr in TARGETS}

    svc_pat = struct.pack("<I", SVC_0)
    enosys_pat = struct.pack("<I", MOV_X0_MINUS_ENOSYS)

    for p_offset, p_vaddr, p_filesz in segs:
        seg = data[p_offset : p_offset + p_filesz]
        for pat, bucket in ((svc_pat, svc_hits), (enosys_pat, already_hits)):
            idx = 0
            while True:
                pos = seg.find(pat, idx)
                if pos == -1:
                    break
                if pos % 4 == 0:
                    nr = find_const_syscall_nr(seg, pos)
                    if nr in TARGETS:
                        bucket[nr].append((p_offset + pos, p_vaddr + pos))
                idx = pos + 4

    total_svc = sum(len(v) for v in svc_hits.values())
    total_already = sum(len(v) for v in already_hits.values())

    if total_svc == 0:
        for nr, (name, expected) in TARGETS.items():
            got = len(already_hits[nr])
            if got != expected:
                raise RuntimeError(
                    f"Fail-closed: expected {expected} already-patched {name} ({nr}) sites, found {got}"
                )
        print(f"[patch_muse_seccomp] already patched ({total_already} sites verified)")
        if dst_path != src_path:
            dst_path.write_bytes(data)
        return

    for nr, (name, expected) in TARGETS.items():
        got = len(svc_hits[nr])
        if got != expected:
            raise RuntimeError(
                f"Fail-closed: expected {expected} {name} ({nr}) svc #0 sites, found {got}"
            )

    patched_count = 0
    for nr, (name, _expected) in TARGETS.items():
        for file_off, va in svc_hits[nr]:
            struct.pack_into("<I", data, file_off, MOV_X0_MINUS_ENOSYS)
            patched_count += 1
            print(f"  patched {name:12s} ({nr}) at va={hex(va)} off={hex(file_off)}: svc #0 -> mov x0, #-38")

    # Sanity verify post-patch counts
    for nr, (name, expected) in TARGETS.items():
        for file_off, _va in svc_hits[nr]:
            assert struct.unpack_from("<I", data, file_off)[0] == MOV_X0_MINUS_ENOSYS

    dst_path.write_bytes(data)
    print(f"[patch_muse_seccomp] SUCCESS: patched {patched_count} sites -> {dst_path}")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print(f"Usage: {sys.argv[0]} <input.elf> <output.elf>", file=sys.stderr)
        sys.exit(2)
    patch_elf(Path(sys.argv[1]), Path(sys.argv[2]))
