#!/usr/bin/env python3
"""
patch_muse_dns.py — Deterministic AArch64 static-musl DNS & hosts path patcher for Muse Code Android.

Static musl binaries (`muse-aarch64-linux`) hardcode `"/etc/resolv.conf\\0"` and `"/etc/hosts\\0"`,
which do not exist on unrooted Android (`ENOENT` -> fallback to `127.0.0.1:53` -> DNS failure).

This tool locates the exact `ADRP Xd, page(...) + ADD Xd, Xd, #lo12` pairs in executable `.text`,
places `"/data/data/com.mc.ide/files/etc/resolv.conf\\0"` and `"/data/data/com.mc.ide/files/etc/hosts\\0"`
into verified zero-padding at the tail of `PT_LOAD[0]` (`PF_R`), extends `PT_LOAD[0]` `p_filesz`
and `p_memsz` safely within the inter-segment gap, and patches the `ADRP + ADD` instruction pairs.
"""

import os
import struct
import sys

PATCHES = [
    (b"/etc/resolv.conf\x00", b"/data/data/com.mc.ide/files/etc/resolv.conf\x00", 0x00),
    (b"/etc/hosts\x00", b"/data/data/com.mc.ide/files/etc/hosts\x00", 0x40),
]


def encode_adrp(rd: int, pc: int, target_va: int) -> int:
    diff_pages = ((target_va & ~0xFFF) - (pc & ~0xFFF)) >> 12
    if not -(1 << 20) <= diff_pages < (1 << 20):
        raise ValueError(f"ADRP page delta out of +-4GiB range: {diff_pages}")
    imm = diff_pages & ((1 << 21) - 1)
    immlo = imm & 0x3
    immhi = (imm >> 2) & 0x7FFFF
    return 0x90000000 | (immlo << 29) | (immhi << 5) | (rd & 0x1F)


def encode_add_imm12_x(rd: int, rn: int, imm12: int) -> int:
    if not (0 <= imm12 <= 0xFFF):
        raise ValueError(f"ADD imm12 out of range: {imm12:#x}")
    return 0x91000000 | ((imm12 & 0xFFF) << 10) | ((rn & 0x1F) << 5) | (rd & 0x1F)


def decode_adrp(insn: int, pc: int):
    if (insn & 0x9F000000) != 0x90000000:
        return None
    immlo = (insn >> 29) & 0x3
    immhi = (insn >> 5) & 0x7FFFF
    imm = (immhi << 2) | immlo
    if imm & (1 << 20):
        imm -= 1 << 21
    return (insn & 0x1F), (pc & ~0xFFF) + (imm << 12)


def find_exact_cstr(data: bytes, pt_loads: list, needle: bytes) -> tuple[int, int]:
    """Find the unique null-bounded C string occurrence inside a non-exec PT_LOAD segment."""
    hits = []
    for s in pt_loads:
        if s["flags"] & 0x1:
            continue
        seg = data[s["offset"] : s["offset"] + s["filesz"]]
        pos = 0
        while True:
            idx = seg.find(needle, pos)
            if idx == -1:
                break
            if idx == 0 or seg[idx - 1] == 0:
                hits.append((s["offset"] + idx, s["vaddr"] + idx))
            pos = idx + 1
    if len(hits) != 1:
        raise RuntimeError(f"Expected 1 exact C-string match for {needle!r}, found {len(hits)}: {hits}")
    return hits[0]


def find_adrp_add_xrefs(data: bytes, pt_loads: list, target_va: int) -> list:
    target_page = target_va & ~0xFFF
    target_lo = target_va & 0xFFF
    base = 0x91000000 | (target_lo << 10)
    b2 = (base >> 16) & 0xFF
    b3 = (base >> 24) & 0xFF
    needle = bytes([b2, b3])
    xrefs = []
    for s in pt_loads:
        if not (s["flags"] & 0x1):  # PF_X
            continue
        start = s["offset"]
        end = start + (s["filesz"] & ~3)
        tx = memoryview(data)[start:end].tobytes()
        pos = 0
        while True:
            idx = tx.find(needle, pos)
            if idx == -1:
                break
            pos = idx + 1
            if (idx & 3) != 2:
                continue
            add_rel = idx - 2
            i2 = struct.unpack_from("<I", tx, add_rel)[0]
            if (i2 & 0xFFC00000) != 0x91000000 or ((i2 >> 10) & 0xFFF) != target_lo:
                continue
            rn = (i2 >> 5) & 0x1F
            rd2 = i2 & 0x1F
            for k in range(1, 17):
                p = add_rel - 4 * k
                if p < 0:
                    break
                i1 = struct.unpack_from("<I", tx, p)[0]
                pc = s["vaddr"] + p
                dec = decode_adrp(i1, pc)
                if dec and dec[0] == rn and dec[1] == target_page:
                    xrefs.append((start + p, start + add_rel, pc, rn, rd2))
                    break
    return xrefs


def patch_elf(src_path: str, dst_path: str) -> None:
    with open(src_path, "rb") as f:
        data = bytearray(f.read())

    if data[:4] != b"\x7fELF" or data[4] != 2 or struct.unpack_from("<H", data, 18)[0] != 183:
        raise RuntimeError(f"{src_path}: not an ELF64 AArch64 binary")

    if all(new_s in data for _, new_s, _ in PATCHES):
        print(f"[patch_muse_dns] {os.path.basename(src_path)}: already patched")
        if os.path.abspath(src_path) != os.path.abspath(dst_path):
            with open(dst_path, "wb") as f:
                f.write(data)
        return

    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    pt_loads = []
    for i in range(e_phnum):
        ph_pos = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", data, ph_pos
        )
        if p_type == 1:
            pt_loads.append({
                "ph_pos": ph_pos,
                "flags": p_flags,
                "offset": p_offset,
                "vaddr": p_vaddr,
                "paddr": p_paddr,
                "filesz": p_filesz,
                "memsz": p_memsz,
                "align": p_align,
            })
    pt_loads.sort(key=lambda s: s["offset"])

    # Allocate cave in zero-padding tail of PT_LOAD[0] (PF_R rodata segment)
    ro_seg = pt_loads[0]
    next_seg = pt_loads[1]
    cave_base_off = (ro_seg["offset"] + ro_seg["filesz"] + 0x3F) & ~0x3F
    cave_base_va = ro_seg["vaddr"] + (cave_base_off - ro_seg["offset"])
    max_end = max(rel_off + len(new_s) for _, new_s, rel_off in PATCHES)
    cave_end_off = cave_base_off + max_end
    cave_end_va = cave_base_va + max_end

    if cave_end_off > next_seg["offset"] or cave_end_va > next_seg["vaddr"]:
        raise RuntimeError(
            f"Insufficient zero-padding cave after PT_LOAD[0]: need {cave_end_off:#x}/{cave_end_va:#x}, "
            f"next {next_seg['offset']:#x}/{next_seg['vaddr']:#x}"
        )
    if any(b != 0 for b in data[cave_base_off:cave_end_off]):
        raise RuntimeError(f"Cave {cave_base_off:#x}..{cave_end_off:#x} is not all zeros")

    raw_bytes = bytes(data)
    for old_s, new_s, rel_off in PATCHES:
        str_off, str_va = find_exact_cstr(raw_bytes, pt_loads, old_s)
        xrefs = find_adrp_add_xrefs(raw_bytes, pt_loads, str_va)
        if len(xrefs) != 1:
            raise RuntimeError(f"Expected 1 ADRP+ADD xref to {old_s!r} ({str_va:#x}), found {len(xrefs)}: {xrefs}")
        adrp_off, add_off, adrp_pc, adrp_rd, add_rd = xrefs[0]
        slot_off = cave_base_off + rel_off
        slot_va = cave_base_va + rel_off
        data[slot_off : slot_off + len(new_s)] = new_s
        struct.pack_into("<I", data, adrp_off, encode_adrp(adrp_rd, adrp_pc, slot_va))
        struct.pack_into("<I", data, add_off, encode_add_imm12_x(add_rd, adrp_rd, slot_va & 0xFFF))
        print(
            f"[patch_muse_dns] {old_s[:-1].decode()} ({str_va:#x}) -> {new_s[:-1].decode()} ({slot_va:#x}) "
            f"[adrp@{adrp_off:#x} x{adrp_rd}, add@{add_off:#x} x{add_rd}]"
        )

    new_filesz = cave_end_off - ro_seg["offset"]
    new_memsz = max(ro_seg["memsz"], new_filesz)
    struct.pack_into("<QQ", data, ro_seg["ph_pos"] + 32, new_filesz, new_memsz)
    print(f"[patch_muse_dns] Extended PT_LOAD[0] filesz/memsz: {ro_seg['filesz']:#x} -> {new_filesz:#x} (+{new_filesz - ro_seg['filesz']}B)")

    os.makedirs(os.path.dirname(os.path.abspath(dst_path)), exist_ok=True)
    tmp_path = dst_path + ".tmp"
    with open(tmp_path, "wb") as f:
        f.write(data)
    os.chmod(tmp_path, 0o755)
    os.replace(tmp_path, dst_path)
    print(f"[patch_muse_dns] Wrote {dst_path} ({len(data):,} bytes)")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("Usage: patch_muse_dns.py <src-muse-elf> <dst-muse-elf>")
    patch_elf(sys.argv[1], sys.argv[2])
