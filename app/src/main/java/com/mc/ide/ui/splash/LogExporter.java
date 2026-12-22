package com.mc.ide.ui.splash;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Environment;
import android.widget.Toast;

import com.mc.ide.core.CoreRuntimeState;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/** Collects diagnostics and core logs for user export and debugging. */
public final class LogExporter {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_LOG_BYTES = 300_000;

    private LogExporter() {
    }

    private static String tr(String es, String en) {
        String lang = Locale.getDefault().getLanguage();
        return (lang != null && lang.startsWith("es")) ? es : en;
    }

    public static String collectDiagnostics(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Muse Code Diagnostics ===\n");
        sb.append("Timestamp: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append("\n");
        String verName = com.mc.ide.runtime.RuntimeConfig.CORE_VERSION;
        long verCode = com.mc.ide.BuildConfig.VERSION_CODE;
        if (context != null) {
            try {
                android.content.pm.PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                verName = pi.versionName;
                verCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? pi.getLongVersionCode() : pi.versionCode;
            } catch (Exception ignored) {
            }
        }
        sb.append("App Version: ").append(verName).append(" (versionCode ").append(verCode).append(")\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        sb.append("Android OS: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("Supported ABIs: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append("\n");
        sb.append("Last Error: ").append(CoreRuntimeState.lastError != null ? CoreRuntimeState.lastError : "none").append("\n");
        sb.append("Server URL: ").append(CoreRuntimeState.serverUrl != null ? CoreRuntimeState.serverUrl : "none").append("\n");
        sb.append("External crash logs (auto-written): Download/Muse_Code/crash-*.txt, "
                + "Download/Muse_Code/errors.txt, Download/Muse_Code/app.log.txt (START/READY markers)\n");
        sb.append("\n=== Java Crash Log (files/logs/crash.log) ===\n");
        if (context == null) {
            sb.append("(context is null; cannot locate crash log)\n");
        } else {
            String crashTail = com.mc.ide.core.CrashReporter.readCrashLogTail(
                    context.getFilesDir(), 128 * 1024);
            sb.append(crashTail.isEmpty()
                    ? "(logs/crash.log is empty or does not exist — no Java crash recorded)\n"
                    : crashTail);
        }
        sb.append("\n=== Core Log (files/logs/core.log) ===\n");

        if (context == null) {
            sb.append("(context is null; cannot locate log file)\n");
            return sb.toString();
        }

        File logFile = new File(context.getFilesDir(), "logs/core.log");
        if (!logFile.exists() || logFile.length() == 0) {
            sb.append("(logs/core.log is empty or does not exist)\n");
        } else {
            try {
                long len = logFile.length();
                long skipBytes = Math.max(0, len - MAX_LOG_BYTES);
                try (FileInputStream fis = new FileInputStream(logFile)) {
                    if (skipBytes > 0) {
                        long skipped = fis.skip(skipBytes);
                        sb.append("... [truncated ").append(skipped).append(" bytes; showing last ")
                                .append(len - skipped).append(" bytes of ").append(len).append(" total] ...\n");
                    }
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(fis, UTF8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            sb.append(line).append("\n");
                        }
                    }
                }
            } catch (Exception e) {
                sb.append("Error reading log file: ").append(e.getMessage()).append("\n");
            }
        }
        return sb.toString();
    }

    public static void copyToClipboard(Context context) {
        if (context == null) {
            return;
        }
        try {
            String report = collectDiagnostics(context);
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                ClipData clip = ClipData.newPlainText("Muse Code Logs", report);
                cm.setPrimaryClip(clip);
                Toast.makeText(context, tr("Registro copiado al portapapeles",
                        "Logs copied to clipboard"), Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(context, tr("Error al copiar registro: ",
                    "Failed to copy logs: ") + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    public static void saveAndShare(Context context) {
        if (context == null) {
            return;
        }
        try {
            String report = collectDiagnostics(context);
            File savedFile = null;

            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            String fileName = "muse-logs-" + stamp + ".txt";
            File downloadsDir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), com.mc.ide.core.CrashReporter.EXTERNAL_DIR_NAME);
            if (downloadsDir != null && (downloadsDir.exists() || downloadsDir.mkdirs())) {
                File target = new File(downloadsDir, fileName);
                try (OutputStreamWriter writer = new OutputStreamWriter(new FileOutputStream(target), UTF8)) {
                    writer.write(report);
                    savedFile = target;
                } catch (Exception ignored) {
                }
            }

            if (savedFile == null) {
                File directDir = new File("/storage/emulated/0/Download", com.mc.ide.core.CrashReporter.EXTERNAL_DIR_NAME);
                if (directDir.exists() || directDir.mkdirs()) {
                    File direct = new File(directDir, fileName);
                    try (OutputStreamWriter writer = new OutputStreamWriter(new FileOutputStream(direct), UTF8)) {
                        writer.write(report);
                        savedFile = direct;
                    } catch (Exception ignored) {
                    }
                }
            }

            if (savedFile == null) {
                File appExternal = context.getExternalFilesDir(null);
                if (appExternal != null && (appExternal.exists() || appExternal.mkdirs())) {
                    File target = new File(appExternal, "muse-core.log");
                    try (OutputStreamWriter writer = new OutputStreamWriter(new FileOutputStream(target), UTF8)) {
                        writer.write(report);
                        savedFile = target;
                    } catch (Exception ignored) {
                    }
                }
            }

            if (savedFile != null) {
                Toast.makeText(context, tr("Registro guardado en ",
                        "Logs saved to ") + savedFile.getAbsolutePath(), Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(context, tr("No se pudo guardar en Descargas",
                        "Could not write logs to Downloads"), Toast.LENGTH_SHORT).show();
            }

            Intent sendIntent = new Intent(Intent.ACTION_SEND);
            sendIntent.setType("text/plain");
            sendIntent.putExtra(Intent.EXTRA_SUBJECT, "Muse Code Logs");
            if (report.length() < MAX_LOG_BYTES) {
                sendIntent.putExtra(Intent.EXTRA_TEXT, report);
            }
            sendIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Intent chooser = Intent.createChooser(sendIntent, tr("Compartir registro", "Share logs"));
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(chooser);
        } catch (Exception e) {
            Toast.makeText(context, tr("Error al exportar registro: ",
                    "Failed to export logs: ") + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }
}
