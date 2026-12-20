package com.mc.ide.core;

import android.util.Base64;
import android.util.Log;

import com.mc.ide.util.IoUtil;
import com.mc.ide.util.ProcessUtils;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Exchanges our per-boot token with Helicon's {@code POST /api/auth} for its {@code helicon_token}
 * HttpOnly session cookie, verifies {@code GET /api/android/health}, and pre-fetches {@code GET /}.
 */
public final class CoreReadyProbe {

    private static final String TAG = "CoreReadyProbe";
    public static final long READY_TIMEOUT_MS = 60_000L;

    private CoreReadyProbe() {
    }

    public static String basicAuthHeader(String password) {
        String raw = "muse:" + (password != null ? password : "");
        return "Basic " + Base64.encodeToString(raw.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    public static boolean probeOnce(int port, String csrf) {
        // Step 1: Exchange token via POST /api/auth -> HttpOnly helicon_token Set-Cookie
        if (CoreRuntimeState.sessionCookieHeader == null) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/auth").openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(1500);
                conn.setReadTimeout(2500);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Accept", "application/json");
                JSONObject payload = new JSONObject();
                payload.put("token", csrf != null ? csrf : "");
                byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body);
                }
                int status = conn.getResponseCode();
                if (status == 200) {
                    String setCookie = extractAuthSetCookie(conn.getHeaderFields());
                    if (setCookie != null && !setCookie.isEmpty()) {
                        CoreRuntimeState.sessionSetCookieRaw = setCookie;
                        int semi = setCookie.indexOf(';');
                        CoreRuntimeState.sessionCookieHeader = semi > 0
                                ? setCookie.substring(0, semi).trim()
                                : setCookie.trim();
                    } else {
                        // Server started without auth requirement
                        CoreRuntimeState.sessionCookieHeader = "";
                    }
                }
            } catch (Exception e) {
                Log.d(TAG, "auth exchange retry: " + e.getMessage());
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        // Step 2: Verify authenticated GET /api/android/health returns 200 OK
        String cookieHdr = CoreRuntimeState.sessionCookieHeader;
        if (cookieHdr != null) {
            HttpURLConnection apiConn = null;
            try {
                apiConn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/android/health").openConnection();
                apiConn.setInstanceFollowRedirects(false);
                apiConn.setRequestMethod("GET");
                apiConn.setConnectTimeout(1500);
                apiConn.setReadTimeout(2500);
                if (!cookieHdr.isEmpty()) {
                    apiConn.setRequestProperty("Cookie", cookieHdr);
                }
                apiConn.setRequestProperty("Accept", "application/json");
                if (apiConn.getResponseCode() == 200) {
                    prefetchRootHtml(port, cookieHdr);
                    return true;
                }
            } catch (Exception ignored) {
            } finally {
                if (apiConn != null) {
                    apiConn.disconnect();
                }
            }
        }

        ProcessUtils.sleep(80);
        return false;
    }

    private static void prefetchRootHtml(int port, String cookieHdr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/").openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(3000);
            if (cookieHdr != null && !cookieHdr.isEmpty()) {
                conn.setRequestProperty("Cookie", cookieHdr);
            }
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml");
            if (conn.getResponseCode() == 200) {
                String ct = conn.getContentType();
                if (ct != null && ct.toLowerCase().contains("text/html")) {
                    try (InputStream in = conn.getInputStream()) {
                        String html = IoUtil.readAll(in, "UTF-8");
                        if (html != null && !html.isEmpty()) {
                            CoreRuntimeState.setCachedInitialHtml(html);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String extractAuthSetCookie(Map<String, List<String>> headers) {
        if (headers == null) return null;
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() != null && "set-cookie".equalsIgnoreCase(e.getKey()) && e.getValue() != null) {
                for (String c : e.getValue()) {
                    if (c != null && c.startsWith("helicon_token=")) {
                        return c;
                    }
                }
                if (!e.getValue().isEmpty()) {
                    return e.getValue().get(0);
                }
            }
        }
        return null;
    }

    public static void warmDefaultWorkspace(int port, String password, File workspaceDir) {
        if (workspaceDir != null && !workspaceDir.isDirectory()) {
            workspaceDir.mkdirs();
        }
    }

    public static String mintSessionToken(int port, String password) {
        return CoreRuntimeState.sessionCookieHeader != null ? CoreRuntimeState.sessionCookieHeader : password;
    }
}
