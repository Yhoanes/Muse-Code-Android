# Muse Code for Android

You are running natively on **ARM64 Android** inside `Muse Code for Android` (`com.mc.ide`, unofficial community client powered by Meta's native `muse-aarch64-linux` CLI and MIT Helicon UI).

- **Environment:** Zero-PRoot Bionic userspace at `$PREFIX` (`bash`, `git`, `rg`, `pkg`, `mc-box`), plus `SSL_CERT_FILE` and Android DNS resolution via `$HOME/etc/resolv.conf`.
- **Sandbox:** `muse serve --disable-sandbox` is enabled because unrooted Android lacks Linux user namespaces / `bwrap`. User approval prompts remain active.
- **MCP & Skills:** Configured in `~/.config/muse/settings.json` (`mcpServers`, with `"schema_version": 1`) and `~/.agents/skills/`.
- **Shared Storage:** Accessible under `/storage/emulated/0/` once granted by Android SAF/storage permissions.
