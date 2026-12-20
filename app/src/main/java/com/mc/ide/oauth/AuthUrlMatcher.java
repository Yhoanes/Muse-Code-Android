package com.mc.ide.oauth;

import android.net.Uri;

import java.util.Locale;

/** Recognizes Meta / provider OAuth URLs that must open in Chrome Custom Tabs instead of WebView. */
public final class AuthUrlMatcher {

    public boolean isAuthUrl(String url) {
        if (url == null) {
            return false;
        }
        Uri uri;
        try {
            uri = Uri.parse(url);
        } catch (Exception e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            return false;
        }
        String host = uri.getHost();
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.US);
        String path = uri.getPath();
        if (path == null) {
            path = "";
        }

        // Meta OIDC Device Code & Developer Auth flows
        if (host.equals("auth.meta.com") || host.endsWith(".auth.meta.com")
                || host.equals("dev.meta.ai") || host.equals("api.meta.ai")
                || host.equals("www.meta.com") || host.equals("meta.com")
                || host.equals("www.facebook.com") || host.equals("facebook.com")) {
            return path.contains("device") || path.contains("oauth") || path.contains("oidc")
                    || path.contains("login") || path.contains("authorize") || path.contains("auth");
        }
        if (host.equals("accounts.google.com") || host.endsWith(".accounts.google.com")
                || host.equals("accounts.googleusercontent.com")
                || host.equals("oauth2.googleapis.com")
                || host.equals("auth.openai.com")
                || host.equals("login.microsoftonline.com")) {
            return true;
        }
        if ((host.equals("google.com") || host.endsWith(".google.com"))
                && path.contains("/o/oauth2")) {
            return true;
        }
        if (host.equals("github.com") && path.startsWith("/login/")) {
            return true;
        }
        return false;
    }
}
