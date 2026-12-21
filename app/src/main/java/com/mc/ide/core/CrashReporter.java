package com.mc.ide.core;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Persists Java crashes that previously vanished with no trace.
 *
 * <p>Without a default uncaught-exception handler, an uncaught throwable on the
 * main thread kills the process and the only evidence is a transient logcat
 * line the user never sees (the in-app log export covers core.log only, and
 * core.log is rewritten on every core restart). This handler appends the full
 * stack trace to {@code logs/crash.log} first, then delegates to the previous
 * default handler so Android's normal crash behaviour is unchanged.
 *
 * <p>Background threads additionally report non-fatal throwables through
 * {@link #reportNonFatal(Context, String, Throwable)} instead of dying
 * silently. The next launch surfaces a one-line summary of the latest crash
 * on the splash screen via {@link #pendingSummary(Context)}, and
 * {@link #readCrashLogTail(File, int)} feeds the existing log exporter.
 */
public final class CrashReporter {

    private static final String TAG = "CrashReporter";
    public static final String CRASH_LOG_NAME = "crash.log";
    private static final long MAX_LOG_BYTES = 1024 * 1024L;
    private static final String PREFS = "mc_crash_reporter";
    private static final String KEY_SEEN_TS = "seen_crash_ts";
    private static final String HEADER_PREFIX = "=== CRASH ts=";
    /** User-visible log folder: {@code Download/Muse_Code} (crash-*.txt, errors.txt, app.log.txt). */
    public static final String EXTERNAL_DIR_NAME = "Muse_Code";
    private static final long MAX_EXTERNAL_APPEND_BYTES = 512 * 1024L;
    private static final Charset UTF8 = StandardCharsets.UTF_8;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static volatile Thread.UncaughtExceptionHandler previousHandler;
    private static volatile Context appContextRef;

    private CrashReporter() {
    }

    /** Installs the default uncaught-exception handler. Idempotent; call first in entry points. */
    public static void install(Context context) {
        if (context == null || !INSTALLED.compareAndSet(false, true)) {
            return;
        }
        appContextRef = context.getApplicationContext();
        previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable throwable) {
                try {
                    appendRecord(appContextRef, "CRASH", thread.getName(), throwable);
                } catch (Throwable ignored) {
                    // Never let reporting mask the original crash.
                }
                Thread.UncaughtExceptionHandler prev = previousHandler;
                if (prev != null) {
                    prev.uncaughtException(thread, throwable);
                } else {
                    Log.e(TAG, "Uncaught exception on thread " + thread.getName(), throwable);
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(10);
                }
            }
        });
        Log.i(TAG, "crash reporter installed (log: logs/" + CRASH_LOG_NAME + ")");
        // Startup marker: if the process dies during launch (including native
        // aborts the Java handler cannot catch), app.log.txt shows a START line
        // with no matching READY line, localizing the death to the startup phase.
        String startLine = "START ts=" + System.currentTimeMillis()
                + " date=" + nowStamp()
                + " pid=" + android.os.Process.myPid()
                + " version=" + safeVersion(appContextRef);
        appendInternalLine(appContextRef, "=== " + startLine + " ===");
        externalAppend(appContextRef, "app.log.txt", startLine + "\n");
    }

    /** Records that the UI became ready in this process (paired with the START marker). */
    public static void markReady(Context context) {
        if (context == null) {
            return;
        }
        Context ctx = context.getApplicationContext();
        String line = "READY ts=" + System.currentTimeMillis()
                + " date=" + nowStamp()
                + " pid=" + android.os.Process.myPid();
        appendInternalLine(ctx, "=== " + line + " ===");
        externalAppend(ctx, "app.log.txt", line + "\n");
    }

    private static String nowStamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private static synchronized void appendInternalLine(Context context, String line) {
        if (context == null) {
            return;
        }
        try {
            File dir = new File(context.getFilesDir(), "logs");
            if (!dir.isDirectory()) {
                dir.mkdirs();
            }
            File logFile = new File(dir, CRASH_LOG_NAME);
            rotateIfLarge(logFile);
            try (Writer out = new OutputStreamWriter(new FileOutputStream(logFile, true), UTF8)) {
                out.write(line);
                out.write('\n');
                out.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Records a throwable that was caught by a background thread instead of crashing the process. */
    public static void reportNonFatal(Context context, String where, Throwable throwable) {
        if (context == null || throwable == null) {
            return;
        }
        try {
            appendRecord(context.getApplicationContext(), "NON-FATAL", where, throwable);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Returns a short summary of the newest crash if it has not been shown yet,
     * marking it seen. Returns null when there is nothing new to surface.
     */
    public static synchronized String pendingSummary(Context context) {
        if (context == null) {
            return null;
        }
        Context ctx = context.getApplicationContext();
        String tail = readCrashLogTail(ctx.getFilesDir(), 64 * 1024);
        if (tail == null || tail.isEmpty()) {
            return null;
        }
        int headerAt = tail.lastIndexOf(HEADER_PREFIX);
        if (headerAt < 0) {
            return null;
        }
        String record = tail.substring(headerAt);
        long ts = parseHeaderTs(record);
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long seen = prefs.getLong(KEY_SEEN_TS, 0L);
        if (ts <= seen) {
            return null;
        }
        prefs.edit().putLong(KEY_SEEN_TS, ts).apply();
        String[] lines = record.split("\n");
        StringBuilder sb = new StringBuilder();
        int take = Math.min(lines.length, 7);
        for (int i = 0; i < take; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    /** Reads the last {@code maxBytes} of logs/crash.log (UTF-8), or "" when absent. */
    public static String readCrashLogTail(File filesDir, int maxBytes) {
        if (filesDir == null) {
            return "";
        }
        File logFile = new File(new File(filesDir, "logs"), CRASH_LOG_NAME);
        if (!logFile.isFile() || logFile.length() == 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            long len = raf.length();
            long start = Math.max(0L, len - maxBytes);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String chunk = new String(buf, UTF8);
            int nl = start > 0 ? chunk.indexOf('\n') : -1;
            return nl >= 0 ? chunk.substring(nl + 1) : chunk;
        } catch (Exception e) {
            return "";
        }
    }

    public static File crashLogFile(File filesDir) {
        return new File(new File(filesDir, "logs"), CRASH_LOG_NAME);
    }

    // ------------------------------------------------------------------
    // User-visible logs in Download/Muse_Code (best-effort; internal log above
    // remains the fallback when external storage is unavailable).
    // ------------------------------------------------------------------

    /** Appends text to a file in Download/Muse_Code. Direct path first (works with All-files access), then MediaStore (API 29+). */
    private static void externalAppend(Context context, String fileName, String text) {
        if (context == null || text == null || text.isEmpty()) {
            return;
        }
        try {
            if (externalWriteDirect(fileName, text, true)) {
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            externalWriteMediaStore(context, fileName, text, true);
        } catch (Throwable ignored) {
        }
    }

    /** Writes a new text file in Download/Muse_Code (unique name per crash). */
    private static void externalWriteNew(Context context, String fileName, String text) {
        if (context == null || text == null) {
            return;
        }
        try {
            if (externalWriteDirect(fileName, text, false)) {
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            externalWriteMediaStore(context, fileName, text, false);
        } catch (Throwable ignored) {
        }
    }

    private static boolean externalWriteDirect(String fileName, String text, boolean append) {
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), EXTERNAL_DIR_NAME);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return false;
        }
        File target = new File(dir, fileName);
        if (append) {
            rotateExternalIfLarge(target);
        }
        try (OutputStream out = new FileOutputStream(target, append)) {
            out.write(text.getBytes(UTF8));
            out.flush();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void rotateExternalIfLarge(File target) {
        try {
            if (target.isFile() && target.length() > MAX_EXTERNAL_APPEND_BYTES) {
                File rotated = new File(target.getParentFile(), target.getName() + ".1");
                rotated.delete();
                target.renameTo(rotated);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void externalWriteMediaStore(Context context, String fileName, String text,
                                                boolean append) throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }
        Uri uri = append ? findMediaStoreUri(context, fileName) : null;
        boolean inserted = false;
        if (uri == null) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + EXTERNAL_DIR_NAME + "/");
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return;
            }
            inserted = true;
        }
        try (OutputStream out = context.getContentResolver().openOutputStream(uri, append ? "wa" : "w")) {
            if (out == null) {
                return;
            }
            out.write(text.getBytes(UTF8));
            out.flush();
        }
        if (inserted) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            context.getContentResolver().update(uri, done, null, null);
        }
    }

    private static Uri findMediaStoreUri(Context context, String fileName) {
        try (android.database.Cursor cursor = context.getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Downloads._ID},
                MediaStore.Downloads.DISPLAY_NAME + "=? AND " + MediaStore.Downloads.RELATIVE_PATH + "=?",
                new String[]{fileName, Environment.DIRECTORY_DOWNLOADS + "/" + EXTERNAL_DIR_NAME + "/"},
                null)) {
            if (cursor != null && cursor.moveToFirst()) {
                long id = cursor.getLong(0);
                return Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        String.valueOf(id));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Last ~16 KiB of files/logs/core.log as text (for crash .txt context), or "". */
    private static String coreLogTail(File filesDir) {
        if (filesDir == null) {
            return "";
        }
        File logFile = new File(new File(filesDir, "logs"), "core.log");
        if (!logFile.isFile() || logFile.length() == 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            long len = raf.length();
            long start = Math.max(0L, len - 16 * 1024L);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String chunk = new String(buf, UTF8);
            int nl = start > 0 ? chunk.indexOf('\n') : -1;
            return nl >= 0 ? chunk.substring(nl + 1) : chunk;
        } catch (Exception e) {
            return "";
        }
    }

    private static long parseHeaderTs(String record) {
        try {
            String rest = record.substring(HEADER_PREFIX.length());
            int end = rest.indexOf(' ');
            return end > 0 ? Long.parseLong(rest.substring(0, end)) : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static synchronized void appendRecord(Context context, String kind, String where,
                                                  Throwable throwable) throws Exception {
        if (context == null) {
            return;
        }
        File filesDir = context.getFilesDir();
        File dir = new File(filesDir, "logs");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return;
        }
        File logFile = new File(dir, CRASH_LOG_NAME);
        rotateIfLarge(logFile);

        StringWriter trace = new StringWriter();
        throwable.printStackTrace(new PrintWriter(trace));
        String when = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER_PREFIX.replace("CRASH", kind));
        sb.append(System.currentTimeMillis());
        sb.append(" date=").append(when);
        sb.append(" where=").append(where != null ? where : "?");
        sb.append(" version=").append(safeVersion(context));
        sb.append(" device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(") API ").append(Build.VERSION.SDK_INT);
        sb.append('\n');
        sb.append(throwable.getClass().getName());
        if (throwable.getMessage() != null && !throwable.getMessage().isEmpty()) {
            sb.append(": ").append(throwable.getMessage());
        }
        sb.append('\n');
        sb.append(trace.toString());
        sb.append('\n');

        String recordText = sb.toString();
        try (Writer out = new OutputStreamWriter(new FileOutputStream(logFile, true), UTF8)) {
            out.write(recordText);
            out.flush();
        }
        // Mirror to Download/Muse_Code so the user can find it without the
        // in-app exporter: one crash-<timestamp>.txt per crash, non-fatals
        // appended to errors.txt (both with the full stack trace).
        if ("CRASH".equals(kind)) {
            String fileName = "crash-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                    .format(new Date()) + ".txt";
            String tail = coreLogTail(filesDir);
            externalWriteNew(context, fileName, recordText
                    + (tail.isEmpty() ? "" : "\n--- core.log tail (files/logs/core.log) ---\n" + tail));
        } else {
            externalAppend(context, "errors.txt", recordText);
        }
        Log.e(TAG, kind + " recorded to logs/" + CRASH_LOG_NAME + " (" + where + "): "
                + throwable.getClass().getSimpleName());
    }

    private static void rotateIfLarge(File logFile) {
        try {
            if (logFile.isFile() && logFile.length() > MAX_LOG_BYTES) {
                File rotated = new File(logFile.getParentFile(), CRASH_LOG_NAME + ".1");
                rotated.delete();
                logFile.renameTo(rotated);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String safeVersion(Context context) {
        try {
            android.content.pm.PackageInfo pi =
                    context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? pi.getLongVersionCode() : pi.versionCode;
            return pi.versionName + " (" + code + ")";
        } catch (Exception e) {
            return "unknown";
        }
    }
}
