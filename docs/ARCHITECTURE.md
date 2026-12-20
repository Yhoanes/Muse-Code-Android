# Architecture Specification: Muse Code for Android (`com.mc.ide`)

> **Unofficial community client.** Not affiliated with, endorsed by, or sponsored by Meta. Combines Meta's native ARM64 `muse-aarch64-linux` binary (`v1.5.1-R11278.1`) with the open-source MIT [Helicon](https://github.com/HarjjotSinghh/helicon) (`v0.23.8`) Web UI and server.

1. **Layer 1 — Android Java 8 Host, Keystore Vault & Native Rust Bootstrap (`app/src/main/` + `tools/rust-bootstrap/`):**
   - `targetSdkVersion 28` (`minSdkVersion 28`) permits direct kernel `execve()` of `runtime/bin/muse.elf`, `runtime/bin/node.elf`, and Bionic userspace binaries (`usr/bin/*`) without Android 10+ `W^X` SELinux blocks.
   - `SecretStore` seals `META_API_KEY` (optional API key alternative to Meta OIDC browser sign-in) inside hardware-backed **Android Keystore AES-256-GCM** and injects it exclusively in memory via `ProcessBuilder.environment()`.
   - `libmc_bootstrap.so` (zero-dependency Rust JNI engine + `libzstd.so`, 16 KB page-size aligned, `-C target-feature=-lse`) `mmap`s `ZIP_STORED` `.tar.zst` archives directly out of the installed APK, verifies SHA-256 in memory, extracts `muse-core.tar.zst` and `bootstrap.tar.zst`, and rewrites 31-byte ELF prefixes in place.
   - `CoreServerService` + `CoreProcessSupervisor` supervise `muse-host`, exchange the per-boot token via `POST /api/auth` in `CoreReadyProbe` for Helicon's `helicon_token` HttpOnly cookie, verify `GET /api/android/health`, pre-cache root HTML, and wake `MainActivity`.

2. **Layer 2 — Capability-Hardened WebView & Mobile Helicon UI (`web/` + `com.mc.ide.ui.webview`):**
   - `LocalAssetServer` injects a frozen `window.Android` facade, per-session 256-bit capability token, `window.__MC_HOST_THEME__`, and `/__mc_android_boot.js` into the authenticated root document while passing Helicon assets, REST APIs, and SSE streams (`/api/events`) directly to loopback (`127.0.0.1:45277`).
   - Patched Helicon React UI (`packages/ui`) includes mobile slide-out drawer (`max-width: 767px`), Pure Black OLED mode, Android Keystore `META_API_KEY` management, SAF folder picking, live GitHub Releases OTA updater, and the 1-Tap Android ARM64 MCP Plugins Marketplace.

3. **Layer 3 — Direct-Execve Static `muse.elf` + Node v24 + Isolated `glibc 2.44` (`core/muse-core.tar.zst`):**
   - `bin/muse.elf` is Meta's static AArch64 ELF (`v1.5.1-R11278.1`, 64 KB `PT_LOAD` aligned, outline-atomics ARMv8.0-A compatible) deterministically patched by:
     - `build/tools/patch_muse_dns.py`: redirects `/etc/resolv.conf` and `/etc/hosts` `ADRP+ADD` references to `/data/data/com.mc.ide/files/etc/{resolv.conf,hosts}` (zero PRoot!).
     - `build/tools/patch_muse_seccomp.py`: replaces Android 14 `untrusted_app` seccomp-trapped syscalls (`openat2` ×8, `faccessat2` ×3, `fchmodat2` ×1) with inline `mov x0, #-38` (`-ENOSYS`) so Rust/musl cleanly take their built-in POSIX fallbacks instead of crashing with `SIGSYS`.
     - `build/tools/patch_muse_root_opath.py`: appends a 16 KiB/64 KiB-aligned `PT_LOAD` (`PF_R | PF_X`) trampoline (reusing the unused `PT_NOTE` header) so `open_ambient_dir("/")` uses `O_PATH | O_DIRECTORY | O_CLOEXEC` (bypassing Rust `std`'s `O_PATH` mask), patches `LocalRegistry`'s root and ancestor walk (`0x198877f0`, `0x19887a90`) to `O_PATH` for Android SELinux `rootfs` and `0711` dirs (`/data`, `/data/user`, `/data/user/0`, `/storage`, `/storage/emulated`), and returns `Ok(None)` from `open_system_etc_muse_dir` (`0x19e66c5c`) where Android's `/etc -> /system/etc` symlink otherwise breaks `tbh-agent-definitions`.
   - `bin/node.elf` (Node.js `v24.22.3` with built-in `node:sqlite`) runs `@helicon/server` + `@helicon/daemon` + `@muse-code/sdk` + `@harjjotsinghh/aonia` with zero native npm addons, spawning `muse.elf serve --disable-sandbox` over MSP (JSON-RPC/stdio) with user approvals enabled.

4. **Layer 4 — 10-Byte Parity Bionic Userspace & Live GitHub ARM64 Marketplace (`env/` + `~/.config/muse/`):**
   - `len("com.mc.ide") == len("com.termux") == 10` enables zero-PRoot native execution of `bash`, `git`, `rg`, `mc-box`, `pkg`, and `rish` (Shizuku).
   - 1-Tap ARM64 MCP Marketplace syncs native Rust MCP servers into `~/.config/muse/settings.json` (`mcpServers`), `~/.agents/mcp.json`, and `~/.agents/skills/`.
