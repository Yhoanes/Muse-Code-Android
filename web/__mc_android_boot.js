/* Muse Code for Android — WebView Polyfills, Keystore Vault UI, OLED Mode, SAF Picker, OTA & ARM64 MCP Marketplace.
 * Capability-hardened: captures window.__MC_BRIDGE_TOKEN__ into a private closure and deletes it immediately.
 */
(function () {
  "use strict";
  if (window.__MC_BOOT_INITIALIZED__) return;
  window.__MC_BOOT_INITIALIZED__ = true;

  // 0. WebView compatibility polyfills (Chromium < 120)
  if (typeof Promise !== "undefined" && typeof Promise.withResolvers !== "function") {
    Promise.withResolvers = function () {
      var res, rej;
      var p = new Promise(function (a, b) { res = a; rej = b; });
      return { promise: p, resolve: res, reject: rej };
    };
  }
  if (typeof Object.hasOwn !== "function") {
    Object.hasOwn = function (obj, prop) { return Object.prototype.hasOwnProperty.call(obj, prop); };
  }
  if (typeof AbortSignal !== "undefined" && typeof AbortSignal.timeout !== "function") {
    AbortSignal.timeout = function (ms) {
      var c = new AbortController();
      setTimeout(function () { try { c.abort(new DOMException("Timeout", "TimeoutError")); } catch (_) { c.abort(); } }, ms);
      return c.signal;
    };
  }
  if (!Array.prototype.toSorted) {
    Object.defineProperty(Array.prototype, "toSorted", {
      value: function (cmp) { var a = Array.prototype.slice.call(this); return cmp !== undefined ? a.sort(cmp) : a.sort(); },
      writable: true, configurable: true
    });
  }
  if (!Array.prototype.toReversed) {
    Object.defineProperty(Array.prototype, "toReversed", {
      value: function () { return Array.prototype.slice.call(this).reverse(); },
      writable: true, configurable: true
    });
  }

  // 1. Capture and erase capability token
  var TOKEN = "";
  try {
    if (typeof window.__MC_BRIDGE_TOKEN__ === "string") {
      TOKEN = window.__MC_BRIDGE_TOKEN__;
      try { delete window.__MC_BRIDGE_TOKEN__; } catch (_) { window.__MC_BRIDGE_TOKEN__ = undefined; }
    }
  } catch (_) {}

  var A = window.Android || null;
  var cbSeq = 0;
  var pendingCbs = {};
  window.__mcOnPluginOpDone = function (cbId, resultJson) {
    var fn = pendingCbs[cbId];
    if (fn) {
      delete pendingCbs[cbId];
      try { fn(typeof resultJson === "string" ? JSON.parse(resultJson) : resultJson); }
      catch (_) { fn({ ok: false, error: "Invalid bridge JSON" }); }
    }
  };
  window.__mcOnDirectoryPicked = function (cbId, pickedPath) {
    var fn = pendingCbs[cbId];
    if (fn) {
      delete pendingCbs[cbId];
      fn(pickedPath || "");
    }
  };
  window.__mcOnPluginsAutoSynced = function () {
    window.dispatchEvent(new Event("mc-android-state"));
  };

  function nextCb(fn) {
    var id = "mc_cb_" + (++cbSeq) + "_" + Date.now();
    pendingCbs[id] = fn;
    return id;
  }

  function applyOled(on) {
    try { localStorage.setItem("mc.oled", on ? "1" : "0"); } catch (_) {}
    if (on) document.documentElement.dataset.oled = "true";
    else delete document.documentElement.dataset.oled;
    if (A && typeof A.onVisualThemeChanged === "function") {
      try {
        var t = document.documentElement.dataset.theme || "dark";
        A.onVisualThemeChanged(on && t === "dark" ? "oled" : t);
      } catch (_) {}
    }
  }

  // Restore OLED state early and keep Android status/nav bars + splash theme synced with Helicon data-theme
  try {
    if (localStorage.getItem("mc.oled") === "1") applyOled(true);
  } catch (_) {}
  function syncAndroidTheme() {
    if (!A || typeof A.onVisualThemeChanged !== "function") return;
    try {
      var oledOn = document.documentElement.dataset.oled === "true";
      var t = document.documentElement.dataset.theme || "dark";
      A.onVisualThemeChanged(oledOn && t === "dark" ? "oled" : t);
    } catch (_) {}
  }
  try {
    var themeObs = new MutationObserver(syncAndroidTheme);
    themeObs.observe(document.documentElement, { attributes: true, attributeFilter: ["data-theme", "data-oled"] });
    syncAndroidTheme();
  } catch (_) {}

  // Visual viewport / keyboard inset adaptation
  function updateInsets() {
    try {
      if (window.visualViewport) {
        var kb = Math.max(0, Math.round(window.innerHeight - window.visualViewport.height - window.visualViewport.offsetTop));
        document.documentElement.style.setProperty("--mc-kb-height", kb + "px");
      }
    } catch (_) {}
  }
  if (window.visualViewport) {
    window.visualViewport.addEventListener("resize", updateInsets);
    window.visualViewport.addEventListener("scroll", updateInsets);
  }

  // Minimal clean modal helper for API Key Vault & ARM64 MCP Marketplace
  function removeModal(id) {
    var el = document.getElementById(id);
    if (el && el.parentNode) el.parentNode.removeChild(el);
  }

  function makeBackdrop(id) {
    removeModal(id);
    var bg = document.createElement("div");
    bg.id = id;
    bg.style.cssText = "position:fixed;inset:0;z-index:9999;background:rgba(0,0,0,.65);display:flex;align-items:center;justify-content:center;padding:16px;font-family:var(--font-sans,system-ui,sans-serif);";
    bg.addEventListener("click", function (e) { if (e.target === bg) removeModal(id); });
    document.body.appendChild(bg);
    return bg;
  }

  function promptApiKeyModal() {
    var bg = makeBackdrop("mc-apikey-modal");
    var card = document.createElement("div");
    card.style.cssText = "width:min(420px,100%);background:var(--bg-raised,#18191d);color:var(--fg,#f3f4f6);border:1px solid var(--border-strong,rgba(255,255,255,.16));border-radius:16px;padding:20px;box-shadow:0 20px 50px rgba(0,0,0,.5);";
    card.innerHTML =
      '<h3 style="margin:0 0 6px;font-size:16px;font-weight:600;">META_API_KEY</h3>' +
      '<p style="margin:0 0 14px;font-size:12px;color:var(--fg-muted,#9ca3af);line-height:1.45;">' +
      'Sealed with hardware-backed Android Keystore AES-256-GCM and injected only in memory. Saving restarts the local Muse server.' +
      '</p>' +
      '<input id="mc-apikey-input" type="password" placeholder="Paste your Meta Model API key" ' +
      'style="width:100%;box-sizing:border-box;height:40px;padding:0 12px;border-radius:10px;border:1px solid var(--border-strong,rgba(255,255,255,.2));background:var(--bg-sunken,#0f1014);color:var(--fg,#f3f4f6);font-size:13px;outline:none;" />' +
      '<div style="display:flex;justify-content:flex-end;gap:8px;margin-top:16px;">' +
      '<button id="mc-apikey-cancel" type="button" style="height:34px;padding:0 14px;border-radius:8px;border:none;background:transparent;color:var(--fg-muted,#9ca3af);font-size:13px;cursor:pointer;">Cancel</button>' +
      '<button id="mc-apikey-save" type="button" style="height:34px;padding:0 16px;border-radius:8px;border:none;background:var(--accent,#3b82f6);color:#fff;font-size:13px;font-weight:500;cursor:pointer;">Save &amp; Restart</button>' +
      '</div>';
    bg.appendChild(card);
    card.querySelector("#mc-apikey-cancel").onclick = function () { removeModal("mc-apikey-modal"); };
    card.querySelector("#mc-apikey-save").onclick = function () {
      var val = (card.querySelector("#mc-apikey-input").value || "").trim();
      if (!val || !A || typeof A.setMetaApiKeyAuth !== "function") return;
      A.setMetaApiKeyAuth(TOKEN, val);
      removeModal("mc-apikey-modal");
      window.dispatchEvent(new Event("mc-android-state"));
    };
  }

  function openPluginsModal() {
    var bg = makeBackdrop("mc-plugins-modal");
    var card = document.createElement("div");
    card.style.cssText = "width:min(620px,100%);max-height:85vh;display:flex;flex-direction:column;background:var(--bg-raised,#18191d);color:var(--fg,#f3f4f6);border:1px solid var(--border-strong,rgba(255,255,255,.16));border-radius:16px;overflow:hidden;box-shadow:0 20px 50px rgba(0,0,0,.5);";
    card.innerHTML =
      '<div style="display:flex;align-items:center;justify-content:space-between;padding:16px 20px;border-bottom:1px solid var(--border,rgba(255,255,255,.1));">' +
      '<div><div style="font-size:15px;font-weight:600;">Android ARM64 MCP Plugins</div>' +
      '<div id="mc-plg-sub" style="font-size:11px;color:var(--fg-muted,#9ca3af);">Syncs into ~/.config/muse/settings.json &amp; ~/.agents/skills/</div></div>' +
      '<button id="mc-plg-close" type="button" style="border:none;background:transparent;color:var(--fg-muted,#9ca3af);font-size:20px;cursor:pointer;padding:4px 8px;">&times;</button>' +
      '</div>' +
      '<div id="mc-plg-body" style="padding:12px 16px;overflow-y:auto;display:flex;flex-direction:column;gap:8px;font-size:13px;">Loading catalog...</div>';
    bg.appendChild(card);
    card.querySelector("#mc-plg-close").onclick = function () { removeModal("mc-plugins-modal"); };
    var body = card.querySelector("#mc-plg-body");
    var sub = card.querySelector("#mc-plg-sub");

    function render(catalog, installed, statusLabel) {
      var list = (catalog && Array.isArray(catalog.plugins)) ? catalog.plugins : [];
      if (statusLabel) sub.textContent = statusLabel;
      if (!list.length) { body.textContent = "No plugins found in catalog."; return; }
      body.innerHTML = "";
      list.forEach(function (p) {
        var name = p.name || p.id || "";
        var meta = installed && installed[name];
        var isInstalled = Boolean(meta && (meta === true || meta.installed !== false));
        var row = document.createElement("div");
        row.style.cssText = "display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px;border-radius:12px;background:var(--bg-sunken,#0f1014);border:1px solid var(--border,rgba(255,255,255,.08));";
        var info = document.createElement("div");
        info.style.cssText = "min-width:0;flex:1;";
        var title = document.createElement("div");
        title.style.cssText = "font-weight:600;font-size:13px;";
        title.textContent = (p.displayName || p.name || name) + (p.version ? " v" + p.version : "");
        var desc = document.createElement("div");
        desc.style.cssText = "font-size:11px;color:var(--fg-muted,#9ca3af);margin-top:2px;line-height:1.35;";
        desc.textContent = p.description || "";
        info.appendChild(title); info.appendChild(desc);

        var btn = document.createElement("button");
        btn.type = "button";
        btn.textContent = isInstalled ? "Uninstall" : "Install";
        btn.style.cssText = "flex-shrink:0;height:30px;padding:0 12px;border-radius:8px;border:none;font-size:12px;font-weight:500;cursor:pointer;" +
          (isInstalled ? "background:rgba(239,68,68,.16);color:#f87171;" : "background:var(--accent,#3b82f6);color:#fff;");
        btn.onclick = function () {
          if (!A) return;
          btn.disabled = true; btn.textContent = isInstalled ? "Removing..." : "Installing...";
          var cb = nextCb(function () { loadCatalog(false); });
          try {
            if (isInstalled) {
              A.uninstallMarketplacePluginAsync(TOKEN, cb, name);
            } else {
              A.installMarketplacePluginAsync(TOKEN, cb, name, p.archiveUrl || p.url || "", p.id || name, p.marketplace || "antigravity-android-plugins", p.version || "");
            }
          } catch (e) {
            btn.disabled = false; btn.textContent = "Retry";
          }
        };
        row.appendChild(info); row.appendChild(btn);
        body.appendChild(row);
      });
    }

    function readInstalled() {
      try { return JSON.parse(A && A.listAndroidPluginsAuth ? A.listAndroidPluginsAuth(TOKEN) : "{}"); }
      catch (_) { return {}; }
    }

    function loadCatalog(force) {
      var installed = readInstalled();
      // 1. Render bundled catalog immediately so UI never blocks on network
      fetch("/__mc_plugins_catalog.json", { cache: "no-store" })
        .then(function (r) { return r.json(); })
        .then(function (c) {
          if (c && Array.isArray(c.plugins) && c.plugins.length) {
            render(c, installed, c.plugins.length + " ARM64 plugins (checking live updates...)");
          }
        })
        .catch(function () {});

      // 2. Refresh live from GitHub via native bridge (safe try/catch)
      if (A && typeof A.fetchPluginsCatalogAsync === "function") {
        try {
          A.fetchPluginsCatalogAsync(TOKEN, nextCb(function (cat) {
            if (cat && Array.isArray(cat.plugins) && cat.plugins.length) {
              render(cat, readInstalled(), cat.plugins.length + " ARM64 plugins · " + (cat.source === "github" ? "Live GitHub" : "Bundled"));
            }
          }), Boolean(force));
        } catch (e) {
          sub.textContent = "Offline / bundled catalog";
        }
      }
    }
    loadCatalog(true);
  }

  // Expose platform bridge consumed by patched Helicon SettingsPage.tsx & Home.tsx
  var platform = {
    versionName: (A && typeof A.getAppVersion === "function") ? (A.getAppVersion() || "1.5.1-r1") : "1.5.1-r1",
    isOled: function () { try { return localStorage.getItem("mc.oled") === "1"; } catch (_) { return false; } },
    setOled: applyOled,
    hasApiKey: function () { return Boolean(A && typeof A.hasMetaApiKeyAuth === "function" && A.hasMetaApiKeyAuth(TOKEN)); },
    promptApiKey: promptApiKeyModal,
    clearApiKey: function () { if (A && typeof A.clearMetaApiKeyAuth === "function") A.clearMetaApiKeyAuth(TOKEN); },
    openPlugins: openPluginsModal,
    openUrl: function (url) { if (A && typeof A.openUrlAuth === "function" && url) A.openUrlAuth(TOKEN, String(url)); },
    checkOtaUpdate: function () { if (A && typeof A.checkForAppUpdates === "function") A.checkForAppUpdates(true); },
    pickFolder: function () {
      if (!A || typeof A.pickProjectDirectoryAuth !== "function") return;
      A.pickProjectDirectoryAuth(TOKEN, nextCb(function (pickedPath) {
        if (!pickedPath) return;
        fetch("/api/projects", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ cwd: pickedPath })
        }).then(function (res) {
          if (!res.ok) {
            return res.json().then(function (j) {
              alert((j && j.error) || ("Could not add folder: " + pickedPath));
            }).catch(function () {
              alert("Could not add folder: " + pickedPath);
            });
          }
          window.location.reload();
        }).catch(function (err) {
          alert("Could not add folder: " + (err && err.message ? err.message : pickedPath));
        });
      }));
    }
  };
  try {
    Object.defineProperty(window, "__MC_ANDROID_PLATFORM__", { value: Object.freeze(platform), writable: false, configurable: false, enumerable: true });
  } catch (_) {
    window.__MC_ANDROID_PLATFORM__ = platform;
  }

  // Signal native splash screen dismissal once Helicon mounts into #root
  var uiNotified = false;
  function notifyReady() {
    if (uiNotified) return;
    var root = document.getElementById("root");
    if (root && root.childNodes && root.childNodes.length > 0) {
      uiNotified = true;
      if (A && typeof A.onUiReady === "function") {
        try { A.onUiReady(); } catch (_) {}
      }
    }
  }
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", function () {
      notifyReady();
      var obs = new MutationObserver(function () { notifyReady(); if (uiNotified) obs.disconnect(); });
      obs.observe(document.documentElement, { childList: true, subtree: true });
      setTimeout(function () { if (!uiNotified && A && A.onUiReady) { uiNotified = true; try { A.onUiReady(); } catch (_) {} } }, 4000);
    });
  } else {
    notifyReady();
    setTimeout(notifyReady, 250);
  }

  // Plan usage pill: Muse subscription usage — used % of the rolling short window (usually
  // 5h) and of the weekly cap — from Helicon's GET /api/plan-usage (the same numbers the
  // Usage page PlanMeter bars show). Placed immediately left of the telemetry timing pill,
  // whose label carries the tok/s rate. Muse only reports usage with a model call, so a
  // slow poll is enough; before the first report the pill shows "--".
  var PLAN_PILL_ID = "mc-plan-pill";
  var planPill = null;
  var planUsage = null;
  var planBusy = false;
  var planLastEnsure = 0;

  function planToneColor(pct) {
    if (pct >= 90) return "#dc2626";
    if (pct >= 70) return "#d97706";
    return "";
  }

  function planPctText(win) {
    var pct = Math.max(0, Math.min(100, Math.round(win.usedPercent || 0)));
    if (pct === 0 && win.resetsAtMs > Date.now()) return "<1%";
    return pct + "%";
  }

  function planWindowLabel(win) {
    var m = win.windowDurationMins;
    if (!m) return "win";
    if (m === 300) return "5h";
    if (m % 60 === 0) return (m / 60) + "h";
    return m + "m";
  }

  function planResetText(win) {
    var left = win.resetsAtMs - Date.now();
    if (!(left > 0)) return "reset";
    var mins = Math.round(left / 60000);
    if (mins < 60) return "resets in " + mins + "m";
    var hours = Math.floor(mins / 60);
    if (hours < 48) return "resets in " + hours + "h " + (mins % 60) + "m";
    return "resets in " + Math.floor(hours / 24) + "d " + (hours % 24) + "h";
  }

  function planSeg(label, win) {
    var pct = Math.max(0, Math.min(100, Math.round(win.usedPercent || 0)));
    var color = planToneColor(pct);
    return "<span>" + label + " <b style=\"font-weight:600" + (color ? ";color:" + color : "") + "\">" + planPctText(win) + "</b></span>";
  }

  function renderPlanPill() {
    if (!planPill) return;
    if (!planUsage || !planUsage.window || !planUsage.weekly) {
      planPill.innerHTML =
        "<span>5h <b style=\"font-weight:600\">--</b></span>" +
        "<span aria-hidden=\"true\">·</span>" +
        "<span>wk <b style=\"font-weight:600\">--</b></span>";
      planPill.title =
        "Muse plan usage: send a prompt in a thread and the 5-hour and weekly percentages " +
        "reported by Muse appear here.";
      planPill.style.opacity = "0.7";
      return;
    }
    var w = planUsage.window;
    var k = planUsage.weekly;
    planPill.innerHTML = planSeg(planWindowLabel(w), w) + "<span aria-hidden=\"true\">·</span>" + planSeg("wk", k);
    var stale = !!planUsage.observedAtMs && Date.now() - planUsage.observedAtMs > 30 * 60 * 1000;
    planPill.style.opacity = stale ? "0.6" : "";
    planPill.title =
      "Muse plan usage — " + planWindowLabel(w) + " window: " + planPctText(w) + " used (" + planResetText(w) + ")" +
      " · Weekly: " + planPctText(k) + " used (" + planResetText(k) + ")" +
      (stale ? " · Not updated in over 30 minutes" : "");
  }

  function buildPlanPill() {
    var el = document.createElement("span");
    el.id = PLAN_PILL_ID;
    el.className = "inline-flex h-7 shrink-0 items-center gap-1.5 rounded-lg px-2 text-2xs text-subtle tabular-nums";
    el.style.cursor = "default";
    el.setAttribute("aria-label", "Muse plan usage");
    planPill = el;
    renderPlanPill();
    return el;
  }

  function findTimingPill() {
    var btn = document.querySelector('button[aria-label="Session timing"]');
    if (btn) return btn;
    var buttons = document.querySelectorAll("button");
    for (var i = 0; i < buttons.length; i++) {
      if (buttons[i].textContent && buttons[i].textContent.indexOf("tok/s") !== -1) return buttons[i];
    }
    return null;
  }

  function ensurePlanPill() {
    var now = Date.now();
    if (now - planLastEnsure < 700) return;
    planLastEnsure = now;
    var btn = findTimingPill();
    if (!btn || !btn.parentNode) return;
    if (!planPill) buildPlanPill();
    if (planPill.parentNode !== btn.parentNode || planPill.nextSibling !== btn) {
      btn.parentNode.insertBefore(planPill, btn);
    }
    if (!planUsage) fetchPlanUsage();
  }

  function fetchPlanUsage() {
    if (planBusy) return;
    planBusy = true;
    fetch("/api/plan-usage", { cache: "no-store" })
      .then(function (res) { return res.ok ? res.json() : null; })
      .then(function (j) {
        planBusy = false;
        if (j && j.usage) {
          planUsage = j.usage;
          renderPlanPill();
        }
      })
      .catch(function () { planBusy = false; });
  }

  function initPlanPill() {
    var obs = new MutationObserver(function () { ensurePlanPill(); });
    obs.observe(document.documentElement, { childList: true, subtree: true });
    setInterval(ensurePlanPill, 3000);
    setInterval(fetchPlanUsage, 60000);
    document.addEventListener("visibilitychange", function () {
      if (!document.hidden) fetchPlanUsage();
    });
    fetchPlanUsage();
  }
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", initPlanPill);
  } else {
    initPlanPill();
  }
})();
