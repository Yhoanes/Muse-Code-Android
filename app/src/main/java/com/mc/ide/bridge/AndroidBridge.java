package com.mc.ide.bridge;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.mc.ide.oauth.OAuthManager;
import com.mc.ide.runtime.RuntimeConfig;
import com.mc.ide.runtime.RuntimeManager;
import com.mc.ide.shell.ShizukuBridge;
import com.mc.ide.theme.ThemeManager;
import com.mc.ide.ui.MainActivity;
import com.mc.ide.ui.download.FileDownloader;
import com.mc.ide.update.AppUpdateManager;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Capability-hardened JS bridge exposed to the WebView as {@code window.Android}.
 *
 * Security model:
 *  - Unauthenticated shell/password methods ({@code exec}, {@code shizuku}, {@code getCsrfToken})
 *    are NEVER exposed via {@code @JavascriptInterface}.
 *  - Every method requires {@code coreOriginActive == true} (verified by {@code AgyWebViewClient}).
 *  - Privileged plugin, config, OTA install, and directory actions additionally require a
 *    per-instance 256-bit capability token ({@code bridgeAuthToken}) captured inside
 *    {@code __mc_android_boot.js}'s private closure and deleted from {@code window} immediately.
 *  - Heavy plugin operations run asynchronously on background worker threads so {@code JavaBridge}
 *    never stalls UI messages.
 */
public final class AndroidBridge {

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final UiBridge ui = new UiBridge();
    private final ThemeBridge themeBridge;
    private final EngineBridge engine;
    private final EngineConfigJson config;
    private final ExternalUrlBridge external;
    private final ShellBridge shell;
    private final NotificationBridge notification;
    private final String bridgeAuthToken;
    private final String rawInterfaceName;
    private volatile boolean coreOriginActive = false;
    private final java.util.concurrent.atomic.AtomicBoolean startupPluginSyncScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public AndroidBridge(Context context, RuntimeManager runtime,
                         ShizukuBridge shizuku, OAuthManager oauth,
                         ThemeManager theme) {
        Context appContext = context.getApplicationContext();
        this.appContext = appContext;
        this.themeBridge = new ThemeBridge(theme);
        this.engine = new EngineBridge(runtime);
        this.config = new EngineConfigJson(appContext, runtime, engine, shizuku, themeBridge);
        this.external = new ExternalUrlBridge(appContext, oauth);
        this.shell = new ShellBridge(shizuku);
        this.notification = new NotificationBridge(appContext, shizuku);
        this.bridgeAuthToken = generateCapabilityToken();
        this.rawInterfaceName = generateRandomBindingName();
    }

    private static String generateCapabilityToken() {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : raw) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static String generateRandomBindingName() {
        byte[] raw = new byte[8];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder("__mc_nb_");
        for (byte b : raw) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    /** Java-only accessor (never exposed to JS). */
    public String getBridgeAuthToken() {
        return bridgeAuthToken;
    }

    /** Java-only accessor (never exposed to JS). */
    public String getRawInterfaceName() {
        return rawInterfaceName;
    }

    /** Java-only accessor (never exposed to JS). */
    public void setCoreOriginActive(boolean active) {
        this.coreOriginActive = active;
    }

    /** Java-only accessor (never exposed to JS). */
    public boolean isCoreOriginActive() {
        return coreOriginActive;
    }

    /** Java-only accessor (never exposed to JS). */
    public String getInternalConfig() {
        return config.get();
    }

    /** Java-only accessor (never exposed to JS). */
    public String getInternalCsrfToken() {
        return engine.getCsrfToken();
    }

    private boolean isAuthorized(String token) {
        if (!coreOriginActive || token == null || token.length() != bridgeAuthToken.length()) {
            return false;
        }
        return MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                bridgeAuthToken.getBytes(StandardCharsets.UTF_8));
    }

    public void setActivity(MainActivity activity) {
        ui.setActivity(activity);
    }

    @JavascriptInterface
    public void onUiReady() {
        if (!coreOriginActive) return;
        ui.onUiReady();
        if (startupPluginSyncScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(this::triggerBackgroundPluginCatalogSync, 12_000L);
        }
    }

    private void triggerBackgroundPluginCatalogSync() {
        Thread worker = new Thread(() -> {
            try {
                String raw = engine.syncCatalogAndAutoUpdatePlugins(false);
                notifyWebViewPluginsUpdatedIfNeeded(raw);
            } catch (Throwable t) {
                android.util.Log.e("AndroidBridge", "McPluginAutoSync failed", t);
                com.mc.ide.core.CrashReporter.reportNonFatal(appContext, "AndroidBridge.McPluginAutoSync", t);
            }
        }, "McPluginAutoSync");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Runs a plugin job on a daemon worker, guaranteeing the JS callback always
     * fires: an escaping Error previously killed the worker thread silently and
     * left the Web UI spinning forever with no error and no log.
     */
    private void startPluginWorker(String threadName, final String callbackId,
                                   final java.util.function.Supplier<String> job) {
        Thread worker = new Thread(() -> {
            String raw;
            try {
                raw = job.get();
            } catch (Throwable t) {
                android.util.Log.e("AndroidBridge", threadName + " failed", t);
                com.mc.ide.core.CrashReporter.reportNonFatal(appContext, "AndroidBridge." + threadName, t);
                String msg = String.valueOf(t.getMessage()).replace("\\", "\\\\").replace("\"", "'");
                raw = "{\"ok\":false,\"error\":\"Plugin operation failed: " + msg + "\"}";
            }
            emitPluginCallback(callbackId, raw);
        }, threadName);
        worker.setDaemon(true);
        worker.start();
    }

    private void notifyWebViewPluginsUpdatedIfNeeded(final String syncResultJson) {
        if (syncResultJson == null || syncResultJson.isEmpty()) return;
        final String safeDetail = JSONObject.quote(syncResultJson);
        mainHandler.post(() -> {
            MainActivity act = MainActivity.activeActivity;
            WebView wv = act != null ? act.getWebView() : null;
            if (wv != null) {
                try {
                    wv.evaluateJavascript(
                            "window.__mcOnPluginsAutoSynced&&window.__mcOnPluginsAutoSynced("
                                    + safeDetail + ");",
                            null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    @JavascriptInterface
    public void onUiError(final String errorMessage) {
        if (!coreOriginActive) return;
        ui.onUiError(errorMessage);
    }

    @JavascriptInterface
    public boolean setTheme(String mode) {
        if (!coreOriginActive) return false;
        return themeBridge.setTheme(mode);
    }

    @JavascriptInterface
    public boolean setThemeByUserAuth(final String authToken, final String mode) {
        if (!isAuthorized(authToken)) return false;
        return themeBridge.setThemeByUser(mode);
    }

    @JavascriptInterface
    public void onVisualThemeChanged(String visual) {
        if (!coreOriginActive) return;
        themeBridge.onVisualThemeChanged(visual);
    }

    @JavascriptInterface
    public String getTheme() {
        if (!coreOriginActive) return "system";
        return themeBridge.getTheme();
    }

    @JavascriptInterface
    public boolean isEngineReady() {
        if (!coreOriginActive) return false;
        return engine.isReady();
    }

    public int getEnginePort() {
        return engine.getPort();
    }

    public String getEngineBaseUrl() {
        return engine.getBaseUrl();
    }

    @JavascriptInterface
    public String getConfigAuth(String authToken) {
        if (!isAuthorized(authToken)) {
            return "{}";
        }
        return config.get();
    }

    @JavascriptInterface
    public void openUrlAuth(String authToken, String url) {
        if (!isAuthorized(authToken) || url == null) return;
        String trimmed = url.trim();
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return;
        external.open(trimmed);
    }

    @JavascriptInterface
    public boolean shizukuAvailable() {
        if (!coreOriginActive) return false;
        return shell.available();
    }

    @JavascriptInterface
    public boolean postNotificationAuth(String authToken, String title, String message, String tag) {
        if (!isAuthorized(authToken)) return false;
        return notification.post(title, message, tag);
    }

    @JavascriptInterface
    public void saveBlobAuth(String authToken, String base64Data, String filename, String mimeType) {
        if (!isAuthorized(authToken) || base64Data == null || base64Data.length() > 180_000_000) {
            return;
        }
        if (MainActivity.activeActivity != null) {
            FileDownloader.handleBlobData(
                    MainActivity.activeActivity, base64Data, filename, mimeType);
        }
    }

    @JavascriptInterface
    public String getPluginsCatalogJson() {
        if (!coreOriginActive) return "{\"plugins\":[]}";
        return engine.getPluginsCatalogJson();
    }

    @JavascriptInterface
    public void fetchPluginsCatalogAsync(final String authToken,
                                         final String callbackId,
                                         final boolean forceRefresh) {
        if (!isAuthorized(authToken)) {
            android.util.Log.w("EngineBridge", "fetchPluginsCatalogAsync unauthorized (coreOriginActive=" + coreOriginActive + ")");
            emitPluginCallback(callbackId, "{\"plugins\":[],\"error\":\"Unauthorized\"}");
            return;
        }
        Thread worker = new Thread(() -> {
            android.util.Log.i("EngineBridge", "fetchPluginsCatalogAsync start force=" + forceRefresh);
            String raw = engine.fetchLivePluginsCatalogJson(forceRefresh);
            android.util.Log.i("EngineBridge", "fetchPluginsCatalogAsync done len=" + (raw != null ? raw.length() : -1));
            emitPluginCallback(callbackId, raw);
        }, "McCatalogFetch");
        worker.setDaemon(true);
        worker.start();
    }

    @JavascriptInterface
    public String listAndroidPluginsAuth(String authToken) {
        if (!isAuthorized(authToken)) {
            return "{}";
        }
        return engine.listAndroidPlugins();
    }

    @JavascriptInterface
    public boolean isPluginAutoUpdateEnabledAuth(String authToken) {
        if (!isAuthorized(authToken)) {
            return true;
        }
        return engine.isPluginAutoUpdateEnabled();
    }

    @JavascriptInterface
    public boolean setPluginAutoUpdateEnabledAuth(String authToken, boolean enabled) {
        if (!isAuthorized(authToken)) {
            return false;
        }
        return engine.setPluginAutoUpdateEnabled(enabled);
    }

    @JavascriptInterface
    public void syncAndAutoUpdatePluginsAsync(final String authToken,
                                              final String callbackId,
                                              final boolean forceRefresh) {
        if (!isAuthorized(authToken)) {
            emitPluginCallback(callbackId, "{\"ok\":false,\"error\":\"Unauthorized\"}");
            return;
        }
        startPluginWorker("McPluginAutoUpdate", callbackId, () -> {
            String raw = engine.syncCatalogAndAutoUpdatePlugins(forceRefresh);
            notifyWebViewPluginsUpdatedIfNeeded(raw);
            return raw;
        });
    }

    private void emitPluginCallback(final String callbackId, final String resultJson) {
        if (callbackId == null || callbackId.isEmpty()) {
            return;
        }
        final String safeCb = JSONObject.quote(callbackId);
        final String safeRes = JSONObject.quote(resultJson != null ? resultJson : "{}");
        mainHandler.post(() -> {
            MainActivity act = MainActivity.activeActivity;
            WebView wv = act != null ? act.getWebView() : null;
            if (wv == null) {
                android.util.Log.w("EngineBridge", "emitPluginCallback dropped (no active WebView): " + callbackId);
                return;
            }
            try {
                wv.evaluateJavascript(
                        "window.__mcOnPluginOpDone&&window.__mcOnPluginOpDone("
                                + safeCb + "," + safeRes + ");",
                        null);
            } catch (Throwable t) {
                android.util.Log.e("EngineBridge", "emitPluginCallback failed", t);
            }
        });
    }

    @JavascriptInterface
    public void installMarketplacePluginAsync(final String authToken,
                                              final String callbackId,
                                              final String pluginName,
                                              final String archiveUrl,
                                              final String catalogId,
                                              final String marketplace,
                                              final String version) {
        if (!isAuthorized(authToken)) {
            emitPluginCallback(callbackId, "{\"ok\":false,\"error\":\"Unauthorized bridge request\"}");
            return;
        }
        startPluginWorker("OcPluginInstall", callbackId,
                () -> engine.installMarketplacePlugin(pluginName, archiveUrl, catalogId, marketplace, version));
    }

    @JavascriptInterface
    public void toggleAndroidPluginAsync(final String authToken,
                                         final String callbackId,
                                         final String pluginName,
                                         final boolean enabled) {
        if (!isAuthorized(authToken)) {
            emitPluginCallback(callbackId, "{\"ok\":false,\"error\":\"Unauthorized bridge request\"}");
            return;
        }
        startPluginWorker("OcPluginToggle", callbackId,
                () -> engine.toggleAndroidPlugin(pluginName, enabled));
    }

    @JavascriptInterface
    public void uninstallMarketplacePluginAsync(final String authToken,
                                                final String callbackId,
                                                final String pluginName) {
        if (!isAuthorized(authToken)) {
            emitPluginCallback(callbackId, "{\"ok\":false,\"error\":\"Unauthorized bridge request\"}");
            return;
        }
        startPluginWorker("OcPluginUninstall", callbackId,
                () -> "{\"ok\":" + engine.uninstallMarketplacePlugin(pluginName) + "}");
    }

    @JavascriptInterface
    public String getMicAccessStatus() {
        if (!coreOriginActive) return "denied";
        try {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) {
                return "granted";
            }
            MainActivity act = MainActivity.activeActivity;
            Context ctx = act != null ? act : appContext;
            if (ctx != null && ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return "granted";
            }
            return "not-determined";
        } catch (Throwable t) {
            return "not-determined";
        }
    }

    @JavascriptInterface
    public void requestMicAccess(final String callbackId) {
        if (!coreOriginActive) return;
        MainActivity act = MainActivity.activeActivity;
        if (act != null) {
            act.requestMicAccessFromJs(callbackId);
        }
    }

    @JavascriptInterface
    public void openAppSettingsAuth(String authToken) {
        if (!isAuthorized(authToken)) return;
        try {
            MainActivity act = MainActivity.activeActivity;
            Context ctx = act != null ? act : appContext;
            if (ctx != null) {
                android.content.Intent intent = new android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                intent.setData(android.net.Uri.parse("package:" + ctx.getPackageName()));
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(intent);
            }
        } catch (Throwable ignored) {
        }
    }

    @JavascriptInterface
    public String getAppVersion() {
        if (!coreOriginActive) return RuntimeConfig.CORE_VERSION;
        try {
            return AppUpdateManager.getInstance(appContext).getInstalledVersion();
        } catch (Throwable t) {
            return RuntimeConfig.CORE_VERSION;
        }
    }

    @JavascriptInterface
    public String getUpdateStateJson() {
        if (!coreOriginActive) return "{\"type\":\"idle\"}";
        try {
            return AppUpdateManager.getInstance(appContext).getStateJson();
        } catch (Throwable t) {
            return "{\"type\":\"idle\"}";
        }
    }

    @JavascriptInterface
    public void checkForAppUpdates(boolean manual) {
        if (!coreOriginActive) return;
        try {
            AppUpdateManager.getInstance(appContext).checkForUpdates(manual);
        } catch (Throwable ignored) {
        }
    }

    @JavascriptInterface
    public void applyAppUpdateAuth(String authToken) {
        if (!isAuthorized(authToken)) return;
        try {
            AppUpdateManager.getInstance(appContext).applyUpdate();
        } catch (Throwable ignored) {
        }
    }

    @JavascriptInterface
    public String getExternalStoragePath() {
        if (!coreOriginActive) return "/storage/emulated/0";
        try {
            java.io.File ext = android.os.Environment.getExternalStorageDirectory();
            if (ext != null) {
                return ext.getAbsolutePath();
            }
        } catch (Throwable ignored) {
        }
        return "/storage/emulated/0";
    }

    @JavascriptInterface
    public void pickProjectDirectoryAuth(final String authToken, final String callbackId) {
        MainActivity act = MainActivity.activeActivity;
        if (!isAuthorized(authToken) || act == null) {
            if (act != null && act.getWebView() != null && callbackId != null) {
                final String safeId = JSONObject.quote(callbackId);
                mainHandler.post(() -> {
                    try {
                        act.getWebView().evaluateJavascript(
                                "window.__mcOnDirectoryPicked&&window.__mcOnDirectoryPicked(" + safeId + ",'');", null);
                    } catch (Throwable ignored) {
                    }
                });
            }
            return;
        }
        act.pickProjectDirectoryFromJs(callbackId);
    }

    @JavascriptInterface
    public String createProjectDirectoryAuth(String authToken, String parentPath, String folderName) {
        if (!isAuthorized(authToken)) {
            return jsonError("Unauthorized bridge request");
        }
        try {
            if (folderName == null || folderName.trim().isEmpty()) {
                return jsonError("Empty folder name");
            }
            String cleanName = folderName.trim().replace('\\', '/');
            if (cleanName.contains("..") || cleanName.indexOf('/') >= 0 || cleanName.indexOf('\0') >= 0) {
                return jsonError("Invalid folder name");
            }
            String extRoot = getExternalStoragePath();
            String base = (parentPath == null || parentPath.trim().isEmpty())
                    ? extRoot + "/Documents"
                    : parentPath.trim();
            java.io.File target = new java.io.File(base, cleanName).getCanonicalFile();
            String canonTarget = target.getPath();
            String canonExt = new java.io.File(extRoot).getCanonicalPath();
            String canonInternalWs = new java.io.File(appContext.getFilesDir(), "workspace").getCanonicalPath();
            boolean allowed = canonTarget.startsWith(canonExt + java.io.File.separator)
                    || canonTarget.equals(canonInternalWs)
                    || canonTarget.startsWith(canonInternalWs + java.io.File.separator);
            if (!allowed) {
                return jsonError("Parent directory must reside inside shared storage or workspace");
            }
            if (!target.exists() && !target.mkdirs()) {
                return jsonError("Cannot create directory: " + target.getAbsolutePath());
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("path", target.getAbsolutePath());
            return out.toString();
        } catch (Throwable t) {
            return jsonError(String.valueOf(t.getMessage()));
        }
    }

    @JavascriptInterface
    public boolean hasMetaApiKeyAuth(String authToken) {
        if (!isAuthorized(authToken)) return false;
        return com.mc.ide.security.SecretStore.hasMetaApiKey(appContext);
    }

    @JavascriptInterface
    public boolean setMetaApiKeyAuth(String authToken, String apiKey) {
        if (!isAuthorized(authToken)) return false;
        boolean ok = com.mc.ide.security.SecretStore.setMetaApiKey(appContext, apiKey);
        if (ok) {
            restartCoreInternal();
        }
        return ok;
    }

    @JavascriptInterface
    public void clearMetaApiKeyAuth(String authToken) {
        if (!isAuthorized(authToken)) return;
        com.mc.ide.security.SecretStore.clearMetaApiKey(appContext);
        restartCoreInternal();
    }

    @JavascriptInterface
    public void restartCoreAuth(String authToken) {
        if (!isAuthorized(authToken)) return;
        restartCoreInternal();
    }

    private void restartCoreInternal() {
        mainHandler.post(() -> {
            try {
                com.mc.ide.core.CoreServiceLauncher.stop(appContext);
            } catch (Throwable ignored) {
            }
            mainHandler.postDelayed(() -> {
                try {
                    com.mc.ide.core.CoreServiceLauncher.start(appContext);
                } catch (Throwable ignored) {
                }
            }, 350L);
        });
    }

    private static String jsonError(String message) {
        try {
            JSONObject err = new JSONObject();
            err.put("ok", false);
            err.put("error", message != null ? message : "Unknown error");
            return err.toString();
        } catch (Exception ignored) {
            return "{\"ok\":false,\"error\":\"Bridge error\"}";
        }
    }
}
