<div align="center">

  <br/>

  <img src="web/muse-icon.png" alt="Muse Code for Android Logo" width="96" height="96" style="border-radius: 22px; margin-bottom: 12px;" />

  <h1 align="center">Muse Code for Android</h1>

  <p><font color="#7d8590">Unofficial native <b>ARM64</b> Android client for Meta's <b>Muse Code</b> CLI, powered by the open-source MIT <b>Helicon</b> Web UI &amp; server — engineered by <a href="https://github.com/Yhoanes"><b>Yhoanes</b></a> (zero PRoot/Termux virtualization overhead).</font></p>

  <p>
    <code>v1.5.1-r2</code> &nbsp;&bull;&nbsp;
    <code>Android 9.0+ (API 28+)</code> &nbsp;&bull;&nbsp;
    <code>ARM64 v8.0-A+</code> &nbsp;&bull;&nbsp;
    <code>Muse Code v1.5.1-R11278.1</code> &nbsp;&bull;&nbsp;
    <code>Helicon UI v0.23.8 (MIT)</code> &nbsp;&bull;&nbsp;
    <code>17 ARM64 MCP Plugins</code> &nbsp;&bull;&nbsp;
    <code>Keystore Vault + OAuth</code> &nbsp;&bull;&nbsp;
    <code>BY-NC / Apache 2.0</code>
  </p>

  <p>
    <a href="https://yhoanes.github.io/muse-android/"><b>Official Website</b></a> &nbsp;&bull;&nbsp;
    <a href="https://github.com/Yhoanes/Muse-Code-Android/releases/latest"><b>Download Signed APK (v1.5.1-r2)</b></a> &nbsp;&bull;&nbsp;
    <a href="https://github.com/Yhoanes/antigravity-android-plugins"><b>ARM64 Plugin Marketplace</b></a>
  </p>

  <!-- arm64-suite-badges -->
  <p align="center">
    <a href="https://yhoanes.github.io/muse-android/"><img src="https://img.shields.io/badge/Website-yhoanes.github.io-5e9eff?style=flat-square&amp;labelColor=0d1117" alt="Official Website" /></a>
    <a href="https://github.com/Yhoanes/Muse-Code-Android/releases/latest"><img src="https://img.shields.io/github/v/release/Yhoanes/Muse-Code-Android?label=APK%20Release&amp;color=34d399&amp;labelColor=0d1117&amp;style=flat-square" alt="Latest APK Release" /></a>
    <a href="https://discord.gg/BuMGkGCtBv"><img src="https://img.shields.io/badge/Discord-ARM64%20%26%20AI%20Lab-5865F2?style=flat-square&amp;logo=discord&amp;logoColor=white&amp;labelColor=0d1117" alt="Discord Community" /></a>
    <a href="https://yhoanes.github.io/#support"><img src="https://img.shields.io/badge/Sponsor-USDT%20%C2%B7%20Binance-4c8dff?style=flat-square&amp;logo=tether&amp;logoColor=white&amp;labelColor=0d1117" alt="Sponsor Project" /></a>
  </p>

  <br/>

  <!-- Hero Visual -->
  <img alt="Muse Code for Android live model picker showing Muse Wonder, Ember, and Spark models" src="docs/screenshots/models-landscape.jpg" width="100%" style="border-radius: 14px; border: 1px solid rgba(128, 128, 128, 0.2); box-shadow: 0 12px 32px rgba(0, 0, 0, 0.35);" />
  <p align="center"><font size="2" color="#7d8590">Muse Code for Android running natively on ARM64 with live model selection (Muse Wonder 1.0, Wonder Full, Ember 1.1/1.0, Spark 1.3), Helicon UI (MIT), and automatic post-login model loading</font></p>

</div>

> [!NOTE]
> **Unofficial community client.** Not affiliated with, endorsed by, or sponsored by Meta. No credentials, tokens, or API keys are bundled.

---

## Key Capabilities

<table width="100%" style="border-collapse: separate; border-spacing: 8px; border: none;">
  <tr>
    <td width="50%" valign="top" style="border: 1px solid rgba(128, 128, 128, 0.2); border-radius: 12px; padding: 16px;">
      <p><font size="4"><b>Zero-PRoot Native ARM64 Execution</b></font></p>
      <p><font color="#7d8590">Runs Meta's static AArch64 <code>muse.elf</code> binary, Node.js <code>v24.22.3</code> (<code>node:sqlite</code>), and an isolated <code>glibc 2.44</code> runtime directly via <code>execve()</code> (<code>targetSdkVersion=28</code>, 16 KB page-size aligned, ARMv8.0-A compatible).</font></p>
    </td>
    <td width="50%" valign="top" style="border: 1px solid rgba(128, 128, 128, 0.2); border-radius: 12px; padding: 16px;">
      <p><font size="4"><b>Deterministic Android Binary Patches</b></font></p>
      <p><font color="#7d8590">Redirects musl DNS/hosts lookups into app storage (<code>patch_muse_dns.py</code>), replaces seccomp-trapped syscalls with <code>-ENOSYS</code> (<code>patch_muse_seccomp.py</code>), and handles Android SELinux <code>O_PATH</code> root traversal &amp; <code>/etc</code> symlinks (<code>patch_muse_root_opath.py</code>).</font></p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top" style="border: 1px solid rgba(128, 128, 128, 0.2); border-radius: 12px; padding: 16px;">
      <p><font size="4"><b>Helicon IDE UI &amp; Keystore Vault</b></font></p>
      <p><font color="#7d8590">Responsive projects sidebar, session history &amp; resume, inline diffs, approvals, <code>/goal</code> steering, Pure Black OLED mode, SAF folder picker, browser OAuth device-code login (with auto host restart), and hardware-backed <code>AES-256-GCM</code> <code>META_API_KEY</code> vault.</font></p>
    </td>
    <td width="50%" valign="top" style="border: 1px solid rgba(128, 128, 128, 0.2); border-radius: 12px; padding: 16px;">
      <p><font size="4"><b>1-Tap ARM64 MCP Marketplace &amp; Fast Bootstrap</b></font></p>
      <p><font color="#7d8590">Syncs <b>17 native Rust ARM64 MCP plugins</b> and skills into <code>~/.config/muse/settings.json</code> (with <code>schema_version: 1</code> enforcement &amp; auto-repair) and extracts bundled <code>.tar.zst</code> archives via memory-mapped Rust JNI (<code>libmc_bootstrap.so</code>).</font></p>
    </td>
  </tr>
</table>

---

## Visual Walkthrough

| Welcome &amp; Sign In | Settings &amp; Appearance |
| :---: | :---: |
| ![Welcome and sign in screen](docs/screenshots/welcome-landscape.jpg) | ![Settings and appearance screen](docs/screenshots/settings-appearance.png) |

<p align="center">
  <img alt="ARM64 MCP Plugins Marketplace" src="docs/screenshots/plugins-marketplace.jpg" width="60%" style="border-radius: 12px; border: 1px solid rgba(128, 128, 128, 0.2); box-shadow: 0 8px 24px rgba(0, 0, 0, 0.25);" />
  <br/>
  <font size="2" color="#7d8590">Live ARM64 MCP Plugins Marketplace (17 plugins from GitHub) with 1-tap install and uninstall</font>
</p>

---

## Installation

1. **Requirements:** Android 9.0+ (`API 28+`), `arm64-v8a` device, and a Meta account with Muse Code access (or a `META_API_KEY`).
2. Download and install `MuseCode-v1.5.1-r2.apk` from Releases (accept Google Play Protect / *Install anyway* if prompted).
3. Grant **All files access** when Android opens the storage permission screen so Muse can read and edit your project folders.
4. Choose **Sign in with Meta** (opens your browser for device-code OAuth) or tap **Set META_API_KEY** in the Android Keystore vault.
5. Add a project folder (e.g., `/sdcard/Documents/MuseCode`) via **Browse** and start a thread.

### Release Integrity (`v1.5.1-r2`)

| Artifact | Value |
| :--- | :--- |
| APK Size | `177.30 MiB` (`MuseCode-v1.5.1-r2.apk`) |
| APK SHA-256 | `f90a8badafe745f728b9fe71e7d4435093cdb66abc4009ffdfacf566469f82f9` |
| Signing Cert SHA-256 | `57f8eeba1831682f87c7451fb5e26abb33535416ffcb9f7589257c5c74d179ec` (RSA-4096, APK v3) |
| `muse-core.tar.zst` SHA-256 | `29923a7f04ac89f1a6b20dfa6443ac2e0172331ee41f72183ba56261e8274b32` |

---

## Repository Structure

```text
Muse-Code-Android/
├── app/          # Android host, WebView, OAuth bridge, Keystore vault & MCP manager
├── build/tools/  # Config generator, archive builder & ARM64 binary patch scripts
├── config/       # Centralized build configuration (app.env)
├── core/         # Seed files, runtime tools, TLS certs & bundled skills
├── docs/         # Architecture docs, Helicon Android patch notes & screenshots
├── env/          # Bionic bootstrap archive (relative symlinks) & overlays
├── tools/        # Build jars & native Rust JNI extractor source (libmc_bootstrap.so)
└── web/          # Android WebView bridge script, plugin catalog & original M icon
```

---

## Build from Source

```bash
# 1. Optional: repack core/muse-core.tar.zst (see docs/HELICON_ANDROID_PATCH.md)
MC_NODE_CORE_ARCHIVE=/path/to/node24-glibc244.tar.zst \
MC_MUSE_ELF=/path/to/patched-muse.elf \
MC_HELICON_SRC=/path/to/helicon \
python build/tools/build_archives.py

# 2. Build the production APK (requires ../.muse-keystore/keystore.env or MC_RELEASE_KEYSTORE_ENV)
python build.py

# 3. Build a side-by-side dev APK
python build.py --dev
```

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) and [docs/HELICON_ANDROID_PATCH.md](docs/HELICON_ANDROID_PATCH.md) for patch details and architecture notes.

---

## Notes &amp; Limitations

- **Sandboxing:** `muse serve --disable-sandbox` stays enabled on unrooted Android because Android kernels restrict Linux user namespaces / `bwrap`. Tool approval prompts remain available inside the UI.
- **Billing (`HTTP 402`):** A `Billing verification failed` response comes directly from Meta's API servers when your Meta team does not have active billing configured at `https://dev.meta.ai/billing/`.
- **Cron timezone warning:** Android ships timezones in a single `tzdata` container rather than `/usr/share/zoneinfo/*`, so `tbh-cron` logs a benign warning that does not affect chats or tools.
- **Desktop-only features:** SSH hosts, OS file-manager reveal (`revealPath`), and desktop auto-updaters are not applicable on Android.

---

## Acknowledgments &amp; Third-Party Components

- UI &amp; MSP server powered by **[Helicon](https://github.com/HarjjotSinghh/helicon)** (`v0.23.8`, MIT License, © Harjot Singh Rana and contributors).
- Connects to Meta's **Muse Code CLI** via the official MIT **[@muse-code/sdk](https://github.com/meta-models/muse-code-sdk)** and **[@harjjotsinghh/aonia](https://github.com/HarjjotSinghh/aonia)**.
- "Muse" and "Muse Code" are trademarks of Meta. This project uses an original "M" icon and is an independent, unofficial community client.
- Third-party open-source components retain their respective upstream licenses (see [NOTICE](NOTICE)).

---

## License, Copyright &amp; Attribution Terms

**Copyright &copy; 2026 [Yhoanes](https://github.com/Yhoanes)** (Muse Code for Android host architecture, Rust `libmc_bootstrap.so` integration, `mc-box` runtime, deterministic Android binary patch scripts, MCP hub integration, documentation, original visual assets, and compiled APK distributions).

Pursuant to **Section 4 of the Apache License, Version 2.0**, this Work is licensed under the **Open-Source Non-Commercial &amp; Mandatory Attribution License (`BY-NC`)** (see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE) for full terms):

* **Allowed:** Personal, educational, research, and non-commercial use, study, modification, and redistribution.
* **Mandatory Attribution (`BY`):** Any fork, copy, redistribution, modified version, or binary/APK distribution **must** retain [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE) intact, visibly credit **Yhoanes** as the original creator, and include a clickable link to [https://github.com/Yhoanes/Muse-Code-Android](https://github.com/Yhoanes/Muse-Code-Android).
* **Strict Non-Commercial Restriction (`NC`):** Selling, monetizing, charging any fee, paywall, or subscription, bundling in commercial hardware/software/services, or removing/obscuring attribution is **strictly prohibited** without prior written authorization from **Yhoanes**.

<div align="center">
  <p><font color="#7d8590">Copyright &copy; 2026 <a href="https://github.com/Yhoanes">Yhoanes</a> &nbsp;&bull;&nbsp; <a href="https://yhoanes.github.io/muse-android/">Website</a> &nbsp;&bull;&nbsp; <a href="https://yhoanes.github.io/#support">Sponsor / Donate</a> &nbsp;&bull;&nbsp; <a href="LICENSE">Non-Commercial &amp; Attribution License (BY-NC)</a></font></p>
</div>
