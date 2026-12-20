# Helicon Android Patches (`v0.23.8`)

Small Android-specific patches applied on top of upstream MIT **[Helicon](https://github.com/HarjjotSinghh/helicon)** `v0.23.8` before packing `core/muse-core.tar.zst`:

## 1. Restart unauthenticated `muse.elf` hosts after OAuth device login
File: `packages/server/src/server.ts` (`startAndroidDefaultLogin`, `child.on("close")`)

When `muse login` exits with code `0`, queue `restartHosts()` on `this.restartChain` **before** flipping `androidLoginState.status` to `"success"` so immediate `GET /api/models` requests wait for the unauthenticated host to close and spawn an authenticated host:

```ts
if (codeNum === 0) {
  this.envCache = null;
  const run = this.restartChain.then(() => this.restartHosts());
  this.restartChain = run.catch(() => undefined);
  this.androidLoginState = {
    ...this.androidLoginState,
    status: "success",
    error: null,
  };
}
```

## 2. Reload models immediately after environment recheck
File: `packages/ui/src/model/controller.ts` (`recheckEnvironment`)

```ts
const env = await this.client.probeEnvironment(true);
this.update((s) => ({ ...s, env }));
if (env.museFound && env.museSignedIn !== false && this.state.models.length === 0) {
  void this.loadModels();
}
```

## 3. Android runtime notes
- `muse serve --disable-sandbox` is kept enabled on Android because unrooted Android kernels disallow Linux user namespaces / `bwrap`.
- `bootstrap.tar.zst` keeps all internal symlinks relative (`0` absolute symlinks) so `libmc_bootstrap.so` extracts cleanly under Zip-Slip validation.
- `android-preload.mjs` shims `fs.link` / `fs.linkSync` / `fs.promises.link` to fall back to copy on `EACCES`/`EPERM`/`EXDEV`.
