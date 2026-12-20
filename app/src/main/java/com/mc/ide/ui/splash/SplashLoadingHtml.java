package com.mc.ide.ui.splash;

import android.webkit.WebView;

/**
 * Renders the Muse Code animated geometric M emblem + subtle three-dot loader
 * while CoreInstaller / Muse Code Host starts up.
 */
public final class SplashLoadingHtml {

    private static final String MUSE_LOGO_SVG =
            "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"60\" height=\"60\" fill=\"none\" viewBox=\"0 0 128 128\">"
            + "<defs>"
            + "<linearGradient id=\"mcDot\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"1\">"
            + "<stop offset=\"0%\" stop-color=\"#60a5fa\"/>"
            + "<stop offset=\"100%\" stop-color=\"#2563eb\"/>"
            + "</linearGradient>"
            + "</defs>"
            + "<circle cx=\"64\" cy=\"26\" r=\"10\" fill=\"url(#mcDot)\">"
            + "<animate attributeName=\"opacity\" dur=\"1.5s\" repeatCount=\"indefinite\" values=\"1;0.45;1\"/>"
            + "</circle>"
            + "<path d=\"M28 96V38L64 76L100 38V96\" stroke=\"#f8fafc\" stroke-width=\"13\" stroke-linecap=\"round\" stroke-linejoin=\"round\">"
            + "<animate attributeName=\"opacity\" begin=\"0.35s\" dur=\"1.5s\" repeatCount=\"indefinite\" values=\"1;0.65;1\"/>"
            + "</path>"
            + "<rect x=\"42\" y=\"104\" width=\"44\" height=\"7\" rx=\"3.5\" fill=\"#3b82f6\">"
            + "<animate attributeName=\"opacity\" begin=\"0.7s\" dur=\"1.5s\" repeatCount=\"indefinite\" values=\"1;0.4;1\"/>"
            + "</rect>"
            + "</svg>";

    private SplashLoadingHtml() {
    }

    public static String getLoadingHtml(String foregroundColor, String backgroundColor) {
        return "<!DOCTYPE html>\n"
                + "<html>\n"
                + "<head>\n"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n"
                + "<style>\n"
                + "  :root { --bg: " + backgroundColor + "; --fg: " + foregroundColor + "; }\n"
                + "  html, body {\n"
                + "    margin: 0; padding: 0; height: 100%; width: 100%;\n"
                + "    background: var(--bg); color: var(--fg);\n"
                + "    display: flex; flex-direction: column; gap: 20px;\n"
                + "    align-items: center; justify-content: center;\n"
                + "    overflow: hidden; -webkit-user-select: none;\n"
                + "  }\n"
                + "  .mc-shell {\n"
                + "    width: 92px; height: 92px; border-radius: 24px;\n"
                + "    background: linear-gradient(180deg, #0b1120 0%, #0f172a 100%);\n"
                + "    border: 1px solid rgba(96,165,250,0.18);\n"
                + "    box-shadow: 0 18px 28px rgba(0,0,0,0.28);\n"
                + "    display: flex; align-items: center; justify-content: center;\n"
                + "    color: #ffffff;\n"
                + "  }\n"
                + "  @keyframes dot-bounce {\n"
                + "    0%, 100% { transform: translateY(0); opacity: 0.4; }\n"
                + "    25% { transform: translateY(-3px); opacity: 1; }\n"
                + "    50% { transform: translateY(0); opacity: 0.4; }\n"
                + "  }\n"
                + "  .animate-dot-bounce {\n"
                + "    display: inline-block; width: 4.5px; height: 4.5px; border-radius: 50%;\n"
                + "    background-color: var(--fg);\n"
                + "    animation: dot-bounce 1.4s ease-in-out infinite;\n"
                + "  }\n"
                + "</style>\n"
                + "</head>\n"
                + "<body>\n"
                + "  <div class=\"mc-shell\">" + MUSE_LOGO_SVG + "</div>\n"
                + "  <span style=\"display:inline-flex;align-items:center;gap:5px;height:16px;padding:0 4px;\" aria-label=\"Loading\">\n"
                + "    <span class=\"animate-dot-bounce\" style=\"animation-delay:0ms;\"></span>\n"
                + "    <span class=\"animate-dot-bounce\" style=\"animation-delay:140ms;\"></span>\n"
                + "    <span class=\"animate-dot-bounce\" style=\"animation-delay:280ms;\"></span>\n"
                + "  </span>\n"
                + "</body>\n"
                + "</html>\n";
    }

    public static void load(WebView splashView, String foregroundColor, String backgroundColor) {
        if (splashView == null) {
            return;
        }
        splashView.loadDataWithBaseURL(null, getLoadingHtml(foregroundColor, backgroundColor),
                "text/html", "utf-8", null);
    }
}
