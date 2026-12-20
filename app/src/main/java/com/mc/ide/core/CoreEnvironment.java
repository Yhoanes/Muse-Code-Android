package com.mc.ide.core;

import android.util.Log;

import com.mc.ide.install.EnvInstaller;
import com.mc.ide.runtime.RuntimeManager;
import com.mc.ide.security.SecretStore;
import com.mc.ide.util.AtomicFileWriter;
import com.mc.ide.util.IoUtil;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.util.Map;

/** Builds the clean Android ARM64 ProcessBuilder environment for Helicon + Muse Code host. */
public final class CoreEnvironment {

    private CoreEnvironment() {
    }

    public static void apply(RuntimeManager runtime, ProcessBuilder pb) {
        Map<String, String> env = pb.environment();
        File filesDir = runtime.appContext().getFilesDir();
        File bin = runtime.getBinDir();
        File cert = runtime.getCertFile();
        File museConfigDir = runtime.getMuseDir();
        File prefix = EnvInstaller.prefix(runtime.appContext());
        File prefixBin = new File(prefix, "bin");
        File tmpDir = new File(prefix, "tmp");
        if (!tmpDir.isDirectory()) {
            tmpDir.mkdirs();
        }
        File localBin = new File(filesDir, ".local/bin");
        if (!localBin.isDirectory()) {
            localBin.mkdirs();
        }
        if (!museConfigDir.isDirectory()) {
            museConfigDir.mkdirs();
        }
        ensureMuseSettingsSchema(museConfigDir);
        File etcDir = new File(filesDir, "etc");
        if (!etcDir.isDirectory()) {
            etcDir.mkdirs();
        }

        File xdgConfig = new File(filesDir, ".config");
        File xdgData = new File(filesDir, ".local/share");
        File xdgState = new File(filesDir, ".local/state");
        File cacheRoot = new File(filesDir, ".cache");
        File v8CacheDir = new File(cacheRoot, "v8-compile-cache");
        v8CacheDir.mkdirs();

        env.put("HOME", filesDir.getAbsolutePath());
        env.put("PREFIX", prefix.getAbsolutePath());
        env.put("TMPDIR", tmpDir.getAbsolutePath());
        env.put("XDG_CONFIG_HOME", xdgConfig.getAbsolutePath());
        env.put("XDG_DATA_HOME", xdgData.getAbsolutePath());
        env.put("XDG_STATE_HOME", xdgState.getAbsolutePath());
        env.put("XDG_CACHE_HOME", cacheRoot.getAbsolutePath());
        env.put("NODE_COMPILE_CACHE", v8CacheDir.getAbsolutePath());

        env.put("MUSE_SERVER_AUTH_TOKEN", runtime.getCsrfToken());
        env.put("MUSE_AUTH_PATH", new File(museConfigDir, "auth.json").getAbsolutePath());
        env.put("MUSE_BIN", new File(bin, "muse.elf").getAbsolutePath());
        env.put("MUSE_NO_AUTO_UPDATE", "1");
        env.put("MUSE_ANDROID_PKG", runtime.appContext().getPackageName());
        env.put("MUSE_OAUTH_SCHEME", com.mc.ide.BuildConfig.OAUTH_SCHEME);

        // Hardware-backed Android Keystore AES-256-GCM META_API_KEY (optional; takes priority over OAuth).
        String apiKey = SecretStore.getMetaApiKey(runtime.appContext());
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            env.put("META_API_KEY", apiKey.trim());
        } else {
            env.remove("META_API_KEY");
        }

        File defaultWs = runtime.getDefaultWorkspaceDir();
        if (defaultWs != null && defaultWs.isDirectory()) {
            env.put("MUSE_SERVER_WORKSPACE", defaultWs.getAbsolutePath());
        }

        env.put("SSL_CERT_FILE", cert.getAbsolutePath());
        env.put("SSL_CERT_DIR", cert.getParentFile().getAbsolutePath());
        env.put("CURL_CA_BUNDLE", cert.getAbsolutePath());
        env.put("GIT_SSL_CAINFO", cert.getAbsolutePath());
        env.put("NODE_EXTRA_CA_CERTS", cert.getAbsolutePath());
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        File gitCore = new File(prefix, "libexec/git-core");
        if (gitCore.isDirectory()) {
            env.put("GIT_EXEC_PATH", gitCore.getAbsolutePath());
        }
        File opensslCnf = new File(prefix, "etc/tls/openssl.cnf");
        if (opensslCnf.isFile()) {
            env.put("OPENSSL_CONF", opensslCnf.getAbsolutePath());
        }

        String sysPath = env.get("PATH");
        String basePath = bin.getAbsolutePath()
                + File.pathSeparator + prefixBin.getAbsolutePath()
                + File.pathSeparator + localBin.getAbsolutePath();
        env.put("PATH", (sysPath == null || sysPath.isEmpty())
                ? basePath + ":/system/bin"
                : basePath + File.pathSeparator + sysPath);

        env.put("SHELL", new File(bin, "bash").getAbsolutePath());
        env.put("BROWSER", new File(bin, "xdg-open").getAbsolutePath());
        String chromeShim = new File(bin, "chrome").getAbsolutePath();
        env.put("CHROME_PATH", chromeShim);
        env.put("PUPPETEER_EXECUTABLE_PATH", chromeShim);
        env.put("TERM", "xterm-256color");
        env.put("COLORTERM", "truecolor");
        env.put("LANG", "C.UTF-8");

        File preloadMjs = new File(runtime.getRuntimeDir(), "muse-app/android-preload.mjs");
        if (preloadMjs.isFile()) {
            env.put("NODE_OPTIONS", "--import " + preloadMjs.getAbsolutePath());
        }
        env.remove("LD_PRELOAD");
        env.remove("LD_LIBRARY_PATH");
    }

    /** Backfills {@code schema_version: 1} if an older settings.json omitted it so muse serve starts cleanly. */
    private static void ensureMuseSettingsSchema(File museConfigDir) {
        File settingsFile = new File(museConfigDir, "settings.json");
        if (!settingsFile.isFile()) {
            return;
        }
        try {
            String raw;
            try (FileInputStream fis = new FileInputStream(settingsFile)) {
                raw = IoUtil.readAll(fis, "UTF-8").trim();
            }
            if (raw.isEmpty()) {
                return;
            }
            JSONObject obj = new JSONObject(raw);
            if (!obj.has("schema_version")) {
                obj.put("schema_version", 1);
                AtomicFileWriter.writeText(settingsFile, obj.toString(2) + "\n");
                Log.i("CoreEnvironment", "Repaired settings.json: added schema_version=1");
            }
        } catch (Exception e) {
            Log.w("CoreEnvironment", "settings.json schema check skipped: " + e.getMessage());
        }
    }
}
