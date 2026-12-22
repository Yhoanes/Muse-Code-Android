package com.mc.ide.bridge;

import android.util.Log;

import com.mc.ide.core.CoreRuntimeState;
import com.mc.ide.runtime.RuntimeManager;
import com.mc.ide.util.AtomicFileWriter;
import com.mc.ide.util.CoreUrl;
import com.mc.ide.util.FileModeUtil;
import com.mc.ide.util.IoUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Exposes Muse server state and the 1-Tap Android ARM64 MCP Plugin Marketplace engine
 * (syncing catalog.json live from Yhoanes/antigravity-android-plugins, rewriting sandbox paths
 * to com.mc.ide, running install-plugin.sh, syncing SKILL.md + rules/*.md into ~/.agents/{skills,rules},
 * and registering mcpServers in ~/.config/muse/settings.json and ~/.agents/mcp.json).
 */
public final class EngineBridge {

    private static final String TAG = "EngineBridge";
    private static final String ANDROID_PLUGINS_REPO_BASE =
            "https://raw.githubusercontent.com/Yhoanes/antigravity-android-plugins/main/plugins/";
    private static final String ANDROID_PLUGINS_CATALOG_URL =
            "https://raw.githubusercontent.com/Yhoanes/antigravity-android-plugins/main/catalog.json";
    private static final long REMOTE_CATALOG_TTL_MS = 2L * 60L * 1000L;
    private static final long MIN_AUTO_SYNC_INTERVAL_MS = 3L * 60L * 1000L;
    private static final long MAX_ZIP_DOWNLOAD_BYTES = 256L * 1024L * 1024L;
    private static final long MAX_EXTRACTED_TOTAL_BYTES = 600L * 1024L * 1024L;
    private static final int MAX_ZIP_ENTRIES = 5000;
    private static final int MAX_HOOK_OUTPUT_BYTES = 32768;
    // Package-install hooks (e.g. `pkg update && pkg install git gh`) often exceed 20s on slow mirrors.
    private static final int HOOK_TIMEOUT_SECONDS = 240;

    private final RuntimeManager runtime;
    private volatile String cachedRemoteCatalogJson = null;
    private volatile long cachedRemoteCatalogAtMs = 0L;
    private final java.util.concurrent.atomic.AtomicBoolean autoSyncInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long lastAutoSyncAtMs = 0L;

    public EngineBridge(RuntimeManager runtime) {
        this.runtime = runtime;
    }

    public boolean isReady() {
        return CoreRuntimeState.serverUrl != null;
    }

    public int getPort() {
        int live = CoreRuntimeState.httpsPort;
        return live > 0 ? live : runtime.getHttpsPort();
    }

    public String getBaseUrl() {
        return CoreUrl.baseUrl(getPort());
    }

    public String getCsrfToken() {
        String live = CoreRuntimeState.csrfToken;
        return live != null ? live : runtime.getCsrfToken();
    }

    private File getPluginHubDir() {
        File d = new File(runtime.getDshDir(), "plugins-hub");
        if (!d.isDirectory()) {
            d.mkdirs();
        }
        return d;
    }

    private File getHubStateFile() {
        return new File(runtime.getDshDir(), "android-plugins.json");
    }

    private File getClaudeJsonFile() {
        return new File(runtime.getDshDir(), "android-mcp.json");
    }

    private File getMuseSettingsFile() {
        return new File(runtime.getMuseDir(), "settings.json");
    }

    private File getAgentsMcpFile() {
        return new File(runtime.appContext().getFilesDir(), ".agents/mcp.json");
    }

    /**
     * Renders ~/.config/muse/android-mcp.json (mcpServers) into Muse's native user MCP config:
     *  1. ~/.config/muse/settings.json -> { "mcp": { "servers": { ... } } } (preserving other CLI settings)
     *  2. ~/.agents/mcp.json       -> { "mcpServers": { ... } } (cross-agent compatibility)
     */
    private void syncDshHomePatch() {
        try {
            JSONObject mcpDoc = readJsonObject(getClaudeJsonFile());
            JSONObject servers = mcpDoc.optJSONObject("mcpServers");
            JSONObject museServers = new JSONObject();
            JSONObject agentsServers = new JSONObject();

            if (servers != null) {
                Iterator<String> keys = servers.keys();
                while (keys.hasNext()) {
                    String rawName = keys.next();
                    JSONObject src = servers.optJSONObject(rawName);
                    if (src == null) continue;
                    String safeSrv = rawName.replaceAll("[^A-Za-z0-9_-]", "-");
                    if (safeSrv.length() > 48) safeSrv = safeSrv.substring(0, 48);
                    if (safeSrv.isEmpty()) continue;

                    JSONObject dst = new JSONObject();
                    String url = src.optString("url", "");
                    if (!url.isEmpty()) {
                        String tp = src.optString("type", "http");
                        dst.put("type", "sse".equalsIgnoreCase(tp) ? "sse" : "http");
                        dst.put("url", url);
                        JSONObject hdrs = src.optJSONObject("headers");
                        if (hdrs != null) dst.put("headers", hdrs);
                    } else {
                        String cmd = src.optString("command", "");
                        if (cmd.isEmpty()) continue;
                        dst.put("type", "stdio");
                        dst.put("command", cmd);
                        JSONArray args = src.optJSONArray("args");
                        dst.put("args", args != null ? args : new JSONArray());
                        JSONObject env = src.optJSONObject("env");
                        if (env != null) dst.put("env", env);
                    }
                    // Muse settings.json uses standard mcpServers entries
                    museServers.put(safeSrv, dst);
                    agentsServers.put(safeSrv, new JSONObject(dst.toString()));
                }
            }

            // 1. Update ~/.config/muse/settings.json preserving existing keys + user-defined servers
            File cliConfigFile = getMuseSettingsFile();
            File cliParent = cliConfigFile.getParentFile();
            if (cliParent != null && !cliParent.isDirectory()) {
                cliParent.mkdirs();
            }
            JSONObject cliConfig = readJsonObject(cliConfigFile);
            if (!cliConfig.has("schema_version")) {
                cliConfig.put("schema_version", 1);
            }
            JSONObject existingServers = cliConfig.optJSONObject("mcpServers");
            if (existingServers == null) {
                existingServers = new JSONObject();
            }
            // Remove previously hub-managed servers that are no longer enabled
            JSONObject state = readJsonObject(getHubStateFile());
            JSONObject hubPlugins = state.optJSONObject("plugins");
            if (hubPlugins != null) {
                Iterator<String> pk = hubPlugins.keys();
                while (pk.hasNext()) {
                    JSONObject pm = hubPlugins.optJSONObject(pk.next());
                    JSONArray sArr = pm != null ? pm.optJSONArray("servers") : null;
                    if (sArr != null) {
                        for (int i = 0; i < sArr.length(); i++) {
                            String sn = sArr.optString(i, "").replaceAll("[^A-Za-z0-9_-]", "-");
                            if (!sn.isEmpty() && !museServers.has(sn)) {
                                existingServers.remove(sn);
                            }
                        }
                    }
                }
            }
            Iterator<String> zk = museServers.keys();
            while (zk.hasNext()) {
                String k = zk.next();
                existingServers.put(k, museServers.getJSONObject(k));
            }
            cliConfig.put("mcpServers", existingServers);
            AtomicFileWriter.writeText(cliConfigFile, cliConfig.toString(2) + "\n");

            // 2. Mirror to ~/.agents/mcp.json for compatibility
            File agentsFile = getAgentsMcpFile();
            File agentsParent = agentsFile.getParentFile();
            if (agentsParent != null && !agentsParent.isDirectory()) {
                agentsParent.mkdirs();
            }
            JSONObject agentsDoc = readJsonObject(agentsFile);
            agentsDoc.put("mcpServers", agentsServers);
            AtomicFileWriter.writeText(agentsFile, agentsDoc.toString(2) + "\n");
        } catch (Exception e) {
            Log.w(TAG, "syncMuseMcpConfig warning: " + e.getMessage());
        }
    }

    private static String resolvePluginArchiveUrl(String safeName, String archiveUrl) {
        if (archiveUrl != null && !archiveUrl.trim().isEmpty()) {
            String trimmed = archiveUrl.trim();
            try {
                URL candidate = new URL(trimmed);
                if (!isAllowedPluginArchiveUrl(candidate)) {
                    throw new SecurityException("Untrusted plugin archive URL: " + trimmed);
                }
                return trimmed;
            } catch (SecurityException se) {
                throw se;
            } catch (Exception e) {
                throw new SecurityException("Invalid plugin archive URL: " + trimmed);
            }
        }
        return ANDROID_PLUGINS_REPO_BASE + safeName + "/" + safeName + ".zip";
    }

    private static boolean isAllowedPluginArchiveUrl(URL url) {
        if (url == null || !"https".equalsIgnoreCase(url.getProtocol())) {
            return false;
        }
        String host = url.getHost();
        if (host == null) {
            return false;
        }
        String lowerHost = host.trim().toLowerCase(java.util.Locale.ROOT);
        String path = url.getPath() != null ? url.getPath() : "";
        if ("raw.githubusercontent.com".equals(lowerHost)
                || "github.com".equals(lowerHost)
                || "codeload.githubusercontent.com".equals(lowerHost)) {
            return path.startsWith("/Yhoanes/");
        }
        return "objects.githubusercontent.com".equals(lowerHost)
                || "release-assets.githubusercontent.com".equals(lowerHost);
    }

    private File getRemoteCatalogCacheFile() {
        return new File(runtime.getDshDir(), "android-plugins-catalog-cache.json");
    }

    private String lookupExpectedPluginSha256(String safeName) {
        String[] sources = new String[] {
                cachedRemoteCatalogJson,
                readFileUtf8(getRemoteCatalogCacheFile()),
                getPluginsCatalogJson()
        };
        for (String raw : sources) {
            if (raw == null || raw.isEmpty()) continue;
            try {
                JSONObject cat = new JSONObject(raw);
                JSONArray arr = cat.optJSONArray("plugins");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        if (item != null && safeName.equals(item.optString("name", ""))) {
                            String sha = item.optString("sha256", "").trim().toLowerCase(java.util.Locale.ROOT);
                            if (sha.length() == 64) {
                                return sha;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    private static String readFileUtf8(File f) {
        if (f == null || !f.isFile()) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            return IoUtil.readAll(fis, "UTF-8");
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String extractPluginSlug(JSONObject item) {
        String name = sanitizeName(item.optString("name", ""));
        if (!name.isEmpty()) return name;
        String id = item.optString("id", "").trim();
        if (!id.isEmpty()) {
            int slash = id.lastIndexOf('/');
            String tail = slash >= 0 ? id.substring(slash + 1) : id;
            name = sanitizeName(tail);
            if (!name.isEmpty()) return name;
        }
        return "";
    }

    private static String normalizeRemoteCatalogJson(String remoteRaw, String bundledRaw) {
        try {
            JSONObject bundledMap = new JSONObject();
            JSONArray bundledArr = new JSONArray();
            if (bundledRaw != null && !bundledRaw.isEmpty()) {
                try {
                    JSONObject bDoc = new JSONObject(bundledRaw);
                    JSONArray bList = bDoc.optJSONArray("plugins");
                    if (bList != null) {
                        bundledArr = bList;
                        for (int i = 0; i < bList.length(); i++) {
                            JSONObject bi = bList.optJSONObject(i);
                            if (bi != null) {
                                String slug = extractPluginSlug(bi);
                                if (!slug.isEmpty()) bundledMap.put(slug, bi);
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            JSONArray outPlugins = new JSONArray();
            java.util.HashSet<String> seen = new java.util.HashSet<>();

            if (remoteRaw != null && !remoteRaw.isEmpty()) {
                JSONObject rDoc = new JSONObject(remoteRaw);
                JSONArray srcList = rDoc.optJSONArray("plugins");
                if (srcList == null) {
                    JSONObject searchObj = rDoc.optJSONObject("search");
                    if (searchObj != null) {
                        srcList = searchObj.optJSONArray("customizations");
                    }
                }
                if (srcList != null) {
                    for (int i = 0; i < srcList.length(); i++) {
                        JSONObject raw = srcList.optJSONObject(i);
                        if (raw == null) continue;
                        String slug = extractPluginSlug(raw);
                        if (slug.isEmpty() || !seen.add(slug)) continue;

                        JSONObject fallback = bundledMap.optJSONObject(slug);
                        JSONObject norm = new JSONObject();
                        norm.put("name", slug);
                        norm.put("id", raw.optString("id", "android-arm64/plugin/" + slug));
                        norm.put("displayName", raw.optString("displayName",
                                fallback != null ? fallback.optString("displayName", slug) : slug));
                        String desc = raw.optString("description",
                                fallback != null ? fallback.optString("description", "") : "");
                        norm.put("description", desc);
                        String descEs = raw.optString("descriptionEs",
                                fallback != null ? fallback.optString("descriptionEs", "") : "");
                        if (!descEs.isEmpty()) {
                            norm.put("descriptionEs", descEs);
                        }
                        String ver = raw.optString("version",
                                fallback != null ? fallback.optString("version", "1.0.0") : "1.0.0");
                        norm.put("version", ver);

                        String archiveUrl = raw.optString("archiveUrl", "");
                        String sha256 = raw.optString("sha256", "");
                        JSONObject sourceObj = raw.optJSONObject("source");
                        if (sourceObj != null) {
                            JSONObject archObj = sourceObj.optJSONObject("archive");
                            if (archObj != null) {
                                if (archiveUrl.isEmpty()) archiveUrl = archObj.optString("url", "");
                                if (sha256.isEmpty()) sha256 = archObj.optString("sha256", "");
                            }
                        }
                        if (archiveUrl.isEmpty() && fallback != null) {
                            archiveUrl = fallback.optString("archiveUrl", "");
                        }
                        if (archiveUrl.isEmpty()) {
                            archiveUrl = ANDROID_PLUGINS_REPO_BASE + slug + "/" + slug + ".zip?v=" + ver;
                        }
                        norm.put("archiveUrl", archiveUrl);
                        if (!sha256.isEmpty()) {
                            norm.put("sha256", sha256);
                        }
                        String logo = raw.optString("logo",
                                fallback != null ? fallback.optString("logo", "") : "");
                        if (!logo.isEmpty()) {
                            norm.put("logo", logo);
                        }
                        outPlugins.put(norm);
                    }
                }
            }

            // Append any bundled fallback entries not present in remote
            for (int i = 0; i < bundledArr.length(); i++) {
                JSONObject bi = bundledArr.optJSONObject(i);
                if (bi == null) continue;
                String slug = extractPluginSlug(bi);
                if (!slug.isEmpty() && seen.add(slug)) {
                    outPlugins.put(bi);
                }
            }

            JSONObject result = new JSONObject();
            result.put("plugins", outPlugins);
            result.put("source", (remoteRaw != null && !remoteRaw.isEmpty()) ? "github" : "bundled");
            result.put("repo", "Yhoanes/antigravity-android-plugins");
            result.put("syncedAt", System.currentTimeMillis());
            return result.toString();
        } catch (Exception e) {
            return bundledRaw != null && !bundledRaw.isEmpty() ? bundledRaw : "{\"plugins\":[],\"source\":\"bundled\"}";
        }
    }

    /**
     * Fetches the live Android ARM64 plugin catalog from GitHub
     * (Yhoanes/antigravity-android-plugins/main/catalog.json) with disk/memory cache
     * and offline bundled fallback.
     */
    public String fetchLivePluginsCatalogJson(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        if (!forceRefresh && cachedRemoteCatalogJson != null
                && (now - cachedRemoteCatalogAtMs) < REMOTE_CATALOG_TTL_MS) {
            return cachedRemoteCatalogJson;
        }
        String bundled = getPluginsCatalogJson();
        HttpURLConnection conn = null;
        try {
            long cacheBust = forceRefresh ? now : (now / 60_000L);
            String urlStr = ANDROID_PLUGINS_CATALOG_URL + "?t=" + cacheBust;
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setUseCaches(false);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("User-Agent", "MuseCode-Android/" + RuntimeManager.CORE_VERSION);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0");
            conn.setRequestProperty("Pragma", "no-cache");
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                try (InputStream in = conn.getInputStream()) {
                    String remoteRaw = IoUtil.readAll(in, "UTF-8");
                    if (remoteRaw != null && remoteRaw.length() > 10 && remoteRaw.length() < 4 * 1024 * 1024) {
                        String normalized = normalizeRemoteCatalogJson(remoteRaw, bundled);
                        cachedRemoteCatalogJson = normalized;
                        cachedRemoteCatalogAtMs = now;
                        try {
                            AtomicFileWriter.writeText(getRemoteCatalogCacheFile(), normalized);
                        } catch (Exception ignored) {
                        }
                        return normalized;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "fetchLivePluginsCatalogJson fallback: " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        String diskCache = readFileUtf8(getRemoteCatalogCacheFile());
        if (diskCache != null && !diskCache.isEmpty()) {
            // Serve last known good GitHub disk cache transiently without locking memory cache for full TTL
            return diskCache;
        }
        return normalizeRemoteCatalogJson(null, bundled);
    }

    public boolean isPluginAutoUpdateEnabled() {
        try {
            JSONObject state = readJsonObject(getHubStateFile());
            return state.optBoolean("autoUpdate", true);
        } catch (Exception e) {
            return true;
        }
    }

    public boolean setPluginAutoUpdateEnabled(boolean enabled) {
        try {
            File stateFile = getHubStateFile();
            JSONObject state = readJsonObject(stateFile);
            state.put("autoUpdate", enabled);
            AtomicFileWriter.writeText(stateFile, state.toString(2) + "\n");
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Refreshes the live GitHub ARM64 plugin catalog and, when autoUpdate is enabled,
     * upgrades any installed plugin whose remote SHA-256 or version has changed.
     */
    public String syncCatalogAndAutoUpdatePlugins(boolean forceCatalogRefresh) {
        JSONObject out = new JSONObject();
        long now = System.currentTimeMillis();
        if (!forceCatalogRefresh && (now - lastAutoSyncAtMs) < MIN_AUTO_SYNC_INTERVAL_MS) {
            try {
                out.put("ok", true);
                out.put("skipped", true);
                out.put("updatedCount", 0);
            } catch (Exception ignored) {
            }
            return out.toString();
        }
        if (!autoSyncInFlight.compareAndSet(false, true)) {
            try {
                out.put("ok", true);
                out.put("busy", true);
                out.put("updatedCount", 0);
            } catch (Exception ignored) {
            }
            return out.toString();
        }
        try {
            lastAutoSyncAtMs = now;
            String catRaw = fetchLivePluginsCatalogJson(forceCatalogRefresh);
            JSONObject catDoc = new JSONObject(catRaw);
            String source = catDoc.optString("source", "bundled");
            JSONArray updatedNames = new JSONArray();

            if ("github".equals(source) && isPluginAutoUpdateEnabled()) {
                JSONArray catalogPlugins = catDoc.optJSONArray("plugins");
                JSONObject installedMap = new JSONObject(listAndroidPlugins());
                if (catalogPlugins != null && installedMap.length() > 0) {
                    for (int i = 0; i < catalogPlugins.length(); i++) {
                        JSONObject item = catalogPlugins.optJSONObject(i);
                        if (item == null) continue;
                        String slug = sanitizeName(item.optString("name", ""));
                        if (slug.isEmpty() || !installedMap.has(slug)) continue;
                        JSONObject localMeta = installedMap.optJSONObject(slug);
                        if (localMeta == null || !localMeta.optBoolean("installed", false)) continue;

                        String remoteSha = item.optString("sha256", "").trim().toLowerCase(java.util.Locale.ROOT);
                        String localSha = localMeta.optString("sha256", "").trim().toLowerCase(java.util.Locale.ROOT);
                        String remoteVer = item.optString("version", "").trim();
                        String localVer = localMeta.optString("version", "").trim();

                        boolean needsUpdate;
                        if (remoteSha.length() == 64 && localSha.length() == 64) {
                            needsUpdate = !remoteSha.equals(localSha);
                        } else {
                            needsUpdate = !remoteVer.isEmpty() && !remoteVer.equals(localVer);
                        }
                        if (!needsUpdate) continue;

                        Log.i(TAG, "Auto-updating installed Android ARM64 plugin: " + slug
                                + " (" + localVer + " -> " + remoteVer + ")");
                        String resRaw = installMarketplacePlugin(
                                slug,
                                item.optString("archiveUrl", ""),
                                item.optString("id", "android-arm64/plugin/" + slug),
                                "android-arm64",
                                remoteVer);
                        JSONObject resObj = new JSONObject(resRaw);
                        if (resObj.optBoolean("ok", false)) {
                            updatedNames.put(slug);
                        }
                    }
                }
            }

            out.put("ok", true);
            out.put("source", source);
            out.put("updatedCount", updatedNames.length());
            out.put("updated", updatedNames);
            return out.toString();
        } catch (Throwable e) {
            com.mc.ide.core.CrashReporter.reportNonFatal(
                    runtime.appContext(), "EngineBridge.syncCatalogAndAutoUpdatePlugins", e);
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
                out.put("updatedCount", 0);
            } catch (Throwable ignored) {
            }
            return out.toString();
        } finally {
            autoSyncInFlight.set(false);
        }
    }

    private static void downloadPluginZipVerified(String initialUrl, File destZip, String expectedSha256) throws Exception {
        String current = initialUrl;
        for (int hop = 0; hop < 6; hop++) {
            URL u = new URL(current);
            if (!isAllowedPluginArchiveUrl(u)) {
                throw new SecurityException("Blocked redirect or untrusted host: " + current);
            }
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "MuseCode-Android/" + RuntimeManager.CORE_VERSION);
            try {
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) {
                        throw new IllegalStateException("Redirect missing Location header");
                    }
                    URL nextUrl = new URL(u, loc);
                    if (!isAllowedPluginArchiveUrl(nextUrl)) {
                        throw new SecurityException("Blocked redirect to untrusted host: " + nextUrl.getHost());
                    }
                    current = nextUrl.toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new IllegalStateException("HTTP " + code + " downloading plugin archive");
                }
                long declaredLen = conn.getContentLengthLong();
                if (declaredLen > MAX_ZIP_DOWNLOAD_BYTES) {
                    throw new IllegalStateException("Plugin archive exceeds 256 MiB safety limit");
                }
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                long total = 0L;
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(destZip)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_ZIP_DOWNLOAD_BYTES) {
                            throw new IllegalStateException("Plugin archive exceeded 256 MiB limit during download");
                        }
                        md.update(buf, 0, n);
                        out.write(buf, 0, n);
                    }
                }
                if (expectedSha256 != null && expectedSha256.length() == 64) {
                    byte[] digest = md.digest();
                    StringBuilder hex = new StringBuilder(64);
                    for (byte b : digest) {
                        hex.append(String.format("%02x", b & 0xff));
                    }
                    if (!expectedSha256.equals(hex.toString())) {
                        destZip.delete();
                        throw new SecurityException("Plugin archive SHA-256 mismatch (expected "
                                + expectedSha256.substring(0, 12) + "…, got " + hex.substring(0, 12) + "…)");
                    }
                }
                return;
            } finally {
                conn.disconnect();
            }
        }
        throw new IllegalStateException("Too many redirects downloading plugin archive");
    }

    /** Returns bundled __mc_plugins_catalog.json directly from filesDir/web for 0-ms UI rendering. */
    public String getPluginsCatalogJson() {
        File catFile = new File(runtime.getWebDir(), "__mc_plugins_catalog.json");
        if (catFile.isFile()) {
            try (FileInputStream fis = new FileInputStream(catFile)) {
                return IoUtil.readAll(fis, "UTF-8");
            } catch (Exception ignored) {
            }
        }
        return "{\"plugins\":[]}";
    }

    /** Returns JSON map of installed Android MCP plugins and their enabled/MCP state. */
    public String listAndroidPlugins() {
        try {
            JSONObject state = readJsonObject(getHubStateFile());
            JSONObject installed = state.optJSONObject("plugins");
            if (installed == null) {
                installed = new JSONObject();
            }
            JSONObject claudeJson = readJsonObject(getClaudeJsonFile());
            JSONObject mcpServers = claudeJson.optJSONObject("mcpServers");

            JSONObject result = new JSONObject();
            File[] dirs = getPluginHubDir().listFiles();
            if (dirs != null) {
                for (File d : dirs) {
                    if (!d.isDirectory() || d.getName().startsWith(".")) continue;
                    String name = d.getName();
                    JSONObject meta = installed.optJSONObject(name);
                    JSONObject item = new JSONObject();
                    boolean enabled = meta == null || meta.optBoolean("enabled", true);
                    JSONArray serverNames = meta != null ? meta.optJSONArray("servers") : null;
                    if (serverNames != null && serverNames.length() > 0 && mcpServers != null) {
                        String firstSrv = serverNames.optString(0, "");
                        if (!firstSrv.isEmpty()) {
                            enabled = mcpServers.has(firstSrv);
                        }
                    }
                    item.put("installed", true);
                    item.put("enabled", enabled);
                    item.put("version", meta != null ? meta.optString("version", "1.0.0") : "1.0.0");
                    String recordedSha = meta != null ? meta.optString("sha256", "") : "";
                    if (!recordedSha.isEmpty()) {
                        item.put("sha256", recordedSha);
                    }
                    result.put(name, item);
                }
            }
            return result.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public String installMarketplacePlugin(String pluginName, String archiveUrl,
                                           String catalogId, String marketplace, String version) {
        JSONObject res = new JSONObject();
        File hubDir = getPluginHubDir();
        String safeName = sanitizeName(pluginName);
        if (safeName.isEmpty() || ".".equals(safeName) || "..".equals(safeName)) {
            try {
                res.put("ok", false);
                res.put("error", "Invalid plugin name");
            } catch (Exception ignored) {
            }
            return res.toString();
        }
        File targetDir = new File(hubDir, safeName);
        File stagingDir = new File(hubDir, ".staging-" + safeName + "-" + System.currentTimeMillis());
        File backupDir = new File(hubDir, ".backup-" + safeName);
        File tmpZip = new File(runtime.appContext().getCacheDir(),
                safeName + "-" + System.currentTimeMillis() + ".ccplugin.zip");
        boolean swappedTarget = false;
        boolean hadPreviousInstall = targetDir.exists();
        boolean previousEnabled = true;
        if (hadPreviousInstall) {
            try {
                JSONObject prevPlugins = readJsonObject(getHubStateFile()).optJSONObject("plugins");
                JSONObject prevMeta = prevPlugins != null ? prevPlugins.optJSONObject(safeName) : null;
                if (prevMeta != null) {
                    previousEnabled = prevMeta.optBoolean("enabled", true);
                }
            } catch (Exception ignored) {
            }
        }

        try {
            String url = resolvePluginArchiveUrl(safeName, archiveUrl);
            String expectedSha256 = lookupExpectedPluginSha256(safeName);
            downloadPluginZipVerified(url, tmpZip, expectedSha256);

            deleteRecursive(stagingDir);
            if (!stagingDir.mkdirs() && !stagingDir.isDirectory()) {
                throw new IllegalStateException("Cannot create staging directory");
            }

            String canonicalStaging = stagingDir.getCanonicalPath();
            int entryCount = 0;
            long totalExtracted = 0L;
            try (ZipInputStream zis = new ZipInputStream(new FileInputStream(tmpZip))) {
                ZipEntry entry;
                byte[] buf = new byte[16384];
                while ((entry = zis.getNextEntry()) != null) {
                    entryCount++;
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        throw new IllegalStateException("Plugin archive exceeds maximum entry limit (" + MAX_ZIP_ENTRIES + ")");
                    }
                    String entryName = entry.getName().replace('\\', '/');
                    while (entryName.startsWith("/")) {
                        entryName = entryName.substring(1);
                    }
                    if (entryName.startsWith(safeName + "/")) {
                        entryName = entryName.substring(safeName.length() + 1);
                    }
                    if (entryName.isEmpty() || entryName.contains("..")) {
                        zis.closeEntry();
                        continue;
                    }
                    File outFile = new File(stagingDir, entryName);
                    if (!outFile.getCanonicalPath().startsWith(canonicalStaging + File.separator)) {
                        throw new SecurityException("Blocked Zip-Slip entry: " + entry.getName());
                    }
                    if (outFile.exists() && isSymlink(outFile)) {
                        throw new SecurityException("Blocked symlink in staging extraction: " + entry.getName());
                    }
                    if (entry.isDirectory()) {
                        outFile.mkdirs();
                    } else {
                        File parent = outFile.getParentFile();
                        if (parent != null && !parent.isDirectory()) {
                            parent.mkdirs();
                        }
                        try (FileOutputStream fos = new FileOutputStream(outFile)) {
                            int n;
                            while ((n = zis.read(buf)) > 0) {
                                totalExtracted += n;
                                if (totalExtracted > MAX_EXTRACTED_TOTAL_BYTES) {
                                    throw new IllegalStateException("Extracted plugin exceeds 600 MiB quota");
                                }
                                fos.write(buf, 0, n);
                            }
                        }
                    }
                    zis.closeEntry();
                }
            } finally {
                tmpZip.delete();
            }

            deleteRecursive(backupDir);
            if (hadPreviousInstall) {
                if (!targetDir.renameTo(backupDir)) {
                    copyRecursive(targetDir, backupDir);
                    deleteRecursive(targetDir);
                }
            }
            if (!stagingDir.renameTo(targetDir)) {
                copyRecursive(stagingDir, targetDir);
                deleteRecursive(stagingDir);
            }
            swappedTarget = true;

            // Mirror/symlink under ~/.gemini/config/plugins/<safeName> for script compatibility
            mirrorCompatPluginPath(safeName, targetDir);

            JSONObject hookRes = runPostInstallAndWireMuse(
                    safeName, targetDir,
                    version != null && !version.isEmpty() ? version : "1.0.0",
                    expectedSha256);
            if (hadPreviousInstall && !previousEnabled) {
                toggleAndroidPlugin(safeName, false);
            }

            deleteRecursive(backupDir);

            res.put("ok", true);
            res.put("updated", hadPreviousInstall);
            res.put("path", targetDir.getAbsolutePath());
            res.put("hookExit", hookRes.optInt("hookExit", 0));
            res.put("servers", hookRes.optJSONArray("servers"));
            res.put("skills", hookRes.optJSONArray("skills"));
            res.put("reloaded", reloadEngineConfigBool());
            return res.toString();
        } catch (Throwable e) {
            com.mc.ide.core.CrashReporter.reportNonFatal(
                    runtime.appContext(), "EngineBridge.installMarketplacePlugin", e);
            try {
                tmpZip.delete();
                deleteRecursive(stagingDir);
                if (swappedTarget) {
                    deleteRecursive(targetDir);
                    if (hadPreviousInstall && backupDir.exists()) {
                        if (!backupDir.renameTo(targetDir)) {
                            try {
                                copyRecursive(backupDir, targetDir);
                            } catch (Throwable ignored) {
                            }
                            deleteRecursive(backupDir);
                        }
                        mirrorCompatPluginPath(safeName, targetDir);
                    } else {
                        deleteRecursive(new File(new File(runtime.getGeminiDir(), "config/plugins"), safeName));
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                res.put("ok", false);
                res.put("error", String.valueOf(e.getMessage()));
            } catch (Throwable ignored) {
            }
            return res.toString();
        }
    }

    public String toggleAndroidPlugin(String pluginName, boolean enabled) {
        JSONObject res = new JSONObject();
        try {
            String safeName = sanitizeName(pluginName);
            File stateFile = getHubStateFile();
            JSONObject state = readJsonObject(stateFile);
            JSONObject plugins = state.optJSONObject("plugins");
            if (plugins == null || !plugins.has(safeName)) {
                res.put("ok", false);
                res.put("error", "Plugin not installed");
                return res.toString();
            }
            JSONObject pMeta = plugins.getJSONObject(safeName);
            pMeta.put("enabled", enabled);

            File targetDir = new File(getPluginHubDir(), safeName);
            File claudeJsonFile = getClaudeJsonFile();
            JSONObject claudeJson = readJsonObject(claudeJsonFile);
            JSONObject mcpServers = claudeJson.optJSONObject("mcpServers");
            if (mcpServers == null) {
                mcpServers = new JSONObject();
                claudeJson.put("mcpServers", mcpServers);
            }

            if (enabled) {
                JSONObject savedConfigs = pMeta.optJSONObject("serverConfigs");
                if (savedConfigs != null && savedConfigs.length() > 0) {
                    Iterator<String> keys = savedConfigs.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        JSONObject cfg = savedConfigs.optJSONObject(k);
                        if (cfg != null) {
                            mcpServers.put(k, cfg);
                        }
                    }
                    AtomicFileWriter.writeText(claudeJsonFile, claudeJson.toString(2) + "\n");
                } else if (targetDir.isDirectory()) {
                    JSONObject wired = wireMcpConfigIntoMuse(
                            safeName, targetDir, runtime.appContext().getFilesDir().getAbsolutePath());
                    pMeta.put("servers", wired.optJSONArray("names"));
                    pMeta.put("serverConfigs", wired.optJSONObject("configs"));
                }
                syncSkillsAndRules(safeName, targetDir);
            } else {
                JSONArray srvNames = pMeta.optJSONArray("servers");
                if (srvNames != null) {
                    for (int i = 0; i < srvNames.length(); i++) {
                        String sName = srvNames.optString(i, "");
                        if (!sName.isEmpty()) {
                            mcpServers.remove(sName);
                        }
                    }
                } else {
                    mcpServers.remove(safeName);
                }
                AtomicFileWriter.writeText(claudeJsonFile, claudeJson.toString(2) + "\n");
                removeSkillsAndRules(safeName, pMeta);
            }

            AtomicFileWriter.writeText(stateFile, state.toString(2) + "\n");

            res.put("ok", true);
            res.put("enabled", enabled);
            res.put("reloaded", reloadEngineConfigBool());
            return res.toString();
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
            return res.toString();
        }
    }

    public boolean uninstallMarketplacePlugin(String pluginName) {
        try {
            String safeName = sanitizeName(pluginName);
            if (safeName.isEmpty()) return false;

            File stateFile = getHubStateFile();
            JSONObject state = readJsonObject(stateFile);
            JSONObject plugins = state.optJSONObject("plugins");
            JSONObject pMeta = plugins != null ? plugins.optJSONObject(safeName) : null;

            // Remove MCP servers from ~/.config/muse/android-mcp.json
            File claudeJsonFile = getClaudeJsonFile();
            JSONObject claudeJson = readJsonObject(claudeJsonFile);
            JSONObject mcpServers = claudeJson.optJSONObject("mcpServers");
            if (mcpServers != null) {
                if (pMeta != null && pMeta.optJSONArray("servers") != null) {
                    JSONArray arr = pMeta.optJSONArray("servers");
                    for (int i = 0; i < arr.length(); i++) {
                        mcpServers.remove(arr.optString(i, ""));
                    }
                } else {
                    mcpServers.remove(safeName);
                }
                AtomicFileWriter.writeText(claudeJsonFile, claudeJson.toString(2) + "\n");
            }

            removeSkillsAndRules(safeName, pMeta);
            deleteRecursive(new File(getPluginHubDir(), safeName));
            deleteRecursive(new File(new File(runtime.getGeminiDir(), "config/plugins"), safeName));

            if (plugins != null && plugins.has(safeName)) {
                plugins.remove(safeName);
                AtomicFileWriter.writeText(stateFile, state.toString(2) + "\n");
            }

            reloadEngineConfigBool();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean reloadEngineConfigBool() {
        syncDshHomePatch();
        int port = getPort();
        if (port <= 0) return true;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/").openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(3000);
            String cookie = CoreRuntimeState.sessionCookieHeader;
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            int status = conn.getResponseCode();
            return status >= 200 && status < 400;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String hookOutputTail(java.io.ByteArrayOutputStream tailBuf) {
        synchronized (tailBuf) {
            byte[] rawTail = tailBuf.toByteArray();
            int start = Math.max(0, rawTail.length - 512);
            return new String(rawTail, start, rawTail.length - start, StandardCharsets.UTF_8).trim();
        }
    }

    /**
     * Kills a timed-out hook and all of its descendant processes on Android (API 28+).
     * Avoids java.lang.ProcessHandle / Process.descendants(), which are unsupported on Android.
     */
    private static void killHookProcessTree(File pidFile, Process rootProc) {
        int myPid = android.os.Process.myPid();
        int rootPid = readPidFile(pidFile);
        if (rootPid > 1 && rootPid != myPid) {
            java.util.List<Integer> descendants = collectDescendantPids(rootPid, myPid);
            for (int i = descendants.size() - 1; i >= 0; i--) {
                try {
                    android.os.Process.sendSignal(descendants.get(i), 9);
                } catch (Throwable ignored) {
                }
            }
            try {
                android.os.Process.sendSignal(rootPid, 9);
            } catch (Throwable ignored) {
            }
        }
        try {
            rootProc.destroyForcibly();
        } catch (Throwable ignored) {
        }
    }

    private static int readPidFile(File pidFile) {
        if (pidFile == null || !pidFile.isFile()) {
            return -1;
        }
        try {
            byte[] raw = java.nio.file.Files.readAllBytes(pidFile.toPath());
            String txt = new String(raw, StandardCharsets.US_ASCII).trim();
            return Integer.parseInt(txt);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static java.util.List<Integer> collectDescendantPids(int rootPid, int selfPid) {
        java.util.Map<Integer, java.util.List<Integer>> childrenByParent = new java.util.HashMap<>();
        File procDir = new File("/proc");
        File[] entries = procDir.listFiles();
        if (entries != null) {
            for (File entry : entries) {
                String name = entry.getName();
                if (name.isEmpty() || !Character.isDigit(name.charAt(0))) {
                    continue;
                }
                int pid;
                try {
                    pid = Integer.parseInt(name);
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (pid <= 1 || pid == selfPid) {
                    continue;
                }
                File stat = new File(entry, "stat");
                try {
                    byte[] raw = java.nio.file.Files.readAllBytes(stat.toPath());
                    String line = new String(raw, StandardCharsets.US_ASCII);
                    int rp = line.lastIndexOf(')');
                    if (rp < 0 || rp + 2 >= line.length()) {
                        continue;
                    }
                    String[] parts = line.substring(rp + 2).trim().split("\\s+");
                    if (parts.length < 2) {
                        continue;
                    }
                    int ppid = Integer.parseInt(parts[1]);
                    childrenByParent.computeIfAbsent(ppid, k -> new java.util.ArrayList<>()).add(pid);
                } catch (Throwable ignored) {
                }
            }
        }
        java.util.List<Integer> order = new java.util.ArrayList<>();
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
        seen.add(rootPid);
        queue.add(rootPid);
        while (!queue.isEmpty()) {
            int cur = queue.removeFirst();
            java.util.List<Integer> kids = childrenByParent.get(cur);
            if (kids == null) {
                continue;
            }
            for (int kid : kids) {
                if (seen.add(kid)) {
                    order.add(kid);
                    queue.addLast(kid);
                }
            }
        }
        return order;
    }

    private JSONObject runPostInstallAndWireMuse(String safeName, File targetDir, String version, String sha256)
            throws Exception {
        File filesDir = runtime.appContext().getFilesDir();
        String homePath = filesDir.getAbsolutePath();
        normalizeExtractedTree(targetDir, false, homePath);

        int hookExit = 0;
        File installHook = new File(new File(targetDir, "scripts"), "install-plugin.sh");
        if (!installHook.isFile()) {
            installHook = new File(targetDir, "install-plugin.sh");
        }
        if (installHook.isFile()) {
            File prefixDir = new File(filesDir, "usr");
            File prefixBin = new File(prefixDir, "bin");
            File runtimeBin = runtime.getBinDir();
            File bashBin = new File(prefixBin, "bash");
            String shell = bashBin.isFile() ? bashBin.getAbsolutePath() : "/system/bin/sh";

            File tmpDir = new File(prefixDir, "tmp");
            if (!tmpDir.isDirectory()) {
                tmpDir.mkdirs();
            }
            File pidFile = File.createTempFile("mc-hook-", ".pid", tmpDir);
            ProcessBuilder pb = new ProcessBuilder(
                    "/system/bin/sh", "-c", "echo $$ > \"$1\"; shift; exec \"$@\"",
                    "_", pidFile.getAbsolutePath(), shell, installHook.getAbsolutePath());
            pb.directory(targetDir);
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.put("HOME", homePath);
            env.put("PREFIX", prefixDir.getAbsolutePath());
            env.put("TMPDIR", tmpDir.getAbsolutePath());
            env.put("MUSE_HOME", runtime.getDshDir().getAbsolutePath());
            env.put("PLUGIN_ROOT", targetDir.getAbsolutePath());
            env.put("CLAUDE_PLUGIN_ROOT", targetDir.getAbsolutePath());
            env.put("PATH", prefixBin.getAbsolutePath() + ":" + runtimeBin.getAbsolutePath()
                    + ":" + homePath + "/.local/bin:/system/bin");
            env.put("LD_LIBRARY_PATH", new File(prefixDir, "lib").getAbsolutePath());
            File certFile = new File(prefixDir, "etc/tls/cert.pem");
            if (!certFile.isFile()) {
                certFile = runtime.getCertFile();
            }
            if (certFile.isFile()) {
                env.put("SSL_CERT_FILE", certFile.getAbsolutePath());
                env.put("CURL_CA_BUNDLE", certFile.getAbsolutePath());
            }
            Process p = pb.start();
            try {
                try {
                    p.getOutputStream().close();
                } catch (Exception ignored) {
                }
                final InputStream pis = p.getInputStream();
                final java.io.ByteArrayOutputStream tailBuf = new java.io.ByteArrayOutputStream(4096);
                Thread drainer = new Thread(() -> {
                    byte[] chunk = new byte[4096];
                    try {
                        int n;
                        while ((n = pis.read(chunk)) != -1) {
                            synchronized (tailBuf) {
                                tailBuf.write(chunk, 0, n);
                                if (tailBuf.size() > MAX_HOOK_OUTPUT_BYTES * 2) {
                                    byte[] cur = tailBuf.toByteArray();
                                    tailBuf.reset();
                                    tailBuf.write(cur, cur.length - MAX_HOOK_OUTPUT_BYTES, MAX_HOOK_OUTPUT_BYTES);
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        try {
                            pis.close();
                        } catch (Exception ignored) {
                        }
                    }
                }, "CcPluginHookDrain");
                drainer.setDaemon(true);
                drainer.start();

                boolean finished = p.waitFor(HOOK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (finished) {
                    hookExit = p.exitValue();
                    drainer.join(2000);
                } else {
                    killHookProcessTree(pidFile, p);
                    try {
                        pis.close();
                    } catch (Exception ignored) {
                    }
                    drainer.join(1500);
                    String tail = hookOutputTail(tailBuf);
                    throw new IllegalStateException("Plugin post-install timed out after "
                            + HOOK_TIMEOUT_SECONDS + "s" + (tail.isEmpty() ? "" : ": " + tail));
                }
                if (hookExit != 0) {
                    String tail = hookOutputTail(tailBuf);
                    throw new IllegalStateException("Plugin post-install failed (exit " + hookExit + ")"
                            + (tail.isEmpty() ? "" : ": " + tail));
                }
            } finally {
                pidFile.delete();
            }
            normalizeExtractedTree(targetDir, false, homePath);
        }

        // Sync skills + rules into ~/.agents/{skills,rules}
        JSONArray syncedSkills = syncSkillsAndRules(safeName, targetDir);

        // Convert mcp_config.json / .mcp.json -> ~/.config/muse/android-mcp.json + ~/.config/muse/settings.json
        JSONObject wired = wireMcpConfigIntoMuse(safeName, targetDir, homePath);
        JSONArray registeredServers = wired.optJSONArray("names");
        if (registeredServers == null) registeredServers = new JSONArray();
        JSONObject serverConfigs = wired.optJSONObject("configs");
        if (serverConfigs == null) serverConfigs = new JSONObject();

        // Persist plugin metadata in ~/.config/muse/android-plugins.json
        File stateFile = getHubStateFile();
        JSONObject state = readJsonObject(stateFile);
        JSONObject plugins = state.optJSONObject("plugins");
        if (plugins == null) {
            plugins = new JSONObject();
            state.put("plugins", plugins);
        }
        JSONObject pMeta = new JSONObject();
        pMeta.put("enabled", true);
        pMeta.put("version", version);
        if (sha256 != null && sha256.length() == 64) {
            pMeta.put("sha256", sha256);
        }
        pMeta.put("updatedAt", System.currentTimeMillis());
        pMeta.put("servers", registeredServers);
        pMeta.put("serverConfigs", serverConfigs);
        pMeta.put("skills", syncedSkills);
        plugins.put(safeName, pMeta);
        AtomicFileWriter.writeText(stateFile, state.toString(2) + "\n");

        JSONObject out = new JSONObject();
        out.put("hookExit", hookExit);
        out.put("servers", registeredServers);
        out.put("skills", syncedSkills);
        return out;
    }

    private JSONArray syncSkillsAndRules(String safeName, File targetDir) {
        JSONArray syncedSkills = new JSONArray();
        try {
            File skillsRoot = new File(runtime.getDshDir(), "skills");
            skillsRoot.mkdirs();
            File pluginSkills = new File(targetDir, "skills");
            if (pluginSkills.isDirectory()) {
                File[] children = pluginSkills.listFiles();
                if (children != null) {
                    for (File skillDir : children) {
                        if (skillDir.isDirectory() && new File(skillDir, "SKILL.md").isFile()) {
                            File dst = new File(skillsRoot, skillDir.getName());
                            deleteRecursive(dst);
                            copyRecursive(skillDir, dst);
                            syncedSkills.put(skillDir.getName());
                        }
                    }
                }
            }
            File rulesRoot = new File(runtime.getDshDir(), "rules");
            rulesRoot.mkdirs();
            File pluginRules = new File(targetDir, "rules");
            if (pluginRules.isDirectory()) {
                File[] ruleFiles = pluginRules.listFiles();
                if (ruleFiles != null) {
                    for (File rf : ruleFiles) {
                        if (rf.isFile() && rf.getName().endsWith(".md")) {
                            File dst = new File(rulesRoot, safeName + "-" + rf.getName());
                            copyFile(rf, dst);
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "syncSkillsAndRules warning: " + e.getMessage());
        }
        return syncedSkills;
    }

    private void removeSkillsAndRules(String safeName, JSONObject pMeta) {
        try {
            File skillsRoot = new File(runtime.getDshDir(), "skills");
            if (pMeta != null && pMeta.optJSONArray("skills") != null) {
                JSONArray skills = pMeta.optJSONArray("skills");
                for (int i = 0; i < skills.length(); i++) {
                    String sk = skills.optString(i, "");
                    if (!sk.isEmpty()) {
                        deleteRecursive(new File(skillsRoot, sk));
                    }
                }
            }
            File rulesRoot = new File(runtime.getDshDir(), "rules");
            File[] rfs = rulesRoot.listFiles();
            if (rfs != null) {
                for (File rf : rfs) {
                    if (rf.getName().startsWith(safeName + "-")) {
                        rf.delete();
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private JSONObject wireMcpConfigIntoMuse(String safeName, File targetDir, String homePath) {
        JSONObject result = new JSONObject();
        JSONArray names = new JSONArray();
        JSONObject configs = new JSONObject();
        try {
            result.put("names", names);
            result.put("configs", configs);

            File claudeJsonFile = getClaudeJsonFile();
            JSONObject claudeJson = readJsonObject(claudeJsonFile);
            JSONObject dstServers = claudeJson.optJSONObject("mcpServers");
            if (dstServers == null) {
                dstServers = new JSONObject();
                claudeJson.put("mcpServers", dstServers);
            }

            File mcpFile = new File(targetDir, "mcp_config.json");
            if (!mcpFile.isFile()) {
                mcpFile = new File(targetDir, ".mcp.json");
            }
            if (!mcpFile.isFile()) {
                mcpFile = new File(targetDir, "mcp.json");
            }
            if (!mcpFile.isFile()) {
                return result;
            }
            JSONObject src = readJsonObject(mcpFile);
            JSONObject srcServers = src.optJSONObject("mcpServers");
            if (srcServers == null) {
                srcServers = src.optJSONObject("servers");
            }
            if (srcServers == null) {
                return result;
            }

            String pluginRoot = targetDir.getAbsolutePath();
            String prefixPath = new File(homePath, "usr").getAbsolutePath();
            Iterator<String> keys = srcServers.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject entry = srcServers.optJSONObject(key);
                if (entry == null) continue;

                String serverName = key.equals(safeName) ? safeName : key;
                JSONObject ccEntry = new JSONObject();

                String remoteUrl = entry.optString("url", entry.optString("serverUrl", ""));
                if (!remoteUrl.isEmpty()) {
                    String explicitType = entry.optString("type", "");
                    ccEntry.put("type", "sse".equalsIgnoreCase(explicitType) ? "sse" : "http");
                    ccEntry.put("url", expandVars(remoteUrl, pluginRoot, homePath, prefixPath));
                    JSONObject hdrs = entry.optJSONObject("headers");
                    if (hdrs != null) {
                        ccEntry.put("headers", hdrs);
                    }
                } else {
                    ccEntry.put("type", "stdio");
                    String cmd = entry.optString("command", "");
                    JSONArray argsOut = new JSONArray();
                    if (cmd.isEmpty()) {
                        JSONArray cmdArr = entry.optJSONArray("command");
                        if (cmdArr != null && cmdArr.length() > 0) {
                            cmd = cmdArr.optString(0, "");
                            for (int i = 1; i < cmdArr.length(); i++) {
                                argsOut.put(expandVars(cmdArr.optString(i, ""), pluginRoot, homePath, prefixPath));
                            }
                        }
                    }
                    if (cmd.isEmpty()) continue;
                    ccEntry.put("command", expandVars(cmd, pluginRoot, homePath, prefixPath));

                    JSONArray argsIn = entry.optJSONArray("args");
                    if (argsIn != null) {
                        for (int i = 0; i < argsIn.length(); i++) {
                            argsOut.put(expandVars(argsIn.optString(i, ""), pluginRoot, homePath, prefixPath));
                        }
                    }
                    ccEntry.put("args", argsOut);

                    JSONObject envIn = entry.optJSONObject("env");
                    if (envIn == null) {
                        envIn = entry.optJSONObject("environment");
                    }
                    JSONObject envOut = new JSONObject();
                    envOut.put("HOME", homePath);
                    envOut.put("PREFIX", prefixPath);
                    envOut.put("TMPDIR", prefixPath + "/tmp");
                    envOut.put("LD_LIBRARY_PATH", prefixPath + "/lib");
                    envOut.put("PATH", prefixPath + "/bin:" + homePath + "/runtime/bin:" + homePath + "/.local/bin:/system/bin");
                    if (envIn != null) {
                        Iterator<String> ek = envIn.keys();
                        while (ek.hasNext()) {
                            String k = ek.next();
                            envOut.put(k, expandVars(envIn.optString(k, ""), pluginRoot, homePath, prefixPath));
                        }
                    }
                    ccEntry.put("env", envOut);
                }

                dstServers.put(serverName, ccEntry);
                configs.put(serverName, new JSONObject(ccEntry.toString()));
                names.put(serverName);
            }
            AtomicFileWriter.writeText(claudeJsonFile, claudeJson.toString(2) + "\n");
        } catch (Exception e) {
            Log.w(TAG, "wireMcpConfigIntoMuse warning: " + e.getMessage());
        }
        return result;
    }

    private static String expandVars(String val, String pluginRoot, String homePath, String prefixPath) {
        if (val == null) return "";
        return val.replace("${CLAUDE_PLUGIN_ROOT}", pluginRoot)
                .replace("$CLAUDE_PLUGIN_ROOT", pluginRoot)
                .replace("${PLUGIN_ROOT}", pluginRoot)
                .replace("$PLUGIN_ROOT", pluginRoot)
                .replace("/data/user/0/com.agy/files/.gemini/config/plugins/", homePath + "/.muse/plugins-hub/")
                .replace("/data/user/0/com.agy/files", homePath)
                .replace("/data/data/com.agy/files", homePath)
                .replace("/data/user/0/com.oc.ide/files", homePath)
                .replace("/data/data/com.oc.ide/files", homePath)
                .replace("${PREFIX}", prefixPath)
                .replace("${HOME}", homePath);
    }

    private void mirrorCompatPluginPath(String safeName, File targetDir) {
        try {
            File compatParent = new File(runtime.getGeminiDir(), "config/plugins");
            compatParent.mkdirs();
            File compatLink = new File(compatParent, safeName);
            deleteRecursive(compatLink);
            try {
                android.system.Os.symlink(targetDir.getAbsolutePath(), compatLink.getAbsolutePath());
            } catch (Throwable t) {
                copyRecursive(targetDir, compatLink);
            }
        } catch (Exception ignored) {
        }
    }

    private static void normalizeExtractedTree(File dir, boolean inExecDir, String homePath) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            String name = f.getName();
            if (f.isDirectory()) {
                boolean childExec = inExecDir || "bin".equals(name) || "scripts".equals(name);
                normalizeExtractedTree(f, childExec, homePath);
                continue;
            }
            if (f.length() > 0 && f.length() < 1024 * 1024) {
                try {
                    byte[] raw = new byte[(int) f.length()];
                    try (FileInputStream fis = new FileInputStream(f)) {
                        int off = 0;
                        while (off < raw.length) {
                            int r = fis.read(raw, off, raw.length - off);
                            if (r <= 0) break;
                            off += r;
                        }
                    }
                    if (!(raw.length >= 4 && raw[0] == 0x7F && raw[1] == 'E' && raw[2] == 'L' && raw[3] == 'F')) {
                        String txt = new String(raw, StandardCharsets.UTF_8);
                        if (txt.indexOf('\r') >= 0 || txt.contains("com.agy") || txt.contains("com.oc.ide")) {
                            String clean = txt.replace("\r\n", "\n")
                                    .replace("/data/user/0/com.agy/files/.gemini/config/plugins/",
                                            homePath + "/.muse/plugins-hub/")
                                    .replace("/data/user/0/com.agy/files", homePath)
                                    .replace("/data/data/com.agy/files", homePath)
                                    .replace("/data/user/0/com.oc.ide/files", homePath)
                                    .replace("/data/data/com.oc.ide/files", homePath);
                            AtomicFileWriter.writeText(f, clean);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            if (inExecDir || name.endsWith(".sh")) {
                FileModeUtil.setExec(f);
            }
        }
    }

    private static final java.util.regex.Pattern SAFE_PLUGIN_NAME =
            java.util.regex.Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$");

    private static String sanitizeName(String s) {
        if (s == null) return "";
        String trimmed = s.trim();
        if (".".equals(trimmed) || "..".equals(trimmed)) {
            return "";
        }
        if (SAFE_PLUGIN_NAME.matcher(trimmed).matches()) {
            return trimmed;
        }
        return "";
    }

    private static boolean isSymlink(File f) {
        if (f == null) return false;
        try {
            android.system.StructStat stat = android.system.Os.lstat(f.getAbsolutePath());
            return android.system.OsConstants.S_ISLNK(stat.st_mode);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void copyRecursive(File src, File dst) throws Exception {
        if (isSymlink(src)) {
            Log.w(TAG, "Skipping symlink during copy: " + src);
            return;
        }
        if (src.isDirectory()) {
            dst.mkdirs();
            File[] children = src.listFiles();
            if (children != null) {
                for (File c : children) {
                    copyRecursive(c, new File(dst, c.getName()));
                }
            }
        } else if (src.isFile()) {
            copyFile(src, dst);
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        if (isSymlink(src) || isSymlink(dst)) {
            Log.w(TAG, "Refusing copy with symlink involved: src=" + src + " dst=" + dst);
            return;
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            parent.mkdirs();
        }
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        try {
            if (android.system.Os.lstat(f.getAbsolutePath()).st_mode != 0
                    && android.system.OsConstants.S_ISLNK(android.system.Os.lstat(f.getAbsolutePath()).st_mode)) {
                f.delete();
                return;
            }
        } catch (Throwable ignored) {
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursive(c);
            }
        }
        f.delete();
    }

    private static JSONObject readJsonObject(File f) {
        if (f != null && f.isFile()) {
            try (FileInputStream fis = new FileInputStream(f)) {
                String txt = IoUtil.readAll(fis, "UTF-8").trim();
                if (!txt.isEmpty()) {
                    return new JSONObject(txt);
                }
            } catch (Exception ignored) {
            }
        }
        return new JSONObject();
    }
}
