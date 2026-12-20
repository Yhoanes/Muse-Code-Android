#!/usr/bin/env python3
"""
build_archives.py - Assemble core/muse-core.tar.zst (and optionally env/bootstrap/bootstrap.tar.zst)
for Muse Code for Android (com.mc.ide).

Environment variables (for reproducible builds from clean sources):
  MC_NODE_CORE_ARCHIVE  Path to Node v24 + glibc 2.44 base tar.zst (bin/, lib/)
  MC_MUSE_ELF           Path to patched muse.elf (DNS + seccomp + O_PATH patches applied)
  MC_HELICON_SRC        Path to built Helicon source tree (packages/daemon, packages/server, apps/web)
  MC_ZSTD_LEVEL         Zstandard compression level (default: 19)
  MC_OLD_PKG            10-byte package prefix inside base Node archive (default: com.mc.ide)
"""
import hashlib
import io
import os
import sys
import tarfile
import time
from compression import zstd
from pathlib import Path

PROJECT = Path(__file__).resolve().parents[2]
NEW_PKG = b"com.mc.ide"

ANDROID_PRELOAD_MJS = """// android-preload.mjs - Android SELinux compatibility shims for Node v24 + glibc 2.44
import fs from "node:fs";
import fsp from "node:fs/promises";

// SELinux forbids hardlink(2) across certain app-data paths on some Android kernels; fall back to copy.
const origLink = fs.link;
fs.link = function patchedLink(existingPath, newPath, cb) {
  return origLink.call(fs, existingPath, newPath, (err) => {
    if (err && (err.code === "EACCES" || err.code === "EPERM" || err.code === "EXDEV")) {
      return fs.copyFile(existingPath, newPath, cb);
    }
    return cb(err);
  });
};
const origLinkSync = fs.linkSync;
fs.linkSync = function patchedLinkSync(existingPath, newPath) {
  try {
    return origLinkSync.call(fs, existingPath, newPath);
  } catch (err) {
    if (err && (err.code === "EACCES" || err.code === "EPERM" || err.code === "EXDEV")) {
      return fs.copyFileSync(existingPath, newPath);
    }
    throw err;
  }
};
if (typeof fsp.link === "function") {
  const origP = fsp.link;
  fsp.link = async function patchedLinkP(existingPath, newPath) {
    try {
      return await origP.call(fsp, existingPath, newPath);
    } catch (err) {
      if (err && (err.code === "EACCES" || err.code === "EPERM" || err.code === "EXDEV")) {
        return await fsp.copyFile(existingPath, newPath);
      }
      throw err;
    }
  };
}
"""


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def add_dir_tree(tout: tarfile.TarFile, src_dir: Path, arc_prefix: str, exclude_dirs=()):
    for dp, dns, fns in os.walk(src_dir):
        dns[:] = [d for d in sorted(dns) if d not in exclude_dirs]
        cur = Path(dp)
        rel = cur.relative_to(src_dir).as_posix()
        arc_dir = arc_prefix if rel == "." else f"{arc_prefix}/{rel}"
        di = tarfile.TarInfo(name=arc_dir)
        di.type = tarfile.DIRTYPE
        di.mode = 0o755
        di.uid = 0
        di.gid = 0
        tout.addfile(di)
        for fn in sorted(fns):
            fp = cur / fn
            if not fp.is_file():
                continue
            raw = fp.read_bytes()
            ti = tarfile.TarInfo(name=f"{arc_dir}/{fn}")
            ti.size = len(raw)
            ti.mode = 0o755 if fp.suffix in (".sh",) else 0o644
            ti.uid = 0
            ti.gid = 0
            tout.addfile(ti, io.BytesIO(raw))


def build_core():
    node_core_env = os.environ.get("MC_NODE_CORE_ARCHIVE", "")
    muse_elf_env = os.environ.get("MC_MUSE_ELF", "")
    helicon_env = os.environ.get("MC_HELICON_SRC", "")
    if not (node_core_env and muse_elf_env and helicon_env):
        sys.stderr.write("Set MC_NODE_CORE_ARCHIVE, MC_MUSE_ELF, and MC_HELICON_SRC.\n")
        sys.exit(2)

    node_core = Path(node_core_env)
    muse_elf = Path(muse_elf_env)
    helicon_src = Path(helicon_env)
    old_pkg_str = os.environ.get("MC_OLD_PKG", "com.mc.ide")
    old_pkg = old_pkg_str.encode("ascii")
    assert len(old_pkg) == len(NEW_PKG) == 10, "MC_OLD_PKG must be exactly 10 ASCII bytes"

    t0 = time.time()
    dst = PROJECT / "core/muse-core.tar.zst"
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_suffix(".tmp")
    workers = max(1, os.cpu_count() or 4)
    level = int(os.environ.get("MC_ZSTD_LEVEL", "19"))
    print(f"[core] Compressing muse-core.tar.zst (zstd -{level}, {workers} workers)...", flush=True)

    with open(tmp, "wb") as fout:
        with zstd.open(
            fout,
            "wb",
            options={
                zstd.CompressionParameter.compression_level: level,
                zstd.CompressionParameter.nb_workers: workers,
            },
        ) as zout:
            with tarfile.open(fileobj=zout, mode="w", format=tarfile.PAX_FORMAT) as tout:
                copied = 0
                with open(node_core, "rb") as zf:
                    with zstd.open(zf, "rb") as zin:
                        with tarfile.open(fileobj=zin, mode="r|") as tin:
                            for m in tin:
                                name = m.name.lstrip("./")
                                if not (name == "bin" or name.startswith("bin/") or name == "lib" or name.startswith("lib/")):
                                    continue
                                ti = tarfile.TarInfo(name=name)
                                ti.type = m.type
                                ti.mode = m.mode
                                ti.mtime = m.mtime
                                ti.uid = 0
                                ti.gid = 0
                                if m.issym() or m.islnk():
                                    ti.linkname = m.linkname.replace(old_pkg_str, "com.mc.ide")
                                    tout.addfile(ti)
                                elif m.isdir():
                                    tout.addfile(ti)
                                elif m.isfile():
                                    raw = tin.extractfile(m).read()
                                    if old_pkg != NEW_PKG and old_pkg in raw:
                                        raw = raw.replace(old_pkg, NEW_PKG)
                                    ti.size = len(raw)
                                    tout.addfile(ti, io.BytesIO(raw))
                                copied += 1
                print(f"[core] Copied {copied} bin/lib entries", flush=True)

                muse_bytes = muse_elf.read_bytes()
                assert b"/data/data/com.mc.ide/files/etc/resolv.conf\x00" in muse_bytes
                assert b"/data/data/com.mc.ide/files/etc/hosts\x00" in muse_bytes
                mi = tarfile.TarInfo(name="bin/muse.elf")
                mi.size = len(muse_bytes)
                mi.mode = 0o755
                mi.uid = 0
                mi.gid = 0
                tout.addfile(mi, io.BytesIO(muse_bytes))

                for d in (
                    "muse-app",
                    "muse-app/packages",
                    "muse-app/packages/daemon",
                    "muse-app/packages/server",
                    "muse-app/node_modules",
                    "muse-app/node_modules/@helicon",
                    "muse-app/node_modules/@muse-code",
                    "muse-app/node_modules/@harjjotsinghh",
                ):
                    di = tarfile.TarInfo(name=d)
                    di.type = tarfile.DIRTYPE
                    di.mode = 0o755
                    tout.addfile(di)

                pb = ANDROID_PRELOAD_MJS.encode("utf-8")
                pi = tarfile.TarInfo(name="muse-app/android-preload.mjs")
                pi.size = len(pb)
                pi.mode = 0o644
                tout.addfile(pi, io.BytesIO(pb))

                for pkg_name in ("daemon", "server"):
                    pkg_json = (helicon_src / f"packages/{pkg_name}/package.json").read_bytes()
                    ji = tarfile.TarInfo(name=f"muse-app/packages/{pkg_name}/package.json")
                    ji.size = len(pkg_json)
                    ji.mode = 0o644
                    tout.addfile(ji, io.BytesIO(pkg_json))
                    add_dir_tree(tout, helicon_src / f"packages/{pkg_name}/dist", f"muse-app/packages/{pkg_name}/dist")

                dj = (helicon_src / "packages/daemon/package.json").read_bytes()
                dji = tarfile.TarInfo(name="muse-app/node_modules/@helicon/daemon/package.json")
                dji.size = len(dj)
                dji.mode = 0o644
                tout.addfile(dji, io.BytesIO(dj))
                add_dir_tree(tout, helicon_src / "packages/daemon/dist", "muse-app/node_modules/@helicon/daemon/dist")

                for dep_arc, dep_src in [
                    ("muse-app/node_modules/@muse-code/sdk", helicon_src / "node_modules/@muse-code/sdk"),
                    ("muse-app/node_modules/@harjjotsinghh/aonia", helicon_src / "node_modules/@harjjotsinghh/aonia"),
                ]:
                    pj = (dep_src / "package.json").read_bytes()
                    ti = tarfile.TarInfo(name=f"{dep_arc}/package.json")
                    ti.size = len(pj)
                    ti.mode = 0o644
                    tout.addfile(ti, io.BytesIO(pj))
                    add_dir_tree(tout, dep_src / "dist", f"{dep_arc}/dist")

                add_dir_tree(tout, helicon_src / "apps/web/dist", "muse-app/web")

    os.replace(tmp, dst)
    sha = sha256_file(dst)
    (PROJECT / "core/muse-core.tar.zst.sha256").write_text(f"{sha}  muse-core.tar.zst\n", encoding="utf-8")
    print(f"[core] Built {dst.name}: {dst.stat().st_size/1048576:.2f} MiB | SHA-256: {sha} ({time.time()-t0:.1f}s)", flush=True)


if __name__ == "__main__":
    build_core()
