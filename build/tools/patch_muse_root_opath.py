#!/usr/bin/env python3
"""
patch_muse_root_opath.py - Open "/" with O_PATH | O_DIRECTORY | O_CLOEXEC on Android.

On Linux, muse.elf's `open_ambient_dir` wrapper passes custom_flags `O_PATH | O_DIRECTORY`
(0x204000) to Rust `std::fs::OpenOptions::open`. Rust `std` masks out `O_PATH` (0x200000),
turning the call into `openat(AT_FDCWD, "/", O_RDONLY | O_DIRECTORY | O_CLOEXEC)`.
On unrooted Android 14 (untrusted_app_27), SELinux denies `dir:read` on `rootfs:s0` ("/"),
causing `Agent Definition filesystem source failed: IoError` whenever a session starts.

This fail-closed, idempotent patch:
  1. Dynamically locates the unique `open_ambient_dir` wrapper in PF_X (`PT_LOAD`).
  2. Converts the unused `PT_NOTE` program header into an appended `PT_LOAD` (`PF_R | PF_X`,
     16 KiB/64 KiB page-aligned) containing a 23-instruction AArch64 trampoline.
  3. Only when `path` is literally `"/"` (len == 1, byte == 0x2f), executes
     `openat(AT_FDCWD, "/", O_PATH | O_DIRECTORY | O_CLOEXEC, 0)` directly. On success,
     returns `Ok(fd)`; on error or for any other path, restores registers and executes the
     original `open_ambient_dir` body untouched (preserving `getdents64` on non-root dirs).
"""
from __future__ import annotations

import struct
import sys
from pathlib import Path

# Unique byte sequence of `open_ambient_dir` in muse.elf v1.5.1-R11278.1:
#   sub sp, sp, #0x20
#   stp x29, x30, [sp, #0x10]
#   add x29, sp, #0x10
#   mov x9, #0x4000          (O_DIRECTORY)
#   mov x2, x1
#   mov x1, x0
#   movk x9, #0x20, lsl #16  (O_PATH = 0x200000)
#   mov w10, #1              (read = true)
#   mov x0, sp
#   movk x9, #0x1b6, lsl #32 (mode = 0o666)
#   stp x9, x10, [sp]
WRAPPER_PROLOGUE = bytes.fromhex(
    "ff8300d1"  # sub  sp, sp, #0x20
    "fd7b01a9"  # stp  x29, x30, [sp, #0x10]
    "fd430091"  # add  x29, sp, #0x10
    "090088d2"  # mov  x9, #0x4000
    "e20301aa"  # mov  x2, x1
    "e10300aa"  # mov  x1, x0
    "0904a0f2"  # movk x9, #0x20, lsl #16
    "2a008052"  # mov  w10, #1
    "e0030091"  # mov  x0, sp
    "c936c0f2"  # movk x9, #0x1b6, lsl #32
    "e92b00a9"  # stp  x9, x10, [sp]
)
ORIG_FIRST_INSN = 0xD10083FF  # sub sp, sp, #0x20
TAIL_SIGNATURE = bytes.fromhex(
    "fd7b41a9"  # ldp  x29, x30, [sp, #0x10]
    "ff830091"  # add  sp, sp, #0x20
    "c0035fd6"  # ret
)

PT_LOAD = 1
PT_NOTE = 4
PF_R = 4
PF_X = 1
ALIGN = 0x10000
CAVE_SIZE = 0x1000
CAVE_MAGIC = b"MCOPATH1"

# Unique sequences inside `LocalRegistry` secure directory-chain opener (0x19887720):
# Opens "/" and each ancestor component with O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC
# (0x8c000 / 0xac000), which Android 14 SELinux denies on rootfs ("/") and chmod 0711 dirs
# (/data, /data/user, /data/user/0, /storage, /storage/emulated). Switching to O_PATH (0x200000)
# allows openat/fstat/mkdirat traversal without requesting `dir:read`.
REG_ROOT_UNPATCHED = bytes.fromhex(
    "600c8012"  # mov  w0, #-0x64
    "02009852"  # mov  w2, #0xc000
    "e12f40f9"  # ldr  x1, [sp, #0x58]
    "08078052"  # mov  w8, #0x38
    "4201a072"  # movk w2, #0xa, lsl #16   (0xac000)
    "e3031faa"  # mov  x3, xzr
    "010000d4"  # svc  #0
)
REG_ROOT_PATCHED = bytes.fromhex(
    "600c8012"
    "02009852"
    "e12f40f9"
    "08078052"
    "4205a072"  # movk w2, #0x2a, lsl #16  (0x2ac000: | O_PATH)
    "e3031faa"
    "010000d4"
)

REG_WALK_UNPATCHED = bytes.fromhex(
    "1c009852"  # mov  w28, #0xc000
    "f61308cb"  # neg  x22, x8, lsl #4
    "1c01a072"  # movk w28, #8, lsl #16    (0x8c000)
    "3a230091"  # add  x26, x25, #8
    "f9430291"  # add  x25, sp, #0x90
    "06000014"  # b    +0x18
    "1c009852"  # mov  w28, #0xc000
    "1c01a072"  # movk w28, #8, lsl #16    (0x8c000)
)
REG_WALK_PATCHED = bytes.fromhex(
    "1c009852"
    "f61308cb"
    "1c05a072"  # movk w28, #0x28, lsl #16 (0x28c000: | O_PATH)
    "3a230091"
    "f9430291"
    "06000014"
    "1c009852"
    "1c05a072"  # movk w28, #0x28, lsl #16 (0x28c000: | O_PATH)
)

# Unique prologue of `open_system_etc_muse_dir` (0x19e66c5c):
# Opens "/" then checks "etc" with AT_SYMLINK_NOFOLLOW. On every Android version,
# `/etc -> /system/etc` is a symlink, so `tbh-agent-definitions` and enterprise config
# discovery fail with `Agent Definition filesystem source failed: ...` even though
# `/etc/muse` does not exist on Android. Returning `Ok(None)` cleanly reports absent.
ETC_MUSE_UNPATCHED = bytes.fromhex(
    "ffc304d1"  # sub  sp, sp, #0x130
    "fd7b0ea9"  # stp  x29, x30, [sp, #0xe0]
    "fc670fa9"  # stp  x28, x25, [sp, #0xf0]
    "f85f10a9"  # stp  x24, x23, [sp, #0x100]
    "f65711a9"  # stp  x22, x21, [sp, #0x110]
    "f44f12a9"  # stp  x20, x19, [sp, #0x120]
    "fd830391"  # add  x29, sp, #0xe0
    "f30308aa"  # mov  x19, x8
    "e08ef4f0"  # adrp x0, #0x3045000
    "00dc2991"  # add  x0, x0, #0xa77 ("/")
    "e8230091"  # add  x8, sp, #8
    "21008052"  # mov  w1, #1
    "f7230091"  # add  x23, sp, #8
)
ETC_MUSE_PATCHED = bytes.fromhex(
    "1f0100f9"  # str  xzr, [x8]
    "1f0500f9"  # str  xzr, [x8, #8]
    "c0035fd6"  # ret
) + ETC_MUSE_UNPATCHED[12:]


def encode_b(pc: int, target: int) -> int:
    delta = target - pc
    if delta % 4 != 0:
        raise ValueError(f"Unaligned branch target: {pc:#x} -> {target:#x}")
    imm26 = delta >> 2
    if not -(1 << 25) <= imm26 < (1 << 25):
        raise ValueError(f"Branch target out of +-128MiB range: {pc:#x} -> {target:#x} ({delta:#x})")
    return 0x14000000 | (imm26 & 0x3FFFFFF)


def encode_b_cond(pc: int, target: int, cond: int) -> int:
    delta = target - pc
    if delta % 4 != 0:
        raise ValueError(f"Unaligned cond branch target: {pc:#x} -> {target:#x}")
    imm19 = delta >> 2
    if not -(1 << 18) <= imm19 < (1 << 18):
        raise ValueError(f"Cond branch out of range: {pc:#x} -> {target:#x}")
    return 0x54000000 | ((imm19 & 0x7FFFF) << 5) | (cond & 0xF)


def encode_tbnz(rt: int, bit: int, pc: int, target: int) -> int:
    delta = target - pc
    if delta % 4 != 0:
        raise ValueError(f"Unaligned tbnz target: {pc:#x} -> {target:#x}")
    imm14 = delta >> 2
    if not -(1 << 13) <= imm14 < (1 << 13):
        raise ValueError(f"tbnz target out of range: {pc:#x} -> {target:#x}")
    b5 = (bit >> 5) & 1
    b40 = bit & 0x1F
    return 0x37000000 | (b5 << 31) | (b40 << 19) | ((imm14 & 0x3FFF) << 5) | (rt & 0x1F)


def build_trampoline(cave_va: int, resume_va: int) -> bytes:
    """
    AArch64 trampoline:
      if (x1 == 1 && *(uint8_t*)x0 == '/') {
          fd = openat(AT_FDCWD, "/", O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
          if (fd >= 0) { *(uint32_t*)x8 = 0; *(uint32_t*)(x8 + 4) = fd; return; }
      }
      sub sp, sp, #0x20
      b   resume_va
    """
    idx_restore = 23
    idx_orig = 26

    def pc(i: int) -> int:
        return cave_va + i * 4

    insns = [
        0xF100043F,                                              # 0:  cmp  x1, #1
        encode_b_cond(pc(1), pc(idx_orig), 0x1),                 # 1:  b.ne orig
        0x39400009,                                              # 2:  ldrb w9, [x0]
        0x7100BD3F,                                              # 3:  cmp  w9, #0x2f ('/')
        encode_b_cond(pc(4), pc(idx_orig), 0x1),                 # 4:  b.ne orig
        0xAA0003EA,                                              # 5:  mov  x10, x0
        0xAA0103EB,                                              # 6:  mov  x11, x1
        0xAA0803EC,                                              # 7:  mov  x12, x8
        0xD10043FF,                                              # 8:  sub  sp, sp, #0x10
        0x528005E9,                                              # 9:  mov  w9, #0x2f
        0x790003E9,                                              # 10: strh w9, [sp]
        0x12800C60,                                              # 11: mov  w0, #-100 (AT_FDCWD)
        0x910003E1,                                              # 12: mov  x1, sp
        0x52880002,                                              # 13: mov  w2, #0x4000 (O_DIRECTORY)
        0x72A00502,                                              # 14: movk w2, #0x28, lsl #16 (| O_CLOEXEC | O_PATH)
        0xAA1F03E3,                                              # 15: mov  x3, xzr
        0x52800708,                                              # 16: mov  w8, #56 (SYS_openat)
        0xD4000001,                                              # 17: svc  #0
        0x910043FF,                                              # 18: add  sp, sp, #0x10
        encode_tbnz(0, 63, pc(19), pc(idx_restore)),             # 19: tbnz x0, #63, restore
        0xB900019F,                                              # 20: str  wzr, [x12]
        0xB9000580,                                              # 21: str  w0, [x12, #4]
        0xD65F03C0,                                              # 22: ret
        0xAA0A03E0,                                              # 23: mov  x0, x10
        0xAA0B03E1,                                              # 24: mov  x1, x11
        0xAA0C03E8,                                              # 25: mov  x8, x12
        ORIG_FIRST_INSN,                                         # 26: sub  sp, sp, #0x20
        encode_b(pc(27), resume_va),                             # 27: b    resume_va
    ]
    return struct.pack(f"<{len(insns)}I", *insns)


def parse_phdrs(data: bytes | bytearray):
    if data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        raise ValueError("Not a 64-bit little-endian ELF")
    if struct.unpack_from("<H", data, 18)[0] != 183:
        raise ValueError("Expected EM_AARCH64 (183)")
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    phdrs = []
    for i in range(e_phnum):
        pos = e_phoff + i * e_phentsize
        vals = struct.unpack_from("<IIQQQQQQ", data, pos)
        phdrs.append({
            "index": i,
            "pos": pos,
            "type": vals[0],
            "flags": vals[1],
            "offset": vals[2],
            "vaddr": vals[3],
            "paddr": vals[4],
            "filesz": vals[5],
            "memsz": vals[6],
            "align": vals[7],
        })
    return phdrs


def find_unique_seq(data: bytes | bytearray, exec_loads: list[dict], seq: bytes, label: str) -> tuple[int, int] | None:
    hits = []
    for seg in exec_loads:
        s_off, e_off = seg["offset"], seg["offset"] + seg["filesz"]
        idx = s_off
        while True:
            pos = data.find(seq, idx, e_off)
            if pos == -1:
                break
            if pos % 4 == 0:
                hits.append((pos, seg["vaddr"] + (pos - seg["offset"])))
            idx = pos + 4
    if len(hits) > 1:
        raise RuntimeError(f"Fail-closed: expected <=1 match for {label}, found {len(hits)}: {hits}")
    return hits[0] if hits else None


def patch_elf(src_path: Path, dst_path: Path) -> None:
    data = bytearray(src_path.read_bytes())
    phdrs = parse_phdrs(data)
    exec_loads = [p for p in phdrs if p["type"] == PT_LOAD and (p["flags"] & PF_X)]
    if not exec_loads:
        raise RuntimeError("No executable PT_LOAD segment found")

    changed = False

    # 1. Patch `open_ambient_dir` wrapper ("/" -> O_PATH | O_DIRECTORY | O_CLOEXEC)
    if CAVE_MAGIC in data:
        print(f"[patch_muse_root_opath] open_ambient_dir already patched ({CAVE_MAGIC.decode()} verified)")
    else:
        hits = []
        for seg in exec_loads:
            s_off, e_off = seg["offset"], seg["offset"] + seg["filesz"]
            idx = s_off
            while True:
                pos = data.find(WRAPPER_PROLOGUE, idx, e_off)
                if pos == -1:
                    break
                if pos % 4 == 0 and data[pos + 0x30 : pos + 0x3C] == TAIL_SIGNATURE:
                    va = seg["vaddr"] + (pos - seg["offset"])
                    hits.append((pos, va))
                idx = pos + 4

        if len(hits) != 1:
            raise RuntimeError(
                f"Fail-closed: expected 1 open_ambient_dir wrapper match, found {len(hits)}: {hits}"
            )

        wrapper_off, wrapper_va = hits[0]
        note_phs = [p for p in phdrs if p["type"] == PT_NOTE]
        if not note_phs:
            raise RuntimeError("Fail-closed: no PT_NOTE program header slot available for PT_LOAD cave")
        slot = note_phs[-1]

        all_loads = [p for p in phdrs if p["type"] == PT_LOAD]
        max_va_end = max(p["vaddr"] + p["memsz"] for p in all_loads)
        cave_off = (len(data) + ALIGN - 1) & ~(ALIGN - 1)
        cave_va = (max_va_end + ALIGN - 1) & ~(ALIGN - 1)
        resume_va = wrapper_va + 4

        tramp = build_trampoline(cave_va, resume_va)
        branch_to_cave = encode_b(wrapper_va, cave_va)

        if cave_off > len(data):
            data.extend(b"\x00" * (cave_off - len(data)))
        cave = bytearray(CAVE_SIZE)
        cave[: len(tramp)] = tramp
        cave[-len(CAVE_MAGIC) :] = CAVE_MAGIC
        data.extend(cave)

        struct.pack_into(
            "<IIQQQQQQ",
            data,
            slot["pos"],
            PT_LOAD,
            PF_R | PF_X,
            cave_off,
            cave_va,
            cave_va,
            CAVE_SIZE,
            CAVE_SIZE,
            ALIGN,
        )
        struct.pack_into("<I", data, wrapper_off, branch_to_cave)
        assert struct.unpack_from("<I", data, wrapper_off)[0] == branch_to_cave
        assert data[cave_off + CAVE_SIZE - len(CAVE_MAGIC) : cave_off + CAVE_SIZE] == CAVE_MAGIC
        changed = True
        print(
            f"[patch_muse_root_opath] open_ambient_dir: va={wrapper_va:#x} -> cave va={cave_va:#x} "
            f"off={cave_off:#x} ({len(tramp)}B trampoline, slot PH[{slot['index']}])"
        )

    # 2. Patch `LocalRegistry` secure directory-chain opener (root "/" and ancestor walk -> O_PATH)
    # 3. Patch `open_system_etc_muse_dir` (Android `/etc -> /system/etc` symlink -> Ok(None))
    for label, old_seq, new_seq in (
        ("LocalRegistry root openat", REG_ROOT_UNPATCHED, REG_ROOT_PATCHED),
        ("LocalRegistry ancestor walk", REG_WALK_UNPATCHED, REG_WALK_PATCHED),
        ("system /etc/muse lookup", ETC_MUSE_UNPATCHED, ETC_MUSE_PATCHED),
    ):
        already = find_unique_seq(data, exec_loads, new_seq, f"{label} (patched)")
        if already is not None:
            print(f"[patch_muse_root_opath] {label} already patched (va={already[1]:#x})")
            continue
        found = find_unique_seq(data, exec_loads, old_seq, label)
        if found is None:
            raise RuntimeError(f"Fail-closed: could not locate {label} (neither unpatched nor patched)")
        off, va = found
        data[off : off + len(new_seq)] = new_seq
        assert data[off : off + len(new_seq)] == new_seq
        changed = True
        print(f"[patch_muse_root_opath] {label}: patched va={va:#x} off={off:#x} (O_PATH)")

    if not changed and dst_path == src_path:
        return

    tmp = dst_path.with_suffix(dst_path.suffix + ".tmp")
    tmp.write_bytes(data)
    tmp.chmod(0o755)
    tmp.replace(dst_path)
    print(f"[patch_muse_root_opath] SUCCESS: wrote {dst_path}")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print(f"Usage: {sys.argv[0]} <input.elf> <output.elf>", file=sys.stderr)
        sys.exit(2)
    patch_elf(Path(sys.argv[1]), Path(sys.argv[2]))
